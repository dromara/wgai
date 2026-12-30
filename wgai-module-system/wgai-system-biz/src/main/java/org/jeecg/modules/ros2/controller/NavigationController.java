package org.jeecg.modules.ros2.controller;

import org.jeecg.modules.ros2.service.NavigationGeometry;
import org.jeecg.modules.ros2.service.ManeuverService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.jeecg.common.api.vo.Result;
import org.jeecg.modules.ros2.model.NavigationGoalDTO;
import org.jeecg.modules.ros2.service.ParkingRouteStore;
import org.jeecg.modules.ros2.model.DemoRoute;
import org.jeecg.modules.ros2.model.ParkingBay;
import org.jeecg.modules.ros2.service.NavigationService;
import org.jeecg.modules.ros2.service.LocalizationTrace;
import org.jeecg.modules.ros2.service.ObstacleGuardService;
import org.jeecg.modules.ros2.service.ROS2BridgeService;
import org.jeecg.modules.ros2.service.RobotHardwareService;
import org.jeecg.modules.ros2.service.WebSocketPushService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 导航控制器
 *
 * Bug fixes (v2):
 *   1. cancel() — 新增 cancelNav2Action(): 通过 subprocess 调用
 *      /navigate_to_pose/_action/cancel_goal 真正终止 Nav2 action,
 *      原来只发零速度无法阻止 controller_server 继续发速度指令。
 *
 *   2. triggerGlobalLocalization() — 触发成功后向前端推送 WebSocket 通知
 *      (localizationType=global_localization),前端不再"无反应";
 *      同时更新 lastGlobalLocalizationTime,供 setGoal 做收敛等待保护。
 *
 *   3. setGoal() — 全局重定位触发后 MIN_CONVERGENCE_MS (默认 15s) 内拒绝接受
 *      导航目标:此窗口内 AMCL 粒子尚未收敛,map→camera_init TF 不稳定,
 *      costmap 消息过滤器会丢弃 scan(TF cache 比 scan 时间戳新),
 *      导致 GridBased planner 找不到路径。
 */
@Slf4j
@RestController
@RequestMapping("/api/navigation")
@Api(tags = "导航控制")
public class NavigationController {

    private static final String SETUP_BASH = "/home/lio_ws/install/setup.bash";
    private static final String ROS_BASH   = "/opt/ros/humble/setup.bash";

    /**
     * 全局重定位后,拒绝接受导航目标的最短等待时间(毫秒)。
     * AMCL 需要机器人移动 + 粒子滤波迭代才能收敛到正确位姿,
     * 过早发目标会导致 TF 不稳定 → costmap 空 → 规划失败。
     * 15 秒是保守下限;如果场景较大或初始位置偏差大,可以改为 20~30s。
     */
    private static final long MIN_CONVERGENCE_MS = 15_000L;

    /** AMCL 位姿协方差(x/y方差, m²)收敛阈值; 低于此值才认为真正收敛, 不是只看等待时间 */
    private static final double CONVERGENCE_COV_THRESHOLD = 0.05;

    /** 最近一次触发全局重定位的时间戳,0 表示未触发过 */
    private final AtomicLong lastGlobalLocalizationTime = new AtomicLong(0);
    private final ReentrantLock localizationRequestLock = new ReentrantLock();

    @Autowired
    private NavigationService navigationService;

    @Autowired
    private ROS2BridgeService bridgeService;

    @Autowired
    private LocalizationTrace localizationTrace;

    @Autowired
    private ObstacleGuardService obstacleGuardService;

    @PostMapping("/steering-calibration/start")
    public Result<?> startSteeringCalibration(@RequestBody Map<String, Integer> request) {
        if (maneuverService.isRunning()) return Result.error("请先结束自动导航，再开始手动转向采集");
        if (!hardwareService.isPlcWritable() || !bridgeService.isConnected() || bridgeService.getOdomPose(1500) == null) {
            return Result.error("PLC 或 FAST-LIO 里程计不可用");
        }
        Integer angleDeg = request.get("angleDeg");
        if (angleDeg == null) return Result.error("请选择标定方向和角度");
        try {
            return Result.OK(localizationTrace.startCalibration(angleDeg,
                    obstacleGuardService.getSteerCenterX(), obstacleGuardService.getSteerCenterY()));
        } catch (IllegalArgumentException e) {
            return Result.error(e.getMessage());
        }
    }

    @PostMapping("/steering-calibration/finish")
    public Result<?> finishSteeringCalibration(@RequestBody Map<String, String> request) {
        try {
            return Result.OK(localizationTrace.finishCalibration(request.get("captureId")));
        } catch (IllegalArgumentException e) {
            return Result.error(e.getMessage());
        }
    }

    @PostMapping("/steering-calibration/cancel")
    public Result<?> cancelSteeringCalibration(@RequestBody Map<String, String> request) {
        try {
            localizationTrace.cancelCalibration(request.get("captureId"));
            return Result.OK("已取消转向采集");
        } catch (IllegalArgumentException e) {
            return Result.error(e.getMessage());
        }
    }

    @Autowired
    private WebSocketPushService pushService;  // 注入 WebSocket 推送服务

    @Autowired
    private org.jeecg.modules.ros2.service.RotationSafetyService rotationSafetyService;

    @Autowired
    private org.jeecg.modules.ros2.service.ManeuverService maneuverService;

    @GetMapping("/demo-route")
    public Result<?> getDemoRoute(@RequestParam String mapName) {
        try { return Result.OK(mapController.readDemoRoute(mapName)); }
        catch (Exception e) { return Result.error("读取演示路线失败：" + e.getMessage()); }
    }

    @PostMapping("/demo-route")
    public Result<?> saveDemoRoute(@RequestBody DemoRoute route) {
        try {
            mapController.saveDemoRoute(route);
            return Result.OK("演示路线已保存", route);
        } catch (Exception e) { return Result.error("保存演示路线失败：" + e.getMessage()); }
    }

    @GetMapping("/parking-route")
    public Result<?> getParkingRoute(@RequestParam String mapName) {
        try { return Result.OK(mapController.readParkingRoute(mapName)); }
        catch (Exception e) { return Result.error("读取回库路线失败：" + e.getMessage()); }
    }

    @PostMapping("/parking-route")
    public Result<?> saveParkingRoute(@RequestBody Map<String, String> request) {
        try {
            return Result.OK("回库路线已保存", mapController.saveParkingRoute(request.get("mapName"), request.get("routeId")));
        } catch (Exception e) { return Result.error("保存回库路线失败：" + e.getMessage()); }
    }

    @GetMapping("/parking-route/custom")
    public Result<?> getCustomParking(@RequestParam String mapName) {
        try { return Result.OK(mapController.readCustomParking(mapName)); }
        catch (Exception e) { return Result.error("读取自定义车位失败：" + e.getMessage()); }
    }

    @PostMapping("/parking-route/custom/recognize")
    public Result<?> recognizeParking(@RequestBody org.jeecg.modules.ros2.service.ParkingBoxPlanner request) {
        try {
            Map<String,Object> checked=mapController.recognizeParking(request);
            if (!Boolean.TRUE.equals(checked.get("clear"))) return Result.error("固定倒车段净空不足");
            checked = tryAutomaticEntry(checked);
            if (!request.mapName.equals(mapController.navigationMapName())) return Result.error("地图已切换，请重新框选");
            return Result.OK(checked);
        } catch (Exception e) { return Result.error("车位识别失败："+e.getMessage()); }
    }

    // 仅自动生成时尝试沿原中线外移，不改停车位、车头方向或手工编排的动作。
    private Map<String,Object> tryAutomaticEntry(Map<String,Object> checked) {
        if (!Boolean.TRUE.equals(checked.get("clear"))) return checked;
        if (!canCheckNavigation() || !mapController.stateLatticeEnabled()) {
            checked.put("approachWarning","请完成定位并启动 State Lattice 后试算回库");
            return checked;
        }
        ParkingBay initial=(ParkingBay)checked.get("bay");
        String reason="";
        for (double extra : new double[]{0, .50, 1.00}) {
            if (!initial.mapName.equals(mapController.navigationMapName())) throw new IllegalStateException("地图已切换");
            try {
                Map<String,Object> candidate=checked;
                if (extra>0) {
                    ParkingBay moved=initial.aligned();
                    moved.staging[0]+=extra*Math.cos(moved.parking[2]);
                    moved.staging[1]+=extra*Math.sin(moved.parking[2]);
                    candidate=mapController.checkCustomParking(moved);
                    if (!Boolean.TRUE.equals(candidate.get("clear"))) continue;
                }
                candidate.put("approach",maneuverService.previewParkingEntry(candidate));
                return candidate;
            } catch (ManeuverService.ParkingControllerUnavailable ex) {
                checked.put("approachWarning",ex.getMessage());
                return checked;
            } catch (Exception ex) {
                if (extra==0) reason=ex.getMessage();
            }
        }
        checked.put("approachWarning","原入口与外移候选均未确认可达，请调整接入点。原入口："+reason);
        return checked;
    }

    @PostMapping("/parking-route/custom/nearby")
    public Result<?> nearbyParking(@RequestBody ParkingBay draft) {
        try {
            if (!canCheckNavigation()) return Result.error("请先完成导航定位检查");
            java.util.List<Map<String,Object>> options = mapController.nearbyParking(draft);
            if (options.isEmpty()) return Result.error("附近 0.50 m 内未找到净空合格的直线入库候选，请重新框选车位");
            String reason = "";
            int attempts = 0;
            for (Map<String,Object> checked : options) {
                if (!draft.mapName.equals(mapController.navigationMapName())) return Result.error("地图已切换，请重新试算");
                if (++attempts > 2) break;
                ParkingBay bay = (ParkingBay)checked.get("bay");
                try {
                    checked.put("approach", maneuverService.previewParkingEntry(checked));
                } catch (ManeuverService.ParkingControllerUnavailable ex) {
                    return Result.error(ex.getMessage());
                } catch (Exception e) {
                    reason = e.getMessage();
                    continue;
                }
                if (!draft.mapName.equals(mapController.navigationMapName())) return Result.error("地图已切换，请重新试算");
                return Result.OK(checked);
            }
            return Result.error("候选入库段净空通过，但前 " + Math.min(options.size(),2) + " 个候选未能确认库外接入：" + reason);
        } catch (Exception e) { return Result.error("推荐车位失败：" + e.getMessage()); }
    }

    @PostMapping("/parking-route/custom/recalculate")
    public Result<?> recalculateParking(@RequestBody ParkingBay draft) {
        try {
            Map<String,Object> checked=tryAutomaticEntry(mapController.recalculateParking(draft));
            if (!draft.mapName.equals(mapController.navigationMapName())) return Result.error("地图已切换，请重新试算");
            return Result.OK(checked);
        }
        catch (Exception e) { return Result.error("重新计算回库路线失败：" + e.getMessage()); }
    }

    @PostMapping("/parking-route/custom/check")
    public Result<?> checkCustomParking(@RequestBody ParkingBay draft) {
        try { return Result.OK(mapController.checkCustomParking(draft)); }
        catch (Exception e) { return Result.error("检查倒车净空失败：" + e.getMessage()); }
    }

    @PostMapping("/passages/{operation}")
    public Result<?> passage(@PathVariable("operation") String operation,
            @RequestBody org.jeecg.modules.ros2.service.NarrowPassages.Request request) {
        try {
            if (("plan".equals(operation) || "begin".equals(operation)) && !canCheckNavigation())
                return Result.error("请先完成定位检查");
            return Result.OK(maneuverService.passage(operation,request));
        } catch (Exception e) {
            return Result.error("窄弯通行区："+e.getMessage());
        }
    }

    @PostMapping("/parking-route/custom/approach")
    public Result<?> previewReturn(@RequestBody ParkingBay draft) {
        try {
            if (!canCheckNavigation()) return Result.error("请先完成导航定位检查");
            Map<String,Object> checked = mapController.checkCustomParking(draft);
            if (Boolean.TRUE.equals(checked.get("clear"))) {
                checked.put("approach", maneuverService.previewParkingEntry(checked));
                if (!draft.mapName.equals(mapController.navigationMapName())) return Result.error("地图已切换，请重新试算");
            }
            return Result.OK(checked);
        } catch (Exception e) { return Result.error("回库试算失败：" + e.getMessage()); }
    }

    @PostMapping("/parking-route/custom")
    public Result<?> saveCustomParking(@RequestBody ParkingBay draft) {
        try {
            if (!canCheckNavigation()) return Result.error("保存前请先完成定位并试算回库");
            return Result.OK("自定义车位已保存", maneuverService.verifyAndSaveParking(draft));
        }
        catch (Exception e) { return Result.error("保存自定义车位失败：" + e.getMessage()); }
    }

    @PostMapping("/parking-route/start")
    public synchronized Result<?> startParkingRoute(@RequestBody Map<String, String> request) {
        if (!localizationRequestLock.tryLock()) return Result.error("已有定位请求正在提交");
        try {
            if (!canCheckNavigation() || !bridgeService.isConnected()) {
                return Result.error("请先连接 ROS 并完成定位检查");
            }
            String mode = request.get("mode");
            boolean custom = "custom-return".equals(mode) || "custom-round-trip".equals(mode);
            boolean roundTrip = "round-trip".equals(mode) || "custom-round-trip".equals(mode);
            if (!roundTrip && !custom && !"return".equals(mode)) return Result.error("无效的回库执行方式");
            synchronized (mapController) {
                String mapName = request.get("mapName");
                long id = maneuverService.startParkingRoute(
                        custom ? mapController.readSavedCustomParkingRoute(mapName)
                                : mapController.readSavedParkingRoundTrip(mapName), !roundTrip);
                return Result.OK("回库任务已提交", java.util.Collections.singletonMap("missionId", id));
            }
        } catch (Exception e) { return Result.error("启动回库失败：" + e.getMessage()); }
        finally { localizationRequestLock.unlock(); }
    }

    public static final class ParkingDemoRequest {
        public String mapName;
        public double[] destination;
        public String previewRevision;
        public boolean followPreview;
        public String source;
        public boolean confirmed;
    }

    @PostMapping("/parking-route/demo/preview")
    public Result<?> previewParkingDemo(@RequestBody ParkingDemoRequest request) {
        try {
            if ("static".equals(request.source)) {
                return Result.OK(mapController.previewParkingDemo(request.mapName, request.destination));
            }
            return Result.OK(mapController.previewNav2Demo(request.mapName, request.destination));
        } catch (Exception e) {
            return Result.error("路线预览失败：" + e.getMessage());
        }
    }

    @PostMapping("/parking-route/demo")
    public synchronized Result<?> startParkingDemo(@RequestBody ParkingDemoRequest request) {
        if (!localizationRequestLock.tryLock()) return Result.error("已有定位请求正在提交");
        try {
            if (!canCheckNavigation() || !bridgeService.isConnected()) return Result.error("请先连接 ROS 并完成定位检查");
            DemoRoute.validatePose(request.destination);
            synchronized (mapController) {
                if (!request.confirmed || request.previewRevision == null ||
                        !mapController.matchesNav2Preview(request.previewRevision, request.mapName, request.destination)) {
                    return Result.error("请先完成当前路线的 Nav2 预览并确认，地图、路线或终点变化后需重新预览");
                }
                long id = maneuverService.startParkingDemo(mapController.readSavedCustomParkingRoute(request.mapName),
                        request.destination, request.followPreview ? mapController.confirmedPaths(request.previewRevision) : null);
                return Result.OK("完整演示已提交", java.util.Collections.singletonMap("missionId", id));
            }
        } catch (Exception e) {
            return Result.error("启动完整演示失败：" + e.getMessage());
        } finally { localizationRequestLock.unlock(); }
    }

    @PostMapping("/demo-route/start")
    public synchronized Result<?> startDemoRoute(@RequestBody Map<String, String> request) {
        if (!localizationRequestLock.tryLock()) return Result.error("已有定位请求正在提交");
        try {
            if (!canCheckNavigation() || !bridgeService.isConnected()) {
                return Result.error("请先连接 ROS 并完成定位检查");
            }
            synchronized (mapController) {
                DemoRoute route = mapController.readDemoRoute(request.get("mapName"));
                if (route == null) return Result.error("请先保存演示路线");
                long missionId = maneuverService.startDemo(route);
                return Result.OK("演示路线已提交", java.util.Collections.singletonMap("missionId", missionId));
            }
        } catch (Exception e) { return Result.error("启动演示路线失败：" + e.getMessage()); }
        finally { localizationRequestLock.unlock(); }
    }

    @PostMapping("/demo-route/capture-parking")
    public synchronized Result<?> captureDemoParking(@RequestBody Map<String, String> request) {
        if (!localizationRequestLock.tryLock()) return Result.error("已有定位请求正在提交");
        try {
            if (!canCheckNavigation()) return Result.error("请先完成导航定位检查");
            return Result.OK(maneuverService.captureDemoParking(request.get("mapName")));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.error("车位记录已中断");
        } catch (Exception e) {
            return Result.error("记录车位失败：" + e.getMessage());
        } finally {
            localizationRequestLock.unlock();
        }
    }

    @PostMapping("/demo-route/check-parking")
    public Result<?> checkDemoParking(@RequestBody DemoRoute request) {
        try {
            return Result.OK(maneuverService.checkDemoParking(request.mapName, request.parking));
        } catch (Exception e) {
            return Result.error("车位净空检查失败：" + e.getMessage());
        }
    }

    // ===================== 发送导航目标 =====================

    /**
     * 设置导航目标。
     *
     * Fix (Bug 2): 全局重定位触发后 MIN_CONVERGENCE_MS 内拒绝接受目标。
     * 原因: reinitialize_global_localization 之后 AMCL 粒子撒满全图,
     *       map → camera_init TF 短暂无效或抖动,fast_lio 的 TF buffer 也会重置,
     *       costmap message_filter 会丢弃 scan(错误:"frame 'body' at time T
     *       is earlier than all data in transform cache"),导致 GridBased
     *       planner 报 "failed to create plan with tolerance 0.50"。
     *       等待 AMCL 收敛(遥控机器人转圈)再发目标可彻底解决。
     */
    @PostMapping("/goal")
    @ApiOperation("设置导航目标")
    public Result<?> setGoal(@Validated @RequestBody NavigationGoalDTO goal) {
        return submitGoal(goal, false);
    }

    // Separate URL prevents an older server from interpreting a chassis target as a LiDAR target.
    @PostMapping("/goal/center")
    @ApiOperation("按底盘中心设置导航目标")
    public Result<?> setCenterGoal(@Validated @RequestBody NavigationGoalDTO goal) {
        return submitGoal(goal, true);
    }

    private Result<?> submitGoal(NavigationGoalDTO goal, boolean center) {
        // ⭐ Bug 2 fix: 全局重定位收敛保护(仅时间窗口, 不卡协方差 —— 协方差是否收敛只作为
        // /localization-ready 的提示信息, 不在这里硬拦截, 避免协方差因传感器噪声/未收敛
        // 长期高于阈值时把所有导航目标永久堵死)
        if (refiningLocalization) return Result.error("初始定位检查仍在进行，请等待检查结束");
        if (initialPoseMismatchMessage != null) return Result.error(initialPoseMismatchMessage);
        long last = lastGlobalLocalizationTime.get();
        long elapsed = System.currentTimeMillis() - last;
        if (last > 0 && elapsed < MIN_CONVERGENCE_MS) {
            String remaining = String.format(java.util.Locale.ROOT, "%.1f", (MIN_CONVERGENCE_MS - elapsed) / 1000.0);
            log.warn("[导航目标] 全局重定位收敛保护期内, 拒绝目标点, 剩余{}s", remaining);
            return Result.error(
                    "全局重定位刚触发,AMCL 正在收敛(TF 不稳定)。" +
                            "请先遥控机器人慢速旋转,等待约 " + remaining + " 秒后再发导航目标。" +
                            "或调用 /api/navigation/localization-ready 确认收敛状态后再试。"
            );
        }

        log.info("[导航目标] 收到目标点: x={}, y={}, theta={}, 侧向对位={}",
                goal.getX(), goal.getY(),
                goal.getTheta() == null ? "自动(按方位角)" : Math.toDegrees(goal.getTheta()) + "°",
                goal.getSideApproachM());
        // 起点预旋转 → Nav2 → 终点对位/失败侧移，全部在 ManeuverService 里异步编排
        try {
            boolean precise = Boolean.TRUE.equals(goal.getPrecise());
            Map<String, Object> r = center
                    ? maneuverService.startMission(goal.getX(), goal.getY(), goal.getTheta(), goal.getSideApproachM(), precise, true)
                    : maneuverService.startMission(goal.getX(), goal.getY(), goal.getTheta(), goal.getSideApproachM(), precise);
            String note = (String) r.get("note");
            return Result.OK("导航目标已设置(朝向 " + Math.round(Math.toDegrees((Double) r.get("theta"))) + "°)"
                    + (note.isEmpty() ? "" : "，" + note), r);
        } catch (org.jeecg.modules.ros2.service.ManeuverService.GoalRejectedException e) {
            // 带上车身框和障碍格，前端画出来看是哪里压住了
            Result<Object> res = Result.error(e.getMessage());
            res.setResult(e.data);
            return res;
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Result.error(e.getMessage());
        }
    }

    // ===================== 取消导航 =====================

    /**
     * 取消导航。
     *
     * Fix (Bug 3): 原来只发 5 次零速度,但 Nav2 的 controller_server 仍在运行
     * NavigateToPose action,每 100 ms 会覆盖一次 /cmd_vel,零速度无效。
     * 正确做法:先通过 subprocess 调用 /navigate_to_pose/_action/cancel_goal
     * service 终止 action,再发零速度作为兜底保障。
     */
    @PostMapping("/cancel")
    @ApiOperation("取消导航")
    public Result<Void> cancel() {
        // 先停机动(原地转/平移在 ≤50ms 内停车退出)，再取消 Nav2
        maneuverService.abort("手动取消");
        // ⭐ Bug 3 fix: 真正取消 Nav2 action
        boolean actionCancelled = cancelNav2Action();
        // 零速度兜底(action cancel 需要一个控制周期才生效)
        navigationService.cancelNavigation();

        if (actionCancelled) {
            return Result.OK("导航已取消(Nav2 action 已终止)");
        } else {
            return Result.OK("导航取消指令已发送(零速度)。Nav2 action cancel 调用失败,请确认 Nav2 正在运行");
        }
    }

    /**
     * 通过 subprocess 调用 /navigate_to_pose/_action/cancel_goal ROS2 service。
     *
     * CancelGoal 请求格式:
     *   goal_id.uuid = [0]*16  → 表示"取消所有目标"(不指定特定 goal UUID)
     *   stamp = {sec:0, nanosec:0} → 表示"取消所有时间戳 ≤ 0 的目标",
     *           配合全零 uuid,等效于 cancel all
     *
     * 参考: action_msgs/srv/CancelGoal.srv 规范
     *
     * @return true 表示 service call 成功(exit code 0)
     */
    private boolean cancelNav2Action() {
        try {
            // 构造全零 uuid 列表(16 字节)
            String uuid = "[0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0]";
            String goalInfo = "{goal_id: {uuid: " + uuid + "}, stamp: {sec: 0, nanosec: 0}}";
            String cmd = "source " + ROS_BASH + " && source " + SETUP_BASH
                    + " && ros2 service call /navigate_to_pose/_action/cancel_goal"
                    + " action_msgs/srv/CancelGoal"
                    + " \"{goal_info: " + goalInfo + "}\"";

            ProcessBuilder pb = new ProcessBuilder("bash", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();

            // 读取并丢弃输出,防止缓冲区阻塞
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                while (r.readLine() != null) { /* drain */ }
            }

            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                log.warn("⏱️ cancel_goal 调用超时(5s),Nav2 可能未运行");
                return false;
            }

            int exitCode = p.exitValue();
            if (exitCode == 0) {
                log.info("✅ Nav2 NavigateToPose action 已取消");
                return true;
            } else {
                log.warn("⚠️ cancel_goal service 返回非零退出码: {}", exitCode);
                return false;
            }
        } catch (Exception e) {
            log.warn("取消 Nav2 action 失败: {}", e.getMessage());
            return false;
        }
    }

    // ===================== advertise =====================

    @PostMapping("/advertise")
    @ApiOperation("advertise 导航话题(WebSocket 重连后调用)")
    public Result<Void> advertise() {
        if (!bridgeService.isConnected()) {
            return Result.OK("未连接 ROS WebSocket,请先连接");
        }
        bridgeService.resubscribeNav2Topics();
        navigationService.advertiseTopics();
        bridgeService.setNavMode(true);
        return Result.OK("话题已 advertise (导航模式)");
    }

    // ===================== 全局重定位 =====================

    /**
     * 触发 AMCL 全局重定位。
     *
     * Fix (Bug 1): 原来只返回 HTTP 响应,前端没有 WebSocket 通知 → "没反应"。
     * 新增:
     *   a) 记录 lastGlobalLocalizationTime 供 setGoal() 做收敛等待保护。
     *   b) 调用 pushService 推送 WebSocket 事件,前端可据此显示"收敛中"状态。
     *      事件格式由 WebSocketPushService.pushLocalizationStatus() 定义,
     *      前端监听 "localization_status" 事件,status="globalizing" 时
     *      显示旋转图标或提示文案,直到收到 status="converged"(由前端订阅
     *      /amcl_pose 后判断协方差是否缩小来触发)。
     *
     * 注意: reinitialize_global_localization 之后约 10~30 秒内:
     *   - map → camera_init TF 不稳定
     *   - costmap 消息过滤器会丢弃 scan
     *   - 此时不应发导航目标(setGoal 会拒绝)
     *   - 需遥控机器人慢速移动或旋转帮助 AMCL 收敛
     */
    @PostMapping("/global-localization")
    @ApiOperation("触发 AMCL 全局重定位")
    public synchronized Result<Void> triggerGlobalLocalization() {
        if (!localizationRequestLock.tryLock()) return Result.error("已有定位请求正在提交");
        try {
            if (maneuverService.isDemoRunning()) return Result.error("请先取消演示路线，再重定位");
            if (refiningLocalization) return Result.error("初始定位检查仍在进行，请等待结束后再重定位");
            String cmd = "source " + ROS_BASH + " && source " + SETUP_BASH
                    + " && exec ros2 service call /reinitialize_global_localization"
                    + " std_srvs/srv/Empty '{}'";
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(new java.io.File("/dev/null"));
            Process p = pb.start();
            boolean finished;
            try { finished = p.waitFor(10, TimeUnit.SECONDS); }
            finally { if (p.isAlive()) p.destroyForcibly(); }
            if (!finished) {
                return Result.error("全局定位服务调用超时,请确认 Nav2 正在运行 "
                        + "(ros2 launch robot_full.launch.py 或 systemctl status robot-nav)");
            }
            int exitCode = p.exitValue();
            if (exitCode != 0) {
                return Result.error("调用失败(退出码:" + exitCode
                        + "),请确认 Nav2 已启动");
            }

            bridgeService.setNavMode(true);

            // ⭐ Bug 1 fix (a): 记录触发时间,setGoal 据此拒绝过早的导航目标
            lastRefinementConverged = true;
            initialPoseMismatchMessage = null;
            lastGlobalLocalizationTime.set(System.currentTimeMillis());

            // ⭐ Bug 1 fix (b): 推送 WebSocket 通知,前端可以显示"收敛中"状态
            // 前端应监听此事件,显示提示:"请遥控机器人慢速转动,等待定位收敛"
            // WebSocketPushService 需要提供 pushLocalizationStatus(String status) 方法:
            //   status = "globalizing" | "converged" | "failed"
            try {
                pushService.pushLocalizationStatus("globalizing");
            } catch (Exception pushEx) {
                // push 失败不影响主流程,仅记录警告
                log.warn("推送 localization_status 失败(前端可能不会显示收敛提示): {}",
                        pushEx.getMessage());
            }

            log.info("✅ AMCL 全局定位已触发,粒子撒满地图");
            return Result.OK("全局重定位已触发,请遥控机器人慢速移动或旋转 15~30 秒以帮助 AMCL 收敛。" +
                    "收敛期间(约 " + MIN_CONVERGENCE_MS / 1000 + "s) 不能发送导航目标。");
        } catch (Exception e) {
            log.error("触发全局定位失败", e);
            return Result.error("调用失败: " + e.getMessage());
        } finally {
            localizationRequestLock.unlock();
        }
    }

    // ===================== 手动校正初始位姿 =====================

    /**
     * 手动设置 AMCL 初始位姿(精准校正)。
     * 与全局重定位不同,此接口提供精确的初始位姿,粒子集中撒在指定位置附近,
     * 收敛速度更快(通常 3~5 秒),但仍需短暂等待。
     */
    @PostMapping("/initial-pose")
    @ApiOperation("手动设置 AMCL 初始位姿")
    public Result<Void> setInitialPose(@RequestBody Map<String, Double> body) {
        double x     = body.getOrDefault("x",     0.0);
        double y     = body.getOrDefault("y",     0.0);
        double theta = body.getOrDefault("theta", 0.0);
        // 位置/朝向的不确定范围(1σ)。人在地图上点不准，范围给大一点 AMCL 才有机会在附近找到真位置；
        // 全局重定位(粒子撒满全图)在本项目基本收敛不了，"大概位置 + 范围"就是它的替代
        double xyStd     = Math.max(0.1, Math.min(5.0, body.getOrDefault("xyStd", 0.5)));
        double yawStdDeg = Math.max(3.0, Math.min(180.0, body.getOrDefault("yawStdDeg", 15.0)));

        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(theta)
                || !Double.isFinite(xyStd) || !Double.isFinite(yawStdDeg))
            return Result.error("初始位姿参数必须是有限数值");
        if (!localizationRequestLock.tryLock()) return Result.error("已有定位请求正在提交");
        CompletableFuture<Result<Void>> dispatch = new CompletableFuture<>();
        try {
            if (refiningLocalization) return Result.error("初始位姿正在提交或匹配，请勿重复设置");
            if (!bridgeService.isConnected()) return Result.error("ROS bridge 未连接，请先连接 ROS");
            refiningLocalization = true;
            try {
                refineExecutor.execute(() -> dispatchInitialPose(x, y, theta, xyStd, yawStdDeg, dispatch));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                refiningLocalization = false;
                return Result.error("定位服务正在关闭");
            }
        } finally {
            localizationRequestLock.unlock();
        }
        try {
            return dispatch.get(2500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // Sending can have reached ROS even when the transport response is delayed.
            return Result.error("初始位姿发送结果暂未确认，请查看定位状态，待本次处理结束后再重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.error("等待初始位姿发送结果时被中断，请查看定位状态");
        } catch (java.util.concurrent.ExecutionException e) {
            return Result.error("无法确认初始位姿发送结果");
        }
    }

    private void dispatchInitialPose(double x, double y, double theta, double xyStd, double yawStdDeg,
                                     CompletableFuture<Result<Void>> dispatch) {
        try {
            if (maneuverService != null && maneuverService.isRunning()) {
                throw new IllegalStateException("请先取消当前导航任务，再校准初始位姿");
            }
            bridgeService.setNavMode(true);
            navigationService.sendInitialPoseChecked(x, y, theta, xyStd, Math.toRadians(yawStdDeg));
            lastGlobalLocalizationTime.set(System.currentTimeMillis() - MIN_CONVERGENCE_MS * 2 / 3);
            pushService.clearNavigationSnapshot();
            refineLocalization(x, y, theta, xyStd, yawStdDeg);
            log.info("手动初始位姿已提交到 rosbridge: x={}, y={}, theta={}", x, y, theta);
            dispatch.complete(Result.OK("初始位姿已发送，正在等待 AMCL 匹配"));
        } catch (Exception e) {
            refiningLocalization = false;
            log.warn("[初始位姿发送] 失败", e);
            dispatch.complete(Result.error("初始位姿发送失败或尚未确认：" + e.getMessage()));
        }
    }

    private final java.util.concurrent.ExecutorService refineExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "amcl-refine");
        t.setDaemon(true);
        return t;
    });
    private final AtomicLong refineSeq = new AtomicLong();
    private volatile boolean refiningLocalization;
    // Advisory result of the last bounded initial refinement, never a navigation latch.
    private volatile boolean lastRefinementConverged = true;
    private volatile String initialPoseMismatchMessage;
    @Value("${ros.navigation.initial-refine-max-rounds:12}")
    private int initialRefineMaxRounds = 12;
    @Value("${ros.navigation.initial-refine-interval-ms:750}")
    private long initialRefineIntervalMs = 750;
    @Value("${ros.navigation.initial-refine-stable-m:0.05}")
    private double initialRefineStableM = 0.05;
    @Value("${ros.navigation.initial-refine-stable-deg:1.0}")
    private double initialRefineStableDeg = 1.0;

    private boolean stationaryForCorrection(double[] start, String map) {
        double[] now = bridgeService.getOdomPose(500);
        return NavigationGeometry.finitePose(start) && NavigationGeometry.finitePose(now)
                && Math.hypot(now[0]-start[0], now[1]-start[1]) <= 0.02
                && Math.abs(NavigationGeometry.wrap(now[2]-start[2])) <= Math.toRadians(0.5)
                && map != null && map.equals(mapController.navigationMapName())
                && bridgeService.isConnected() && bridgeService.isNavMode()
                && hardwareService.getCurrentMode() == RobotHardwareService.DriveMode.STOP
                && hardwareService.getLastRpm() == 0 && !hardwareService.isTestActive()
                && !maneuverService.isRunning();
    }

    /**
     * 设完初始位姿后，车不动也让 AMCL 用当前这帧激光反复匹配收敛。
     * AMCL 默认要车走过 update_min_d(0.25m)/转过 update_min_a 才更新滤波器，车静止时粒子一直停在人点的那个
     * (点不准的)位置 → 开出去才发现地图和实际偏很大。/request_nomotion_update 逼它不动也更新一次，
     * 默认每轮最多12次、间隔750ms，越界时最多再试一轮，有连续新位姿且稳定时提前结束，禁止与导航同时运行。
     */
    private void refineLocalization(double setX, double setY, double setTheta, double xyStd, double yawStdDeg) {
        final long id = refineSeq.incrementAndGet();
        // Bound repeated use of stationary observations; broad priors require better initial placement.
        final int rounds = Math.max(3, Math.min(30, initialRefineMaxRounds));
        refiningLocalization = true;
        lastRefinementConverged = false;
        initialPoseMismatchMessage = null;
        final double[] startOdom = bridgeService.getOdomPose(500);
        final String startMap = mapController == null ? null : mapController.navigationMapName();
        final long initialSequence = bridgeService.getAmclSample().sequence;
        refineExecutor.submit(() -> {
            try {
                Thread.sleep(500);   // 等 AMCL 先按 /initialpose 撒完粒子
                ROS2BridgeService.AmclSample previous = null;
                long observed = initialSequence;
                int stable = 0, fresh = 0, attempts = 0;
                boolean retried = false, stationary = true;
                int budget = rounds;
                for (int i = 0; i < budget && refineSeq.get() == id; i++) {
                    attempts++;
                    if (retried && !stationaryForCorrection(startOdom, startMap)) {
                        stationary = false;
                        break;
                    }
                    bridgeService.callService("/request_nomotion_update", "std_srvs/srv/Empty",
                            new com.google.gson.JsonObject(), 1000);
                    Thread.sleep(Math.max(500, initialRefineIntervalMs));
                    ROS2BridgeService.AmclSample sample = bridgeService.getAmclSample();
                    if (sample.sequence <= observed || sample.pose == null) continue;
                    observed = sample.sequence; fresh++;
                    previous=bridgeService.refreshAmclSample(previous);
                    if (previous == null || previous.odomReference == null || sample.odomReference == null) stable = 0;
                    if (previous != null && previous.odomReference != null && sample.odomReference != null) {
                        double[] predicted = org.jeecg.modules.ros2.service.NavigationGeometry.predict(
                                previous.pose, previous.odomReference, sample.odomReference);
                        double distance = Math.hypot(sample.pose[0]-predicted[0], sample.pose[1]-predicted[1]);
                        double angle = Math.abs(org.jeecg.modules.ros2.service.NavigationGeometry.wrap(sample.pose[2]-predicted[2]));
                        stable = distance <= initialRefineStableM && angle <= Math.toRadians(initialRefineStableDeg) ? stable+1 : 0;
                    }
                    previous = sample;
                    double driftNow = Math.hypot(sample.pose[0]-setX, sample.pose[1]-setY);
                    double yawNow = Math.abs(Math.toDegrees(org.jeecg.modules.ros2.service.NavigationGeometry.wrap(sample.pose[2]-setTheta)));
                    if (driftNow > Math.max(1.0, xyStd*2) || yawNow > Math.max(20, yawStdDeg*1.5)) {
                        initialPoseMismatchMessage = "初始定位偏差过大，尚未确认纠偏结果，请核对车位和朝向";
                        if (retried || !stationaryForCorrection(startOdom, startMap)) break;
                        // 以手动原点为中心缩小搜索范围，仅一次，不沿用错配位置和旧样本。
                        retried = true;
                        navigationService.sendInitialPoseChecked(setX, setY, setTheta,
                                Math.max(0.1, Math.min(0.35, xyStd * 0.6)),
                                Math.toRadians(Math.max(3, Math.min(10, yawStdDeg * 0.6))));
                        pushService.pushToAll("localization_status", java.util.Collections.singletonMap("status", "correcting"));
                        Thread.sleep(500);
                        observed = bridgeService.getAmclSample().sequence;
                        fresh = stable = 0;
                        previous = null;
                        budget = attempts + rounds;
                        continue;
                    }
                    if (stable >= 2 && bridgeService.isAmclConverged(CONVERGENCE_COV_THRESHOLD)) break;
                }
                if (refineSeq.get() != id) return;   // 又设了一次初始位姿，这轮作废
                double cxx = bridgeService.getLastAmclCovXX(), cyy = bridgeService.getLastAmclCovYY();
                double[] p = previous == null ? null : previous.pose;
                boolean ok = stationary && (!retried || stationaryForCorrection(startOdom, startMap)) && fresh >= 3 && stable >= 2 && bridgeService.isAmclConverged(CONVERGENCE_COV_THRESHOLD);
                log.info("[定位修正] 原地匹配 {} 次完成: 位姿={} 协方差 xx={} yy={} {}", attempts,
                        p == null ? "无" : String.format("(%.2f, %.2f, %.0f°)", p[0], p[1], Math.toDegrees(p[2])),
                        String.format("%.3f", cxx), String.format("%.3f", cyy), ok ? "已收敛" : "未收敛");
                // 收敛到哪了？跑得比给的不确定范围还远，多半是**匹配错了地方**(走廊/料堆这种局部长得都差不多)。
                // 2026-09-16 现场：设好朝向后 AMCL 把车转了 90°、位置也挪了。宁可报出来让人重设，也别让它带着错位姿开车。
                double drift = 0, yawDriftDeg = 0;
                boolean suspicious = retried && !ok;
                if (p != null) {
                    drift = Math.hypot(p[0] - setX, p[1] - setY);
                    double dy = p[2] - setTheta;
                    while (dy >  Math.PI) dy -= 2 * Math.PI;
                    while (dy < -Math.PI) dy += 2 * Math.PI;
                    yawDriftDeg = Math.abs(Math.toDegrees(dy));
                    suspicious |= drift > Math.max(1.0, xyStd * 2) || yawDriftDeg > Math.max(20.0, yawStdDeg * 1.5);
                }
                java.util.Map<String, Object> d = new java.util.LinkedHashMap<>();
                lastRefinementConverged = ok && !suspicious;
                initialPoseMismatchMessage = suspicious
                        ? (retried ? "自动纠偏未通过" : "初始定位偏差过大，未确认可静止纠偏")
                            + (p == null ? "，未取得新位姿" : String.format("，偏移 %.2fm、朝向差 %.1f°", drift, yawDriftDeg))
                            + "，请核对地图、车位和朝向后重新定位"
                        : null;
                d.put("status", "refined");
                d.put("converged", ok && !suspicious);
                String reason = suspicious ? "suspicious_pose" : fresh < 3 ? "insufficient_updates"
                        : stable < 2 ? "unstable_updates" : !bridgeService.isAmclConverged(CONVERGENCE_COV_THRESHOLD)
                        ? "covariance_high" : "converged";
                d.put("reason", reason);
                d.put("requiresGoalCheck", true);
                log.info("[定位修正结果] reason={} fresh={} stable={} covXX={} covYY={}",
                        reason, fresh, stable, cxx, cyy);
                d.put("autoCorrected", retried && !suspicious);
                d.put("attempts", attempts);
                d.put("freshUpdates", fresh);
                d.put("stableCorrections", stable);
                d.put("covXX", cxx);
                d.put("covYY", cyy);
                d.put("driftM", drift);
                d.put("yawDriftDeg", yawDriftDeg);
                if (suspicious) log.warn("[定位修正] {}", initialPoseMismatchMessage);
                d.put("message", suspicious ? initialPoseMismatchMessage
                        : ok ? String.format("%s，位置修正 %.2fm、朝向修正 %.1f°，请核对蓝框",
                                retried ? "自动纠偏已收敛" : "定位已收敛", drift, yawDriftDeg)
                        : String.format("初始收敛未确认：新更新%d次、连续稳定%d次，covXX=%.3f、covYY=%.3f；发送导航目标时会重新检查最新定位", fresh, stable, cxx, cyy));
                pushService.pushToAll("localization_status", d);
            } catch (Exception e) {
                log.warn("[定位修正] 失败: {}", e.getMessage());
                java.util.Map<String,Object> failure = new java.util.LinkedHashMap<>();
                failure.put("status", "refined"); failure.put("converged", false);
                failure.put("reason", "refinement_error"); failure.put("requiresGoalCheck", true);
                failure.put("message", initialPoseMismatchMessage != null ? initialPoseMismatchMessage : "初始收敛请求失败；发送导航目标时会重新检查最新定位: " + e.getMessage());
                pushService.pushToAll("localization_status", failure);
            }
            finally { if (refineSeq.get() == id) refiningLocalization = false; }
        });
    }

    // ===================== 收敛状态查询(前端轮询用) =====================

    /**
     * Whether a goal may enter its mandatory fresh-pose preflight.
     * Initial refinement and covariance are advisory after the bounded waiting window.
     */
    private boolean canCheckNavigation() {
        if (refiningLocalization || initialPoseMismatchMessage != null) return false;
        long last = lastGlobalLocalizationTime.get();
        if (last == 0) return true; // 从未触发过全局重定位/初始位姿, 不受此保护约束
        long elapsed = System.currentTimeMillis() - last;
        return elapsed >= MIN_CONVERGENCE_MS;
    }

    /**
     * 查询 AMCL 是否已真正收敛(供前端轮询)。
     *
     * 用法: 前端在全局重定位后每秒轮询此接口,
     * 当 ready=true 时再显示"发送导航目标"按钮。
     *
     * ready means waiting has ended, not permission to move or proof of convergence.
     * Every goal still checks fresh AMCL, matching odometry, jumps and static geometry.
     */
    @Autowired
    private MapController mapController;

    @GetMapping("/localization-trace")
    @ApiOperation("读取最近一次定位异常停车的 PLC、FAST-LIO 和 AMCL 时间线")
    public Result<Map<String, Object>> getLocalizationTrace(@RequestParam(defaultValue = "false") boolean live) {
        return Result.OK(localizationTrace.snapshot(live));
    }

    @Autowired
    private org.jeecg.modules.ros2.service.FastLioCapture fastLioCapture;

    @PostMapping("/navigation-capture/start")
    public Result<Map<String, Object>> startNavigationCapture(@RequestBody(required=false) Map<String,String> request) {
        try {
            Map<String, Object> context = new java.util.LinkedHashMap<>();
            context.put("mapName", mapController.navigationMapName());
            context.put("rosConnected", bridgeService.isConnected());
            context.put("localizationTiming", bridgeService.localizationTiming(null));
            context.put("globalFootprintPaddingM", mapController.getGlobalFootprintPadding());
            context.put("geometry", mapController.navigationGeometrySnapshot());
            if(obstacleGuardService!=null) context.put("radarAtStart",obstacleGuardService.info());
            if(hardwareService!=null) {
                context.put("stopDistanceM",hardwareService.getObstacleStopDistance());
                context.put("plcChannelsAtStart",hardwareService.plcChannels());
            }
            Map<String,Object> state = localizationTrace.startNavigationCapture(context);
            if (request != null && "1".equals(request.get("combined"))) fastLioCapture.start(state);
            return Result.OK(state);
        } catch (IllegalArgumentException e) {
            return Result.error(e.getMessage());
        }
    }

    @PostMapping("/navigation-capture/finish")
    public Result<Map<String, Object>> finishNavigationCapture(@RequestBody Map<String, String> request) {
        try {
            Map<String,Object> nav = localizationTrace.finishNavigationCapture(request.get("captureId"));
            String manual = request.get("manualEvents");
            if (manual != null && manual.length() <= 65536)
                nav.put("manualBrowserEvents", manual.split("\n", 201));
            return Result.OK("1".equals(request.get("combined")) ? fastLioCapture.finish(nav) : nav);
        } catch (IllegalArgumentException e) {
            return Result.error(e.getMessage());
        }
    }

    @GetMapping("/runtime-state")
    @ApiOperation("只读恢复导航页面的当前地图、位姿和任务状态")
    public Result<Map<String, Object>> runtimeState() {
        Map<String, Object> state = pushService.navigationSnapshot();
        state.put("localizationTrace", localizationTrace.status());
        state.put("mapName", mapController.navigationMapName());
        state.put("rosConnected", bridgeService.isConnected());
        state.put("localizationTiming",bridgeService.localizationTiming(null));
        Map<String, Object> pose = bridgeService.getNavigationDisplayPose();
        if (pose != null) state.put("pose", pose);
        state.put("localization", isLocalizationReady().getResult());
        return Result.OK(state);
    }

    @GetMapping("/localization-ready")
    @ApiOperation("查询 AMCL 收敛等待是否完成")
    public Result<Map<String, Object>> isLocalizationReady() {
        long now     = System.currentTimeMillis();
        long last    = lastGlobalLocalizationTime.get();
        long elapsed = now - last;
        boolean ready = canCheckNavigation();

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("ready",       ready);
        result.put("converged", lastRefinementConverged && bridgeService.isAmclConverged(CONVERGENCE_COV_THRESHOLD));
        result.put("refining", refiningLocalization);
        result.put("requiresGoalCheck", true);
        result.put("elapsed",     elapsed);
        result.put("waitMs",      MIN_CONVERGENCE_MS);
        result.put("remainingMs", ready ? 0 : Math.max(0, MIN_CONVERGENCE_MS - elapsed));
        result.put("covXX",       bridgeService.getLastAmclCovXX());
        result.put("covYY",       bridgeService.getLastAmclCovYY());
        result.put("covThreshold", CONVERGENCE_COV_THRESHOLD);
        result.put("message",     ready
                ? "等待结束；发送导航目标时会重新检查最新定位及里程计"
                : initialPoseMismatchMessage != null ? initialPoseMismatchMessage
                : refiningLocalization ? "初始定位检查仍在进行，请等待检查结束"
                : "定位设置后的等待期尚未结束");
        return Result.OK(result);
    }

    // ===================== 原地旋转安全判定 =====================

    /**
     * 查询当前是否满足原地旋转条件(扫转圆内无障碍物)。
     *
     * 扒粮机 5.5m×2.1m,原地转一圈扫出来的是一个圆,这个圆比车身本身大得多
     * (旋转中心在底盘中心时半径约 2.94m,即需要近 6m 直径的净空)。转之前必须确认这个圆是空的。
     *
     * 判定基于 /cloud_registered 全量点云(抽稀前)按 1° 分扇区累积的滚动窗口,
     * 详见 RotationSafetyService。
     *
     * ⚠ 本接口只做判定,不下发任何旋转指令。
     * ⚠ 覆盖率不足时一律返回 canRotate=false —— 扇区没有数据是"不知道",不是"安全"。
     */
    @GetMapping("/rotate-check")
    @ApiOperation("查询当前是否满足原地旋转条件")
    public Result<Map<String, Object>> rotateCheck() {
        Map<String, Object> r = rotationSafetyService.check();
        log.info("[旋转判定] canRotate={}, 最近障碍物={}m, 需要≥{}m, 覆盖率={}",
                r.get("canRotate"), r.get("minClearanceM"),
                r.get("requiredRadiusM"), r.get("coverage"));
        return Result.OK(r);
    }

    // ===================== 手动模式切换 =====================

    @PostMapping("/mode/{mode}")
    @ApiOperation("手动切换 navMode (nav / mapping)")
    public Result<Void> switchMode(@PathVariable String mode) {
        if ("nav".equalsIgnoreCase(mode)) {
            bridgeService.setNavMode(true);
            return Result.OK("已切到导航模式 (位姿来源: /amcl_pose)");
        } else if ("mapping".equalsIgnoreCase(mode)) {
            bridgeService.setNavMode(false);
            return Result.OK("已切到建图模式 (位姿来源: /Odometry)");
        } else {
            return Result.error("无效模式,可选: nav | mapping");
        }
    }


    @Autowired
    private RobotHardwareService hardwareService;

    /**
     * fast_lio 掉线看门狗。前端轮询它就能知道"现在是不是 camera_init 没了"，
     * 不用等 WebSocket 那条一次性的 fastlio_lost 推送（刷新页面就丢了）。
     */
    @Autowired
    private org.jeecg.modules.ros2.service.FastLioWatchdogService fastLioWatchdogService;

// ─── 新接口 1: 紧急停车 ───────────────────────────────────────────────────

    /**
     * 硬件级紧急停车。
     * 立即清除 PLC 全部方向 M 位 + 速度归零。
     * 比 cancel() 更彻底: cancel() 依赖 Nav2 Action; 此接口直达 PLC。
     */
    @PostMapping("/emergency-stop")
    @ApiOperation("硬件紧急停车 (直达 PLC)")
    public Result<Void> emergencyStop() {
        hardwareService.emergencyStop();
        maneuverService.abort("急停");
        if (bridgeService.isConnected()) navigationService.cancelNavigation();
        return Result.OK("🛑 紧急停车已执行");
    }

    /**
     * 解除 Java 侧急停锁。
     * 只恢复 cmd_vel 转发能力, 不替代 PLC/现场报警复位。
     */
    @PostMapping("/emergency-stop/clear")
    @ApiOperation("解除 Java 侧急停锁")
    public Result<Void> clearEmergencyStop() {
        if (bridgeService.hasOutstandingParkingPath()) {
            bridgeService.cancelParkingPath();
            return Result.error("固定轨迹还未确认停止，急停锁保持");
        }
        if (!hardwareService.isEmergencyStopActive()) return Result.OK("急停锁未生效");
        if (maneuverService.isRunning() || hardwareService.isTestActive() || hardwareService.isManeuverActive())
            return Result.error("请先取消任务并松开手动控制");
        RobotHardwareService.PlcStatus fb=hardwareService.readStatus();
        if (!hardwareService.hasFreshFeedback() || hardwareService.isPlcFaultActive() || fb.isExternalStop()
                || fb.isFault() || fb.isFaultEmergencyStop() || fb.isFaultBumper())
            return Result.error("请先在现场排除急停、碰撞和底盘故障，确认 PLC 反馈正常");
        if (fb.isWalking() || fb.getFeedbackSpeed()!=0 || fb.getFeedbackMotorRpm()!=0
                || hardwareService.getLastRpm()!=0 || hardwareService.getCurrentMode()!=RobotHardwareService.DriveMode.STOP)
            return Result.error("尚未确认停稳，保持急停锁");
        try { hardwareService.clearEmergencyStopLock(); }
        catch (IllegalStateException e) { return Result.error(e.getMessage()); }
        if (hardwareService.isEmergencyStopActive()) return Result.error("复位未完成，请检查 PLC");
        return Result.OK("急停锁已解除，请核对车身位置再发起任务");
    }

// ─── 新接口 2: PLC 实时状态查询 (前端每秒轮询) ───────────────────────────

    /**
     * 查询底盘 PLC 实时状态。
     * 前端用于在导航监控面板显示:
     *   - 当前驱动模式 (STRAIGHT_FORWARD / ROTATE_LEFT 等)
     *   - 实际 RPM 和转向角
     *   - V 区反馈位 (真实运行状态)
     *   - 障碍物最近距离 + 是否触发停车
     */
    @GetMapping("/plc-status")
    @ApiOperation("查询底盘 PLC 实时状态")
    public Result<?> getPlcStatus() {
        return Result.OK(hardwareService.readStatus());
    }

// ─── 新接口 3: 设置障碍物停车阈值 ─────────────────────────────────────────

    @PostMapping("/obstacle-threshold")
    @ApiOperation("设置障碍物紧急停车距离阈值(m)")
    public Result<Void> setObstacleThreshold(@RequestParam double distanceMeters) {
        // 动态调整 (需在 RobotHardwareService 增加 setter)
        hardwareService.setObstacleStopDistance(distanceMeters);
        return Result.OK("障碍物停车阈值已设为 " + distanceMeters + "m");
    }

    // ==================== fast_lio 掉线看门狗 ====================

    /**
     * fast_lio 存活状态。
     *   state=ok       正常
     *   state=degraded 进程还在但 Java 收不到 /Odometry（多半是 rosbridge 订阅，会自愈）
     *   state=dead     进程没了 —— Nav2 会刷 Invalid frame ID "camera_init"，车已被急停锁住，
     *                  确认现场安全后调 POST /ros2/mapping/recover-stack 重启整栈
     */
    @GetMapping("/fastlio-status")
    @ApiOperation("fast_lio 掉线看门狗状态")
    public Result<java.util.Map<String, Object>> fastlioStatus() {
        return Result.OK(fastLioWatchdogService.status());
    }

    /** 人工确认已处理完（重启栈 + 重设初始位姿），把看门狗状态归位 */
    @PostMapping("/fastlio-ack")
    @ApiOperation("人工确认 fast_lio 掉线告警已处理")
    public Result<String> fastlioAck() {
        fastLioWatchdogService.acknowledge();
        return Result.OK("已确认");
    }
}
