package org.jeecg.modules.ros2.service;

import com.alibaba.fastjson.JSONObject;
import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;
import org.jeecg.modules.ros2.controller.MapController;
import org.jeecg.modules.ros2.model.DemoRoute;
import org.jeecg.modules.ros2.model.ParkingBay;
import org.jeecg.modules.ros2.service.NarrowPassages.Zone;
import org.jeecg.modules.ros2.service.ParkingRouteStore.Segment;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.jeecg.modules.ros2.service.ObstacleGuardService.*;

/**
 * 导航任务编排：Nav2 负责路上(直行模式弧线 + 限制倒车)，本服务负责起点和终点的机动。
 *
 * <pre>
 *   发目标 ─→ ① 起点预旋转：目标在身后(方位差 > pre-rotate-min-deg)且净空够 → 原地转向目标方位
 *          ─→ ② 交给 Nav2(有侧向对位时开到"终点右移 sideApproach"的预备位)
 *          ─→ Nav2 到达 ─→ ③ 终点对位：原地转到目标朝向 → 平移消掉横向偏差(含侧向对位那段)
 *          ─→ Nav2 失败 ─→ ④ 窄通道侧移：一侧贴得太近 → 平移摆到中间 → 重发一次目标
 * </pre>
 *
 * 为什么不让 Nav2 自己在路上转/平移：底盘一次只能处于一种模式，切模式要停车等舵轮转到位，
 * Nav2 Humble 没有能表达这种约束的控制器(RPP 连原地转和倒车都不许同时开)。
 *
 * ⚠ 安全：每个机动动作前都要同时过「点云」和「静态地图」两道判定，任一不过就不动(fail-safe)。
 *   点云管动态物但车身后段被自己挡住看不全，静态地图管墙和料堆但看不到人 —— 两道都过也不是绝对安全，
 *   所以速度必须慢、单次平移距离有上限。
 */
@Slf4j
@Service
public class ManeuverService {

    @Autowired private RobotHardwareService  hw;
    @Autowired private ROS2BridgeService     bridge;
    @Autowired private RotationSafetyService rotationSafety;
    @Autowired private ObstacleGuardService  guard;
    @Autowired private NavigationService     navigation;
    @Autowired private MapController         mapController;
    @Autowired private WebSocketPushService  push;
    @Autowired private LocalizationTrace localizationTrace;

    /** 总开关。false 时退化成"直接把目标交给 Nav2"，和以前一样 */
    @Value("${plc.maneuver.enabled:true}")
    private volatile boolean enabled;

    /** 目标方位与车头朝向相差超过这个角度才预旋转(目标在身后)。小于它交给 Nav2 走弧线 */
    @Value("${plc.maneuver.pre-rotate-min-deg:100}")
    private volatile double preRotateMinDeg;

    /** Nav2 到达后是否做终点对位(转到目标朝向 + 横向纠偏)。侧向对位的目标不受它控制，总会做 */
    @Value("${plc.maneuver.goal-align:true}")
    private volatile boolean goalAlign;

    @Value("${plc.maneuver.yaw-tol-deg:3.0}")
    private volatile double yawTolDeg;

    @Value("${plc.maneuver.lateral-tol-m:0.05}")
    private volatile double lateralTolM;

    /** 单次平移最大距离。车身后段两侧雷达看不全，不许一口气横移太远 */
    @Value("${plc.maneuver.lateral-max-m:1.0}")
    private volatile double lateralMaxM;

    /** 平移后车身侧边离障碍至少还要留多少 */
    @Value("${plc.maneuver.lateral-margin-m:0.3}")
    private volatile double lateralMarginM;

    @Value("${plc.maneuver.rotate-rpm:150}")
    private volatile int rotateRpm;
    @Value("${plc.maneuver.rotate-slow-rpm:50}")
    private volatile int rotateSlowRpm;
    /** 离目标角度小于它换慢速 */
    @Value("${plc.maneuver.rotate-slow-deg:15}")
    private volatile double rotateSlowDeg;

    @Value("${plc.maneuver.lateral-rpm:100}")
    private volatile int lateralRpm;
    @Value("${plc.maneuver.lateral-slow-rpm:40}")
    private volatile int lateralSlowRpm;
    @Value("${plc.maneuver.lateral-slow-m:0.2}")
    private volatile double lateralSlowM;

    /** 单个机动动作最长时间(含切模式等舵轮) */
    @Value("${plc.maneuver.timeout-ms:60000}")
    private volatile long timeoutMs;

    @Value("${plc.maneuver.demo-rotation-timeout-ms:120000}")
    private long demoRotationTimeoutMs = 120000;

    @Value("${ros.navigation.demo-leg-timeout-ms:180000}")
    private long demoLegTimeoutMs = 180000;

    /** 停车后等多久再做判定：旋转判定要累积 ~1s 的点云扇区，车刚停时是空的 */
    @Value("${plc.maneuver.settle-ms:1500}")
    private volatile long settleMs;

    /** Nav2 失败后是否尝试窄通道侧移 + 重发一次 */
    @Value("${plc.maneuver.plan-corners:true}")
    private boolean planCorners = true;

    @Value("${plc.maneuver.corridor-shift:true}")
    private volatile boolean corridorShift;
    /** 较近那一侧净空小于它才算"太挤"，否则失败原因不在侧向，侧移没意义 */
    @Value("${plc.maneuver.corridor-tight-m:0.4}")
    private volatile double corridorTightM;
    @Value("${plc.maneuver.corridor-shift-max-m:0.6}")
    private volatile double corridorShiftMaxM;

    @Value("${ros.navigation.localization-check-timeout-ms:8000}")
    private long localizationCheckTimeoutMs = 8000;
    @Value("${ros.navigation.localization-stable-updates:3}")
    private int localizationStableUpdates = 3;
    @Value("${ros.navigation.localization-max-correction-m:0.25}")
    private double localizationMaxCorrectionM = 0.25;
    @Value("${ros.navigation.localization-max-correction-deg:3.0}")
    private double localizationMaxCorrectionDeg = 3.0;
    // Only BEFORE a new goal, while odometry confirms stationary, allow bounded settling.
    @Value("${ros.navigation.localization-settle-max-correction-m:1.0}")
    private double localizationSettleMaxCorrectionM=1.0;
    @Value("${ros.navigation.localization-settle-max-correction-deg:15.0}")
    private double localizationSettleMaxCorrectionDeg=15.0;
    private final AtomicLong preparationSequence = new AtomicLong();

    private static final class StablePose {
        final double[] pose;
        final ROS2BridgeService.AmclSample sample;
        StablePose(double[] pose, ROS2BridgeService.AmclSample sample) { this.pose = pose; this.sample = sample; }
    }
    private static final class LocalizationRefused extends Refused {
        final Map<String, Object> data;
        LocalizationRefused(String message, Map<String, Object> data) { super(message); this.data = data; }
    }

    private static final class Mission {
        final long id;
        final long startedAtMs = System.currentTimeMillis();
        volatile double gx, gy, gth;
        final double side;
        DemoRoute demo;
        ParkingRouteStore.Route parkingRoute;
        boolean returnOnly;
        double[] destination;
        boolean outbound;
        ParkingRouteStore.Segment[] previewOut, previewBack;
        ParkingRouteStore.Segment[] exitSegments;
        String fixedLegStatus;
        volatile boolean parkingControl;
        // 仅起点的矩形尾角命中时使用，离开后不再开启。
        volatile boolean forwardStart;
        volatile int demoLeg;
        /** 精确停车：到达后原地转 + 平移对位；false = 到附近就算完成 */
        final boolean precise;
        volatile boolean aborted;
        volatile boolean finished;
        volatile ROS2BridgeService.AmclSample poseSample;
        long unmatchedSinceMs;
        long lastTimingLogMs;
        /** 当前在等哪次 Nav2 目标的结果：发目标时刻(纳秒)，0 = 没在等 */
        volatile long waitingSinceNs;
        volatile TrackingLeg tracking;
        volatile DriveRequest request;
        volatile LegDiagnostics diagnostics = new LegDiagnostics();
        volatile boolean shiftTried;
        volatile boolean cornerActive;
        volatile CornerPlanner.Plan plannedCorner;
        volatile Zone passage;
        volatile boolean passageRunning;
        final java.util.Set<String> passed = new java.util.HashSet<>();
        List<Zone> zones = java.util.Collections.emptyList();
        String cornerMap;
        boolean cornerTried;
        Mission(long id, double gx, double gy, double gth, double side, boolean precise) {
            this.id = id; this.gx = gx; this.gy = gy; this.gth = gth; this.side = side; this.precise = precise;
        }
    }

    /** 拒绝执行：判定没过，车一动没动，可以放心走下一步(比如交给 Nav2) */
    private static class Refused extends Exception {
        Refused(String m) { super(m); }
    }

    private static final class Aborted extends RuntimeException {
        Aborted(String m) { super(m); }
    }

    private final AtomicLong seq = new AtomicLong();
    private volatile Mission mission;
    private final Object missionLock = new Object();
    private final NarrowPassages passages = new NarrowPassages();
    private volatile String teachingMap;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "maneuver");
        t.setDaemon(true);
        return t;
    });

    /**
     * 发目标后这么久还没收到任何 /plan，就判定"规划不出来"。
     * 起点压障碍(Starting point in lethal space)时 Nav2 自己要把 清图→等待 恢复动作轮 6 遍才报失败，
     * 半分钟以上干等；这里提前取消，诊断并侧移重试。要大于 Smac 的 max_planning_time(18s)，否则正常的慢规划会被误杀
     */
    @Value("${plc.maneuver.plan-timeout-ms:22000}")
    private volatile long planTimeoutMs;

    @Value("${ros.navigation.max-path-deviation-m:0.35}")
    private double maxPathDeviationM = 0.35;

    @Value("${ros.navigation.wall-replan-attempts:2}")
    private int wallReplanAttempts = 2;

    // 停车后舵轮回正期间，雷达仍可能沿旧舵角判定。共用等舵窗口，不延长停车确认时间。
    @Value("${ros.nav2.progress-allowance-s:32.0}")
    private double steeringWaitS = 32.0;

    @Value("${ros.navigation.steering-pause-max-s:30.0}")
    private double steeringPauseMaxS = 30.0;

    @Value("${ros.navigation.obstacle-wait-s:5.0}")
    private volatile double obstacleWaitS = 5.0;

    @Value("${ros.navigation.obstacle-timeout-s:60.0}")
    private double obstacleTimeoutS = 60.0;

    @Value("${ros.navigation.stop-confirm-timeout-s:8.0}")
    private double stopConfirmTimeoutS = 8.0;

    @Value("${ros.navigation.forward-tail-overlay-enabled:false}")
    private boolean forwardTailOverlayEnabled;

    private static final class DriveRequest {
        final double linear, angular;
        final long receivedNs = System.nanoTime();
        final TrackingLeg leg;
        boolean sent;

        DriveRequest(double linear, double angular, TrackingLeg leg) {
            this.linear = linear;
            this.angular = angular;
            this.leg = leg;
        }
    }

    /** Per send, including approach legs and retries. /plan has no goal UUID. */
    private static final class TrackingLeg {
        final long startedNs = System.nanoTime();
        final double[] goal;
        double[] waitingCenter;
        volatile boolean received;
        volatile Zone diversion;
        volatile NavigationGeometry.TrackingPath validatedPath;
        volatile boolean cornerCandidate;
        volatile boolean stopping, cancelled;
        final int retry;
        double[] restartCenter;
        volatile boolean madeProgress;
        double[] progressCenter;
        long progressNs;
        long progressCheckNs;
        long steeringPausedNs;
        RobotHardwareService.SteeringFeedback lastSteeringSample;
        RobotHardwareService.SteeringFeedback lastSteeringChange;
        double steeringReferenceDeg;
        long blockedStartNs;

        boolean stalled(double[] center, long now, double allowanceS, double steeringBudgetS,
                        RobotHardwareService.SteeringFeedback steering) {
            if (progressCenter == null || Math.hypot(center[0]-progressCenter[0], center[1]-progressCenter[1]) >= 0.10) {
                progressCenter = center;
                progressNs = now;
                progressCheckNs = now;
                steeringPausedNs = 0;
                lastSteeringChange = null;
            }

            // Two distinct fresh VW1208 samples are required. Never count target angle or a frozen sample.
            long freshNs = 1_500_000_000L;
            if (steering == null || !Double.isFinite(steering.angleDeg)
                    || now - steering.receivedNs < 0 || now - steering.receivedNs > freshNs) {
                lastSteeringSample = null;
                lastSteeringChange = null;
            } else if (lastSteeringSample == null || steering.receivedNs > lastSteeringSample.receivedNs) {
                if (lastSteeringSample == null || steering.receivedNs - lastSteeringSample.receivedNs > freshNs) {
                    steeringReferenceDeg = steering.angleDeg;
                    lastSteeringChange = null;
                } else if (Math.abs(steering.angleDeg - steeringReferenceDeg) >= 0.5) {
                    steeringReferenceDeg = steering.angleDeg;
                    lastSteeringChange = steering;
                }
                lastSteeringSample = steering;
            }

            if (lastSteeringChange != null && now - lastSteeringChange.receivedNs <= freshNs) {
                steeringPausedNs = Math.min((long) (steeringBudgetS * 1e9),
                        steeringPausedNs + Math.min(now - progressCheckNs, freshNs));
            }
            progressCheckNs = now;
            return now - progressNs - steeringPausedNs >= allowanceS * 0.875 * 1e9;
        }

        TrackingLeg(double[] goal, int retry) {
            this.goal = goal;
            this.retry = retry;
        }
    }

    private final java.util.concurrent.ScheduledExecutorService drivingGuard =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "navigation-footprint");
                t.setDaemon(true);
                return t;
            });

    // /rosout has no goal UUID. Use these observations only to explain a failure, never to authorize motion.
    static final class LegDiagnostics {
        volatile int plans, noPath, stalled, collision;
        volatile String blocked;

        void warning(String line) {
            String lower = line.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("starting point in lethal space")) blocked = "起点被占用";
            else if (lower.contains("goal point in lethal space")) blocked = "目标点被占用";
            else if (lower.contains("no valid path found")) noPath++;
            else if (lower.contains("failed to make progress")) stalled++;
            else if (lower.contains("detected collision ahead")) collision++;
        }

        String summary() {
            StringBuilder text = new StringBuilder("；本段收到路径 ").append(plans).append(" 次");
            if (blocked != null) text.append("，规划器提示").append(blocked);
            if (noPath > 0) text.append("，未找到可行路径 ").append(noPath).append(" 次");
            if (stalled > 0) text.append("，行驶进展不足 ").append(stalled).append(" 次");
            if (collision > 0) text.append("，控制器预测碰撞 ").append(collision).append(" 次");
            return text.toString();
        }
    }
    private final java.util.concurrent.ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "maneuver-timer");
                t.setDaemon(true);
                return t;
            });

    @PostConstruct
    public void init() {
        if (!Double.isFinite(steeringWaitS) || steeringWaitS <= 0) throw new IllegalArgumentException("等舵窗口必须为正数");
        if (!Double.isFinite(obstacleWaitS) || obstacleWaitS <= 0) throw new IllegalArgumentException("避障等待时间必须为正数");
        if (!Double.isFinite(steeringPauseMaxS) || steeringPauseMaxS < 0) throw new IllegalArgumentException("打舵暂停进展计时上限无效");
        if (!Double.isFinite(obstacleTimeoutS) || obstacleTimeoutS <= 0) throw new IllegalArgumentException("障碍等待上限必须为正数");
        if (!Double.isFinite(stopConfirmTimeoutS) || stopConfirmTimeoutS < 1) throw new IllegalArgumentException("停车确认时间至少为1秒");
        if (wallReplanAttempts < 1) throw new IllegalArgumentException("避障重规划次数必须为正数");
        guard.setForwardMotion(this::forwardMotion);
        bridge.setVelocityIntercept(this::interceptVelocity);
        if (!Double.isFinite(maxPathDeviationM) || maxPathDeviationM <= 0) {
            throw new IllegalArgumentException("ros.navigation.max-path-deviation-m 必须为正数");
        }
        bridge.addNavTerminalListener(this::onNavTerminal);
        bridge.addPlanListener(() -> {
            Mission m = mission;
            if (m != null && m.waitingSinceNs != 0) m.diagnostics.plans++;
        });
        bridge.setNavigationWarning(line -> {
            Mission m = mission;
            if (m != null && m.waitingSinceNs != 0) m.diagnostics.warning(line);
        });
        timer.scheduleWithFixedDelay(this::monitorLocalization, 200, 200, java.util.concurrent.TimeUnit.MILLISECONDS);
        drivingGuard.scheduleWithFixedDelay(this::monitorDriving, 0, 100, java.util.concurrent.TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(this::samplePassage, 0, 100, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void destroy() {
        abort("服务关闭");
        worker.shutdownNow();
        timer.shutdownNow();
        drivingGuard.shutdownNow();
    }

    // ======================== 对外 ========================

    /** 目标点放不下车身时抛出，带上车身框和压到的障碍格，前端直接画出来看哪里压住了 */
    public static final class GoalRejectedException extends IllegalArgumentException {
        public final Map<String, Object> data;
        GoalRejectedException(String msg, Map<String, Object> data) { super(msg); this.data = data; }
    }

    /**
     * 开始一次导航任务(异步)。
     *
     * 旧调用按车头雷达位置传入。新版页面使用 center=true 的重载按底盘中心传入。
     * 两种入口返回的任务位姿均沿用雷达坐标，避免改变旧任务回放语义。
     *
     * 目标位姿放不下车身时先在附近微调(朝向 / 横向)：点击和拖箭头都有几厘米、几度的手抖，
     * 窄车位差 2° 车尾就压墙，不能因为这个直接拒绝。
     *
     * @param theta 目标朝向(rad)，null = 取"当前位置 → 目标"的方位角
     * @param side  侧向对位距离(m，左正)，null/0 = 不用
     * @return x/y/theta 实际采用的(可能微调过)目标；note 微调/余量提示
     */
    public Map<String, Object> startMission(double x, double y, Double theta, Double side, boolean precise) {
        return startMission(x, y, theta, side, precise, false);
    }

    public Map<String, Object> startMission(double x, double y, Double theta, Double side, boolean precise, boolean center) {
        if (!(hw.getObstacleStopDistance() > 0) || !Double.isFinite(hw.getObstacleStopDistance())) {
            throw new IllegalArgumentException("自动导航需要启用雷达障碍停车距离");
        }
        if (isDemoRunning()) throw new IllegalArgumentException("请先取消演示路线");
        if (bridge.hasOutstandingParkingPath()) throw new IllegalArgumentException("固定轨迹尚未确认停止");
        double s = side == null ? 0 : side;
        if (Math.abs(s) > lateralMaxM) {
            throw new IllegalArgumentException(String.format("侧向对位 %.2fm 超过单次平移上限 %.2fm", s, lateralMaxM));
        }
        long preparationId = preparationSequence.incrementAndGet();
        StablePose checked;
        try { checked = awaitStablePose(null, preparationId); }
        catch (LocalizationRefused e) { throw new GoalRejectedException(e.getMessage(), e.data); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalArgumentException("定位检查被中断，本次目标未执行"); }
        catch (Refused e) { throw new IllegalArgumentException(e.getMessage()); }
        double[] cur = checked.pose;
        Map<String, Object> startDiagnostic = collisionData(cur, mapController.getGlobalFootprintPadding(), "start");
        boolean forwardStart = ((Number) startDiagnostic.get("bodyCount")).intValue() > 0;
        if (forwardStart && (!forwardTailOverlayEnabled || hw.isEmergencyStopActive() || hw.isPlcFaultActive() || hw.isTestActive()
                || hw.getCurrentMode() != RobotHardwareService.DriveMode.STOP || hw.getLastRpm() != 0
                || isRunning() || !mapController.canDepartForward(cur))) {
            throw new GoalRejectedException("起点实车轮廓与静态地图障碍相交：" + startDiagnostic.get("sideSummary")
                    + "。已标出命中格，请核对定位与地图，本次目标未执行", startDiagnostic);
        }
        // 不指定朝向 = 车身轴线顺着"当前位置→目标"的连线：目标在车头这半边就车头朝行进方向(开过去)，
        // 在车尾这半边就车尾朝行进方向(倒过去，车头朝向基本不变)。
        //   · 纯方位角(v1)：点车后方变成要求掉头停车，倒几米的事被规划成绕一大圈(2026-09-14)
        //   · 保持当前车头朝向(v2)：点侧面/拐角后的目标，到了还得朝原方向 → 路径 S 形来回调(2026-09-15 "规划很繁琐")
        double base;
        if (theta != null) {
            base = theta;
        } else if (cur == null) {
            base = 0;
        } else {
            double[] origin = center ? bodyToMap(cur, ObstacleGuardService.CHASSIS_X, ObstacleGuardService.CHASSIS_Y) : cur;
            double bearing = Math.atan2(y - origin[1], x - origin[0]);
            if (center && Math.hypot(y - origin[1], x - origin[0]) < 1e-6) bearing = cur[2];
            base = Math.abs(wrap(bearing - cur[2])) <= Math.PI / 2 ? bearing : wrap(bearing + Math.PI);
        }

        double[] fit = findGoalFit(x, y, base, s, theta != null, center);
        if (fit == null) {
            double[] radar = goalRadar(x, y, base, center);
            x = radar[0];
            y = radar[1];
            Map<String, Object> d = collisionData(new double[]{x, y, base}, 0, "goal");
            if (((Number) d.get("bodyCount")).intValue() == 0 && s != 0) {
                d = collisionData(new double[]{x + s * Math.sin(base), y - s * Math.cos(base), base}, 0, "preparation");
            }
            List<double[]> hits = (List<double[]>) d.get("hits");
            throw new GoalRejectedException(String.format(
                    "%s车身放不下(红框为车身，红点为压到的障碍格，共 %d 处)。%s",
                    theta != null ? "该朝向附近(±6°、横向±0.2m)" : "任何朝向", hits.size(),
                    theta != null ? "换位置，或拖箭头时对齐车位方向" : "离障碍远一点，或用「指定朝向目标」按车位方向拖"), d);
        }
        double gx = fit[0], gy = fit[1], th = fit[2];
        if (forwardStart) {
            double[] from = bodyToMap(cur, CHASSIS_X, CHASSIS_Y);
            double[] to = bodyToMap(new double[]{gx, gy, th}, CHASSIS_X, CHASSIS_Y - s);
            if ((to[0]-from[0])*Math.cos(cur[2]) + (to[1]-from[1])*Math.sin(cur[2]) <= 0) {
                throw new GoalRejectedException("起点矩形尾角有占用，只能向前驶离，禁止向后起步", startDiagnostic);
            }
            startDiagnostic.put("forwardStart", true);
            startDiagnostic.put("bodyFootprint", NavigationGeometry.forwardHull(cur, 0, 0));
            startDiagnostic.put("bodyHits", java.util.Collections.emptyList());
            startDiagnostic.put("bodyCount", 0);
            startDiagnostic.put("paddingHits", startDiagnostic.get("hits"));
            startDiagnostic.put("paddingCount", ((List<?>) startDiagnostic.get("hits")).size());
            startDiagnostic.put("sideSummary", "仅矩形尾角及余量命中，等待前进轨迹检查");
        }
        Map<String, Object> targetDiagnostic = fit[4] == 0
                ? collisionData(new double[]{gx, gy, th}, mapController.getGlobalFootprintPadding(), "goal") : null;

        StringBuilder note = new StringBuilder();
        double dTh = Math.toDegrees(wrap(th - base)), dLat = fit[3];
        if (Math.abs(dTh) > 0.5 || Math.abs(dLat) > 0.01) {
            note.append(String.format("%s放不下，已微调: 朝向%+.0f° 横向%+.2fm", theta != null ? "原位姿" : "按行进方向", dTh, dLat));
        }
        if (fit[4] == 0) {
            // 实车放得下但带外扩放不下：不拦，Smac 按外扩判碰撞，大概率只能停到附近(容差 0.5m)再靠终点对位补
            if (note.length() > 0) note.append("；");
            note.append(String.format("车身四周余量不足 %.2fm(ros.nav2.footprint-padding)，Nav2 可能停不到正位",
                    mapController.getGlobalFootprintPadding()));
        }
        if (((Number) startDiagnostic.get("paddingCount")).intValue() > 0) {
            if (note.length() > 0) note.append("；");
            if (forwardStart) note.append("起点仅矩形尾角有占用，将核验前进轨迹，禁止倒车和原地旋转");
            else note.append("起点实车未压线，但安全余量内有障碍：").append(startDiagnostic.get("sideSummary"));
        }
        Mission m;
        synchronized (missionLock) {
            if (preparationSequence.get() != preparationId) throw new IllegalArgumentException("目标检查已被取消或新请求覆盖");
            if (passages.teaching()) throw new IllegalArgumentException("请先结束窄弯示教");
            if (hw.isTestActive()) throw new IllegalArgumentException("请先松开手动控制按钮");
            if (bridge.planningPreview()) throw new IllegalArgumentException("正在请求 Nav2 路线预览");
            if (isDemoRunning()) throw new IllegalArgumentException("请先取消演示路线");
            if (bridge.hasOutstandingParkingPath()) throw new IllegalArgumentException("固定轨迹尚未确认停止");
            if (forwardStart && (isRunning() || hw.isEmergencyStopActive()
                    || hw.getCurrentMode() != RobotHardwareService.DriveMode.STOP || hw.getLastRpm() != 0))
                throw new IllegalArgumentException("尾角起步要求车辆停稳且无急停");
            abort("新目标覆盖");
            // Only a validated new goal may release the existing Java emergency-stop lock.
            if (!forwardStart && hw.isEmergencyStopActive()) {
                log.warn("[导航目标] 定位和静态地图检查通过，解除 Java 侧急停锁");
                hw.clearEmergencyStopLock();
            }
            hw.resetReverseTracker();
            m = new Mission(seq.incrementAndGet(), gx, gy, th, s, precise || s != 0);
            m.forwardStart = forwardStart;
            m.poseSample = checked.sample;
            mission = m;
        }
        log.info("[任务#{}] 目标(雷达) ({}, {}) 朝向 {}°{}{}{} {}", m.id, fmt(gx), fmt(gy), fmt(Math.toDegrees(th)),
                theta == null ? "(自动)" : "", s != 0 ? " 侧向对位 " + fmt(s) + "m" : "",
                m.precise ? " 精确停车" : " 非固定(到附近即停)", note);
        if (note.length() > 0) status(m, "navigating", note.toString(), true);
        worker.submit(() -> runStart(m));

        Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("x", gx);
        r.put("y", gy);
        r.put("theta", th);
        r.put("note", note.toString());
        r.put("missionId", m.id);
        if (!((List<?>) startDiagnostic.get("hits")).isEmpty()) r.put("diagnostic", startDiagnostic);
        else if (targetDiagnostic != null) r.put("diagnostic", targetDiagnostic);
        return r;
    }

    public long startDemo(DemoRoute route) {
        route.validate();
        // 与地图切换入口使用同一把锁，锁内只登记任务。
        synchronized (mapController) {
            synchronized (missionLock) {
                if (passages.teaching() || isRunning() || bridge.planningPreview() || bridge.hasOutstandingParkingPath()) throw new IllegalArgumentException("已有导航任务或固定轨迹尚未确认停止");
                if (!route.mapName.equals(mapController.navigationMapName())) {
                    throw new IllegalArgumentException("请先加载演示路线所属地图");
                }
                preparationSequence.incrementAndGet();
                Mission m = new Mission(seq.incrementAndGet(), route.exit[0], route.exit[1], route.exit[2], 0, false);
                m.demo = route;
                checkDemoInputs(m);
                mission = m;
                status(m, "checking", "演示路线：检查车位和定位", true);
                worker.submit(() -> runDemoLeg(m, false));
                return m.id;
            }
        }
    }

    public boolean isDemoRunning() {
        Mission m = mission;
        return m != null && (m.demo != null || m.parkingRoute != null || m.passageRunning) && !m.finished;
    }

    public long startParkingRoute(ParkingRouteStore.Route route, boolean returnOnly) {
        return startParkingMission(route, returnOnly, null, null);
    }

    public java.util.List<ParkingPreview.Leg> nav2Preview(ParkingRouteStore.Route route, double[] destination)
            throws java.io.IOException {
        reserveParkingPreview();
        try {
            return bridge.previewRoundTrip(route, destination);
        } finally {
            bridge.releasePreview();
        }
    }

    public double[][] previewReturn(double[] entry) throws java.io.IOException {
        return previewReturn(entry,null);
    }

    public double[][] previewReturn(double[] entry, Map<String,Object> details) throws java.io.IOException {
        reserveParkingPreview();
        try {
            return planApproach(null, entry, null, details);
        } finally {
            bridge.releasePreview();
        }
    }

    public Object passage(String op,NarrowPassages.Request r) throws Exception {
        DemoRoute.validateMapName(r.mapName);
        java.nio.file.Path dir=mapController.passageDirectory();
        if ("discard".equals(op)) {
            passages.end(r,true);
            return Boolean.TRUE;
        }
        if (!r.mapName.equals(mapController.navigationMapName())) throw new IllegalArgumentException("当前地图已变化");
        if ("list".equals(op)) return NarrowPassages.load(dir,r.mapName);
        if ("progress".equals(op)) return passages.progress(r);
        if ("plan".equals(op)) {
            reserveParkingPreview();
            try {
                Zone z=NarrowPassages.draft(r,NarrowPassages.revision(dir,r.mapName),"auto");
                DemoRoute.validatePose(z.entry); DemoRoute.validatePose(z.exit);
                planPassage(z);
                return passagePreview(z);
            } finally { bridge.releasePreview(); }
        }
        if ("finish".equals(op)) {
            if (hw.isTestActive() || !hw.hasFreshFeedback() || hw.readStatus().isWalking()
                    || hw.readStatus().getFeedbackMotorRpm()!=0 || hw.readStatus().getFeedbackSpeed()!=0)
                throw new IllegalStateException("请松开手动控制，等底盘停稳后再结束示教");
            samplePassage();
            return passagePreview(passages.end(r,false));
        }
        synchronized (missionLock) {
            if (isRunning() || passages.teaching() || bridge.planningPreview() || bridge.hasOutstandingParkingPath()
                    || hw.isManeuverActive() || hw.isTestActive()) throw new IllegalStateException("请先结束任务或示教");
            if ("save".equals(op) || "remove".equals(op)) return passages.update(dir,r,"remove".equals(op));
            if (!"begin".equals(op)) throw new IllegalArgumentException("未知操作");
            String reason=hw.jogBlockReason();
            if (reason!=null) throw new IllegalStateException(reason);
            if (!bridge.isNavMode() || !bridge.isConnected() || !bridge.isAmclAlive(60000)
                    || !NavigationGeometry.finitePose(bridge.getEstimatedMapPose())) throw new IllegalStateException("请先完成地图定位");
            Zone z=NarrowPassages.draft(r,NarrowPassages.revision(dir,r.mapName),"teach");
            if (z.inside(bridge.getEstimatedMapPose())) throw new IllegalArgumentException("请从框外入口开始示教");
            teachingMap=z.mapName;
            String token=passages.begin(z);
            samplePassage();
            return java.util.Collections.singletonMap("token",token);
        }
    }

    private void samplePassage() {
        if (!passages.teaching()) return;
        try {
            boolean healthy=bridge.isNavMode() && bridge.isConnected() && bridge.getOdomPose(500)!=null
                    && bridge.isAmclAlive(60000) && teachingMap.equals(mapController.navigationMapName())
                    && hw.hasFreshFeedback() && !hw.isEmergencyStopActive() && !hw.isPlcFaultActive();
            passages.sample(bridge.getEstimatedMapPose(),hw.teachingDirection(),hw.readStatus().getFeedbackAngleDeg(),
                    healthy?null:"定位、地图或底盘反馈异常，示教已失效");
        } catch (RuntimeException e) { passages.sample(null,0,0,"采样失败，请重新示教"); }
    }

    private Zone passagePreview(Zone z) throws java.io.IOException {
        validatePassage(z);
        if (!z.mapName.equals(mapController.navigationMapName())
                || !z.revision.equals(NarrowPassages.revision(mapController.passageDirectory(),z.mapName)))
            throw new IllegalStateException("地图内容已变化，请重新检查");
        return passages.preview(z);
    }

    private void validatePassage(Zone z) {
        if (!enabled || !z.valid) throw new IllegalStateException("通行区地图已变化或底盘机动未启用");
        NarrowPassages.validate(z,mapController.getGlobalFootprintPadding(),guard.planningRadiusM(),
                mapController::knownFreeSweep,cornerPlanner());
        checkContinuousReverse(0,z.segments);
        for (Segment segment:z.segments)
            if ("shift".equals(segment.mode) && Math.abs(parkingOffset(segment.points[0],
                    segment.points[segment.points.length-1],true))>Math.min(corridorShiftMaxM,lateralMaxM)+1e-6)
                throw new IllegalArgumentException("横移超过窄弯上限");
    }

    private void planPassage(Zone z) throws java.io.IOException {
        double[][] path=null;
        try { path=bridge.previewBetween(z.entry,z.exit,"窄弯通行区"); }
        catch (Nav2PreviewPlanner.NoRoute ignored) { /* try a bounded connector */ }
        CornerPlanner planner=cornerPlanner();
        CornerPlanner.Plan candidate=path==null?planner.direct(z.entry,z.exit):planner.find(path);
        if (candidate==null && path!=null && (z.allowShift || z.allowRotate)) {
            for (int i=1;i<path.length;i++) if (parkingOffset(path[i-1],path[i],false)<-.01) {
                candidate=planner.direct(z.entry,z.exit); break;
            }
        }
        if (candidate!=null) {
            try {
                List<Segment> pieces=new java.util.ArrayList<>();
                addPassageDrive(pieces,z.entry,candidate.entry);
                double[] pose=candidate.entry;
                for (ParkingBay.Step step:candidate.actions) {
                    pieces.add(NarrowPassages.action(step,pose));
                    pose=step.at(pose,1);
                }
                addPassageDrive(pieces,pose,z.exit);
                z.segments=pieces.toArray(new Segment[0]);
                validatePassage(z);
                return;
            } catch (java.io.IOException | IllegalArgumentException e) {
                if (path==null) throw e;
                log.info("窄弯组合动作未通过，复核原始轨迹：{}",e.getMessage());
            }
        }
        if (path==null) throw new IllegalArgumentException("未找到可衔接的通行路线");
        z.segments=confirmedSegments(path,z.entry,z.exit);
    }

    private void addPassageDrive(List<Segment> segments,double[] from,double[] to) throws java.io.IOException {
        if (centerDistance(from,to)<.01 && Math.abs(wrap(from[2]-to[2]))<.01) return;
        java.util.Collections.addAll(segments,confirmedSegments(bridge.previewBetween(from,to,"窄弯行驶段"),from,to));
    }

    private CornerPlanner cornerPlanner() {
        double pad = mapController.getGlobalFootprintPadding();
        return new CornerPlanner(pad, corridorTightM, Math.min(corridorShiftMaxM,lateralMaxM),
                lateralMarginM, parkingRotationRadius(pad), mapController::knownFreeSweep);
    }

    private boolean useCornerPlanner() {
        return planCorners && enabled && corridorShift && rotationSafety != null && corridorShiftMaxM > 0;
    }

    private static boolean atCorner(double[] a, double[] b) {
        return centerDistance(a,b) <= 0.12 && Math.abs(wrap(a[2]-b[2])) <= Math.toRadians(2);
    }

    // Only ComputePathToPose calls here. Do not arm any action until both connections are valid.
    private double[][] planApproach(Mission m, double[] goal, String map, Map<String,Object> details)
            throws java.io.IOException {
        double[][] original=null;
        Nav2PreviewPlanner.NoRoute noRoute=null;
        try {
            original=bridge.previewReturn(goal);
        } catch (Nav2PreviewPlanner.NoRoute e) {
            if (!useCornerPlanner() && (m==null || m.zones.isEmpty())) throw e;
            noRoute=e;
        }
        if (m!=null && isStale(m)) return original;
        if (m==null && (mapController==null || mapController.navigationMapName()==null)) return original;
        List<Zone> zones=m==null ? NarrowPassages.load(mapController.passageDirectory(),mapController.navigationMapName()) : m.zones;
        if (!zones.isEmpty()) {
            double[] current=bridge.getEstimatedMapPose();
            java.util.Set<String> passed=m==null ? java.util.Collections.emptySet() : m.passed;
            Zone z=original==null ? NarrowPassages.between(zones,current,goal,passed)
                    : NarrowPassages.match(zones,original,passed);
            if (z!=null) {
                return connectPassage(m,z,current,goal,details);
            }
        }
        if (!useCornerPlanner()) { if (noRoute!=null) throw noRoute; return original; }
        double[] start=bridge.getEstimatedMapPose();
        CornerPlanner planner=cornerPlanner();
        CornerPlanner.Plan plan=original==null ? planner.direct(start,goal) : planner.find(original);
        if (plan==null || !NavigationGeometry.finitePose(start)
                || (original!=null && centerDistance(start,original[0])>0.35) || centerDistance(plan.exit,goal)<0.5) {
            if (noRoute!=null) throw noRoute;
            return original;
        }
        try {
            double[][] before = atCorner(start,plan.entry) ? new double[][]{start}
                    : bridge.previewBetween(start,plan.entry,"弯前停车点");
            if (m!=null && isStale(m)) throw new Aborted("规划中止");
            if (!atCorner(before[before.length-1],plan.entry)) throw new java.io.IOException("弯前位置或航向无法衔接");
            double[][] after = bridge.previewBetween(plan.exit,goal,"出弯至目标");
            if (!atCorner(after[0],plan.exit)) throw new java.io.IOException("出弯位置或航向无法衔接");
            if (m!=null) {
                if (isStale(m) || !map.equals(mapController.navigationMapName())) throw new Aborted("地图或任务变化");
                m.cornerMap = map;
                m.plannedCorner = plan;
            }
            if (details!=null) {
                details.put("cornerAction",plan.description());
                details.put("cornerEntry",plan.entry);
                details.put("cornerExit",plan.exit);
            }
            return plan.join(before,after);
        } catch (java.io.IOException unavailable) {
            if (noRoute!=null) throw unavailable;
            log.info("窄弯分段试算无法衔接，保留原路线：{}",unavailable.getMessage());
            return original;
        }
    }

    private double[][] connectPassage(Mission m, Zone z, double[] current, double[] goal, Map<String,Object> details)
            throws java.io.IOException {
        validatePassage(z);
        double[][] before=atCorner(current,z.entry)?new double[][]{current}:bridge.previewBetween(current,z.entry,"通行区入口");
        for (double[] pose:NarrowPassages.densify(before)) {
            if (z.inside(pose)) throw new IllegalArgumentException("到达入口前会穿过通行区，请调整入口");
        }
        if (!atCorner(before[before.length-1],z.entry)) throw new IllegalArgumentException("通行区入口无法对准");
        if (m!=null && isStale(m)) throw new Aborted("任务取消");
        double[][] after=bridge.previewBetween(z.exit,goal,"通行区出口至目标");
        for (double[] pose:NarrowPassages.densify(after)) {
            if (z.inside(pose)) throw new IllegalArgumentException("出口路线会折返通行区，请调整出口");
        }
        if (!atCorner(after[0],z.exit)) throw new IllegalArgumentException("通行区出口无法衔接");
        if (m!=null) {m.passage=z; m.cornerTried=true;}
        if (details!=null) details.put("passageName",z.name);
        List<double[]> route=new java.util.ArrayList<>();
        java.util.Collections.addAll(route,before);
        for (Segment segment:z.segments) java.util.Collections.addAll(route,segment.points);
        java.util.Collections.addAll(route,after);
        return route.toArray(new double[0][]);
    }

    private void divertToPassage(Mission m, TrackingLeg leg) throws Exception {
        Zone z=leg.diversion;
        if (isStale(m) || m.tracking!=leg) return;
        double[] current=freshMapPose(m,true);
        double[] goal={m.gx+m.side*Math.sin(m.gth),m.gy-m.side*Math.cos(m.gth),m.gth};
        if (z.inside(current) || !z.mapName.equals(mapController.navigationMapName())
                || !z.revision.equals(NarrowPassages.revision(mapController.passageDirectory(),z.mapName)))
            throw new Refused("通行区入口已错过或地图变化");
        bridge.reservePreview();
        try { connectPassage(m,z,current,goal,null); }
        finally { bridge.releasePreview(); }
        synchronized (m) {
            if (isStale(m) || m.tracking!=leg) return;
            m.plannedCorner=null;
            m.waitingSinceNs=0;
        }
        checkCornerSafety(m);
        if (!z.mapName.equals(mapController.navigationMapName())) throw new Refused("地图变化");
        if (atCorner(bridge.getEstimatedMapPose(),z.entry)) executePassage(m);
        else sendGoal(m);
    }

    private boolean startWithCorner(Mission m) {
        if (m.forwardStart || m.demo!=null || m.parkingControl || isStale(m) || mapController==null) return false;
        String map = mapController.navigationMapName();
        if (map==null || map.isEmpty()) return false;
        try {
            m.zones=NarrowPassages.load(mapController.passageDirectory(),map);
        } catch (Exception e) {
            status(m,"failed","无法读取通行区："+e.getMessage(),false);
            return true;
        }
        m.zones.removeIf(z->!z.valid || m.passed.contains(z.id));
        if (!useCornerPlanner() && m.zones.isEmpty()) return false;
        double[] goal = {m.gx+m.side*Math.sin(m.gth),m.gy-m.side*Math.cos(m.gth),m.gth};
        status(m,"checking","正在试算行驶、横移和原地旋转路线",true);
        try {
            bridge.reservePreview();
            try { planApproach(m,goal,map,null); }
            finally { bridge.releasePreview(); }
        } catch (java.io.IOException e) {
            if (!m.zones.isEmpty()) {
                if (!isStale(m)) status(m,"failed","通行区域路线未确认："+e.getMessage(),false);
                return true;
            }
            log.info("窄弯预规划不可用：{}",e.getMessage());
        } catch (RuntimeException e) {
            if (!isStale(m)) status(m,"failed","窄弯试算中止："+e.getMessage(),false);
            return true;
        }
        if (isStale(m)) return true;
        if (!map.equals(mapController.navigationMapName()) || !bridge.isConnected() || !bridge.isNavMode()
                || hw.isEmergencyStopActive() || hw.isPlcFaultActive() || hw.isTestActive()) {
            status(m,"failed","试算后地图、连接或底盘状态已变化，请重新导航",false);
            return true;
        }
        if (m.passage!=null) {
            double[] current=bridge.getEstimatedMapPose();
            if (NavigationGeometry.finitePose(current) && atCorner(current,m.passage.entry)) executePassage(m);
            else try { sendGoal(m); }
            catch (RuntimeException e) { stopDriving(m,m.tracking,"发送通行区入口失败："+e.getMessage(),null); }
            return true;
        }
        CornerPlanner.Plan plan = m.plannedCorner;
        if (plan == null) return false;
        m.cornerTried = true;
        double[] current = bridge.getEstimatedMapPose();
        if (NavigationGeometry.finitePose(current) && atCorner(current,plan.entry)) executeCorner(m);
        else {
            try { sendGoal(m); }
            catch (RuntimeException e) { stopDriving(m,m.tracking,"发送弯前停车点失败："+e.getMessage(),null); }
        }
        return true;
    }

    private double[] cornerStandstill(Mission m) throws Exception {
        hw.sendVelocity(0,0,true);
        long requested = System.currentTimeMillis();
        long start = System.nanoTime(), stable = start;
        double[] reference = bridge.getOdomPose(500);
        while (System.nanoTime()-start < stopConfirmTimeoutS*1e9) {
            checkCornerSafety(m);
            double[] now = bridge.getOdomPose(500);
            if (!NavigationGeometry.finitePose(reference) || !NavigationGeometry.finitePose(now))
                throw new IllegalStateException("窄弯停车缺少里程计");
            if (hw.getCurrentMode()!=RobotHardwareService.DriveMode.STOP || hw.getLastRpm()!=0
                    || Math.hypot(now[0]-reference[0],now[1]-reference[1])>0.01
                    || Math.abs(wrap(now[2]-reference[2]))>Math.toRadians(0.5)) {
                reference=now;
                stable=System.nanoTime();
            }
            RobotHardwareService.PlcStatus fb = hw.readStatus();
            if (fb.getSampledAtMs()>requested && !fb.isWalking() && fb.getFeedbackSpeed()==0
                    && fb.getFeedbackMotorRpm()==0 && System.nanoTime()-stable>=750_000_000L) {
                double[] pose = freshMapPose(m,true);
                checkCornerSafety(m);
                fb=hw.readStatus();
                if (fb.isWalking() || fb.getFeedbackSpeed()!=0 || fb.getFeedbackMotorRpm()!=0)
                    throw new IllegalStateException("刷新定位期间底盘未保持停稳");
                return pose;
            }
            sleep(m,50);
        }
        throw new IllegalStateException("窄弯机动未确认停稳");
    }

    private void executePassage(Mission m) {
        if (isStale(m)) return;
        Zone z=m.passage;
        try {
            if (!z.revision.equals(NarrowPassages.revision(mapController.passageDirectory(),z.mapName)))
                throw new Refused("通行区地图已变化");
            validatePassage(z);
            checkParkingController();
            synchronized (missionLock) {
                if (isStale(m)) return;
                m.passageRunning=true;
                m.cornerActive=true;
                hw.limitPassageRpm(z.maxRpm);
            }
            double[] stopped=executeFixedLegs(m,z.segments,"窄弯 · "+z.name);
            requireParkingPose(stopped,z.exit,.32);
            synchronized (missionLock) {
                if (isStale(m)) return;
                hw.setParkingPathDirection(null);
                hw.limitPassageRpm(Integer.MAX_VALUE);
                m.passed.add(z.id);
                m.parkingControl=false;
                m.passageRunning=false;
                m.cornerActive=false;
                m.fixedLegStatus=null;
                m.passage=null;
            }
            status(m,"navigating","已通过 "+z.name+"，继续原目标",true);
            if (!startWithCorner(m)) sendGoal(m);
        } catch (Aborted ignored) {
            // Cancellation owns the stop.
        } catch (Exception e) {
            if (!isStale(m)) {
                if (m.passageRunning) failDemo(m,"窄弯通行中止："+e.getMessage());
                else finishStopped(m,m.tracking,"通行区未通过复核："+e.getMessage());
            }
        }
    }

    private void executeCorner(Mission m) {
        if (isStale(m)) return;
        CornerPlanner.Plan plan=m.plannedCorner;
        m.cornerActive=true;
        try {
            status(m,"align","弯前确认停稳，计划"+plan.description(),true);
            double[] pose=cornerStandstill(m), expected=plan.entry;
            for (ParkingBay.Step action : plan.actions) {
                // Nav2 may finish 30 cm early. Keep the lateral and yaw checks, then sweep
                // from the actual stopped pose rather than moving blindly to the ideal point.
                requireParkingPose(pose,expected,0.32);
                expected=action.at(expected,1);
                double value=action.rotation() ? wrap(expected[2]-pose[2]) : parkingOffset(pose,expected,true);
                if (Math.signum(value)!=Math.signum(action.signed()) ||
                        (!action.rotation() && Math.abs(value)>Math.min(lateralMaxM,corridorShiftMaxM)))
                    throw new Refused("实车位置与规划机动不一致");
                ParkingBay.Step actual=new ParkingBay.Step();
                actual.mode=action.mode;
                actual.value=Math.abs(action.rotation()?Math.toDegrees(value):value);
                if (!cornerPlanner().safe(pose,actual)) throw new Refused("实车扫掠区有障碍、未知区域或越界");
                checkCornerSafety(m);
                status(m,action.rotation()?"pre-rotate":"shift","执行预规划窄弯动作："+plan.description(),true);
                if (action.rotation()) rotate(m,pose,value,false);
                else lateralMove(m,value,pose);
                pose=cornerStandstill(m);
            }
            if (centerDistance(pose,plan.exit)>0.32 || Math.abs(wrap(pose[2]-plan.exit[2]))>Math.toRadians(yawTolDeg))
                throw new Refused("机动结束位置或朝向无法衔接出弯路线");
            m.plannedCorner=null;
            m.cornerActive=false;
            sendGoal(m);
        } catch (Aborted e) {
            // A cancelled mission must never send the second leg.
        } catch (Refused refused) {
            finishStopped(m,m.tracking,"窄弯衔接未通过："+refused.getMessage());
        } catch (Exception e) {
            if (!isStale(m)) stopDriving(m,m.tracking,"窄弯机动中止："+e.getMessage(),null);
        } finally {
            m.cornerActive=false;
        }
    }

    private void reserveParkingPreview() throws java.io.IOException {
        synchronized (missionLock) {
            if (passages.teaching() || isRunning() || hw.isManeuverActive() || hw.isTestActive()
                    || hw.getCurrentMode() != RobotHardwareService.DriveMode.STOP || hw.getLastRpm() != 0) {
                throw new IllegalStateException("请先结束导航或底盘测试并停车");
            }
            bridge.reservePreview();
        }
    }

    /** A valid inbound route can still be unsuitable for a reversed departure. */
    public String parkingExitWarning(ParkingRouteStore.Route route) {
        try {
            validateParkingExit(route.exitSegments());
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    public void validateParkingDemo(ParkingRouteStore.Route route, double[] destination) {
        DemoRoute.validatePose(destination);
        double[] parking = route.parked();
        if (centerDistance(destination, parking) < 0.5) {
            throw new IllegalArgumentException("演示终点须离车位至少 0.5 米");
        }
        validateParkingExit(route.exitSegments());
    }

    public long startParkingDemo(ParkingRouteStore.Route route, double[] destination) {
        return startParkingDemo(route, destination, null);
    }

    public long startParkingDemo(ParkingRouteStore.Route route, double[] destination, double[][][] paths) {
        validateParkingDemo(route, destination);
        return startParkingMission(route, true, destination.clone(), paths);
    }

    public double parkingRotationRadius(double pad) {
        return Math.max(rotationSafety.getRequiredRadiusM(), rotationSafety.getSweptRadiusM() + Math.sqrt(2) * pad);
    }

    private long startParkingMission(ParkingRouteStore.Route route, boolean returnOnly, double[] destination, double[][][] paths) {
        if (route.fixedEntry && !returnOnly) throw new IllegalArgumentException("多段路线请使用一键回库或完整演示");
        double[] staging = route.entry();
        synchronized (mapController) {
            synchronized (missionLock) {
                if (passages.teaching() || isRunning() || bridge.planningPreview() || bridge.hasOutstandingParkingPath()) {
                    throw new IllegalStateException("已有导航或固定轨迹任务，请先确认已停止");
                }
                if (!route.fixedEntry && !hw.allowsParkingReverse(route.segments[1].distanceM)) {
                    throw new IllegalStateException("现有连续倒车上限或倒车限速不允许执行本路线");
                }
                Mission m = new Mission(seq.incrementAndGet(), staging[0], staging[1], staging[2], 0, false);
                m.parkingRoute = route;
                m.returnOnly = returnOnly;
                m.destination = destination;
                m.outbound = destination != null;
                if (m.outbound) {
                    m.exitSegments = route.exitSegments();
                    if (paths != null) {
                        m.previewOut = confirmedSegments(paths[0], staging, destination);
                        m.previewBack = confirmedSegments(paths[1], destination, staging);
                        double reverse = checkContinuousReverse(0, m.exitSegments);
                        reverse = checkContinuousReverse(reverse, m.previewOut);
                        reverse = checkContinuousReverse(reverse, m.previewBack);
                        checkContinuousReverse(reverse, route.fixedEntry ? route.segments :
                                new ParkingRouteStore.Segment[]{route.segments[1]});
                    }
                }
                checkDemoInputs(m);
                preparationSequence.incrementAndGet();
                mission = m;
                status(m, "checking", (m.outbound ? "往返演示：检查起始车位" : returnOnly ? "一键回车位：检查当前位置" : "固定路线往返：检查起始车位") + "、路线和控制器", true);
                worker.submit(() -> runParkingRoute(m, false));
                return m.id;
            }
        }
    }

    // An inbound forward leg becomes a reverse leg. Check the entire exit before moving.
    private void validateParkingExit(ParkingRouteStore.Segment[] exit) {
        double reverse = 0;
        for (int i = 0; i < exit.length; i++) {
            ParkingRouteStore.Segment leg = exit[i];
            if ("forward".equals(leg.mode)) reverse = 0;
            if ("reverse".equals(leg.mode)) {
                reverse += leg.distanceM;
                if (!allowsParkingReverse(reverse)) {
                    throw new IllegalArgumentException("反向出库第 " + (i+1) + " 段累计倒车超过上限或倒车未启用");
                }
            }
            if ("shift".equals(leg.mode) && !allowsParkingShift(leg.distanceM)) {
                throw new IllegalArgumentException("反向出库第 " + (i+1) + " 段超过单次平移上限");
            }
        }
    }

    public boolean allowsParkingShift(double distance) {
        return Math.abs(distance) <= lateralMaxM;
    }

    public boolean allowsParkingReverse(double distance) {
        return hw.allowsParkingReverse(distance);
    }

    private void runParkingRoute(Mission m, boolean navArrived) {
        try {
            checkDemoSafety(m);
            ParkingRouteStore.Segment[] segments = m.parkingRoute.segments;
            double[] access = m.parkingRoute.entry();
            double[] parking = m.parkingRoute.parked();
            double[] current = freshMapPose(m, true);
            if (!m.parkingRoute.fixedEntry) checkParkingSweep(parking, segments[0].distanceM);
            if (m.outbound) {
                if (!navArrived) {
                    requireParkingPose(current, parking, 0.32);
                    checkDemoFootprint(current);
                    checkDemoFootprint(m.destination);
                    checkParkingController();
                    double[] stopped = executeFixedLegs(m, m.exitSegments, "固定出库");
                    requireParkingPose(stopped, access, 0.32);
                    checkDemoFootprint(stopped);
                    if (m.previewOut != null) {
                        executeFixedLegs(m, m.previewOut, "按预览前往终点");
                        current = executeFixedLegs(m, m.previewBack, "按预览返回接入点");
                        requireParkingPose(current, access, 0.32);
                        m.fixedLegStatus = null;
                        m.outbound = false;
                        navArrived = true;
                    } else {
                        synchronized (missionLock) {
                            checkDemoSafety(m);
                            hw.setParkingPathDirection(null);
                            m.parkingControl = false;
                            m.fixedLegStatus = null;
                            m.gx = m.destination[0]; m.gy = m.destination[1]; m.gth = m.destination[2];
                        }
                        if (!startWithCorner(m)) sendGoal(m);
                        return;
                    }
                } else {
                    status(m, "align", "演示终点已到达，停车确认后自动回库", true);
                    current = awaitParkingStandstill(m);
                    if (centerDistance(current, m.destination) > 0.35 ||
                            Math.hypot(current[0]-m.destination[0], current[1]-m.destination[1]) > 0.35) {
                        throw new Refused("实际停车位置偏离演示终点，已停止");
                    }
                    checkDemoFootprint(current);
                    synchronized (missionLock) {
                        checkDemoSafety(m);
                        hw.setParkingPathDirection(null);
                        m.parkingControl = false;
                        m.outbound = false;
                        m.gx = access[0]; m.gy = access[1]; m.gth = access[2];
                    }
                    navArrived = false;
                }
            }
            if (m.destination == null && m.returnOnly && !navArrived
                    && Math.abs(parkingOffset(parking, current, false)) <= 0.12
                    && Math.abs(parkingOffset(parking, current, true)) <= 0.12
                    && Math.abs(wrap(current[2] - parking[2])) <= Math.toRadians(2)) {
                requireParkingPose(current, parking, 0.12);
                status(m, "done", "车辆已在停车位", true);
                return;
            }
            checkParkingController();
            if (m.returnOnly && !navArrived && (centerDistance(current, access) > 0.12
                    || Math.abs(wrap(current[2] - access[2])) > Math.toRadians(2)
                    || Math.hypot(current[0]-access[0], current[1]-access[1]) > 0.12)) {
                if (!startWithCorner(m)) sendGoal(m);
                return;
            }
            if (m.parkingRoute.fixedEntry) {
                executeFixedLegs(m, segments, "固定入库");
            } else {
                executeLegacyParking(m, current);
            }
            synchronized (missionLock) {
                if (isStale(m)) return;
                hw.setParkingPathDirection(null);
                m.parkingControl = false;
                status(m, "done", m.destination == null ? "已停回停车位" : "完整演示结束，已返回停车位", true);
            }
        } catch (Aborted e) {
            // Cancellation already owns the stop.
        } catch (Exception e) {
            if (m.parkingControl || m.waitingSinceNs != 0 || navArrived) failDemo(m, "回库已停止：" + e.getMessage());
            else status(m, "failed", "回库未继续：" + e.getMessage(), false);
        }
    }

    private double[] executeFixedLegs(Mission m, ParkingRouteStore.Segment[] segments, String phase) throws Exception {
        double[] stopped = awaitParkingStandstill(m);
        for (int i = 0; i < segments.length; i++) {
            checkDemoSafety(m);
            ParkingRouteStore.Segment leg = segments[i];
            double[] start = leg.points[0], end = leg.points[leg.points.length - 1];
            requireParkingPose(stopped, start, 0.32);
            checkDemoFootprint(stopped);
            checkDemoFootprint(end);
            if (!m.passageRunning) { m.gx = end[0]; m.gy = end[1]; m.gth = end[2]; }
            m.fixedLegStatus = phase + " " + (i+1) + "/" + segments.length + "：" + leg.action;
            status(m, "align", m.fixedLegStatus, true);
            switch (leg.mode) {
                case "previewForward":
                case "previewReverse":
                    if (m.passageRunning) checkCurve(leg.points, stopped, 0);
                    followParkingSegment(m, leg, null, "previewForward".equals(leg.mode) ? 1 : -1);
                    break;
                case "forward":
                case "reverse":
                    boolean forward = "forward".equals(leg.mode);
                    double[] rear = forward ? start : end;
                    checkParkingSweep(rear, leg.distanceM);
                    followParkingSegment(m, leg, rear, forward ? 1 : -1);
                    break;
                case "shift":
                    fixedManeuver(m,stopped,end,false,0);
                    break;
                case "rotate":
                    fixedManeuver(m,stopped,end,true,Math.toRadians(leg.turnDeg));
                    break;
                default: throw new Refused("未知入库动作");
            }
            stopped = awaitParkingStandstill(m);
            requireParkingPose(stopped, end, 0.32);
        }
        return stopped;
    }

    private void executeLegacyParking(Mission m, double[] current) throws Exception {
        ParkingRouteStore.Segment[] segments = m.parkingRoute.segments;
        double[] staging = segments[1].points[0], parking = m.parkingRoute.parked();
        boolean shift = m.returnOnly && m.parkingRoute.accessSegment != null;
        if (m.returnOnly) {
            requireParkingPose(current, m.parkingRoute.entry(), 0.32);
            if (shift) {
                double[] stopped = awaitParkingStandstill(m);
                requireParkingPose(stopped, m.parkingRoute.entry(), 0.32);
                checkDemoFootprint(stopped);
                checkDemoFootprint(staging);
                status(m, "align", "固定入库 1/2：从接入点横移到库外对准点", true);
                fixedManeuver(m,stopped,staging,false,0);
                sleep(m, settleMs);
            }
        } else {
            requireParkingPose(current, parking, 0.12);
            followParkingSegment(m, segments[0], parking, 1);
            requireParkingPose(freshMapPose(m, true), staging, 0.32);
        }
        status(m, "align", shift ? "固定入库 2/2：停车确认后直线倒回" : "已到库外，停车确认后直线倒回", true);
        requireParkingPose(awaitParkingStandstill(m), staging, 0.32);
        followParkingSegment(m, segments[1], parking, -1);
        requireParkingPose(awaitParkingStandstill(m), parking, 0.32);
    }

    private void checkParkingController() throws Refused {
        JsonObject args = new JsonObject();
        com.google.gson.JsonArray names = new com.google.gson.JsonArray();
        names.add("FollowPath.allow_reversing");
        names.add("FollowPath.use_collision_detection");
        names.add("general_goal_checker.xy_goal_tolerance");
        args.add("names", names);
        JsonObject response = bridge.callService("/controller_server/get_parameters",
                "rcl_interfaces/srv/GetParameters", args, 2000);
        com.google.gson.JsonArray values = response == null ? null : response.getAsJsonArray("values");
        if (values == null || values.size() != 3
                || !values.get(0).getAsJsonObject().get("bool_value").getAsBoolean()
                || !values.get(1).getAsJsonObject().get("bool_value").getAsBoolean()
                || !(values.get(2).getAsJsonObject().get("double_value").getAsDouble() > 0)
                || values.get(2).getAsJsonObject().get("double_value").getAsDouble() > 0.32) {
            throw new Refused("当前轨迹控制器的倒车、碰撞检查或停车容差不适用于本路线");
        }
    }

    private void checkParkingSweep(double[] start, double distance) throws Refused {
        double pad = mapController.getGlobalFootprintPadding();
        if (mapController.staticMapPolygonHasOccupied(ParkingBay.sweptFootprint(start, distance, pad))) {
            throw new Refused("直行往返的车身扫掠区域有障碍物");
        }
    }

    private static void requireParkingPose(double[] pose, double[] target, double longitudinalTolerance) throws Refused {
        if (pose == null
                || Math.abs(projectedOffset(target[2], pose[0]-target[0], pose[1]-target[1], false)) > longitudinalTolerance
                || Math.abs(projectedOffset(target[2], pose[0]-target[0], pose[1]-target[1], true)) > 0.12
                || Math.abs(parkingOffset(target, pose, false)) > longitudinalTolerance
                || Math.abs(parkingOffset(target, pose, true)) > 0.12
                || Math.abs(wrap(pose[2] - target[2])) > Math.toRadians(2)) {
            throw new Refused("车未停到路线点位或车头未对正");
        }
    }

    private double[] awaitParkingStandstill(Mission m) throws Exception {
        synchronized (missionLock) {
            checkDemoSafety(m);
            m.parkingControl = true;
            hw.setParkingPathDirection(0);
        }
        if (fixedBlocked()) return waitFixedClear(m,null,()->true);
        if (m.passageRunning) return cornerStandstill(m);
        double[] start = bridge.getOdomPose(500);
        long t0 = System.currentTimeMillis();
        int stable = 0;
        while (stable < 10) {
            checkAlive(m, t0, 3000);
            checkDemoSafety(m);
            double[] odom = bridge.getOdomPose(500);
            if (start == null || odom == null) throw new Refused("停车确认缺少新鲜里程计");
            if (Math.hypot(odom[0] - start[0], odom[1] - start[1]) > 0.01
                    || Math.abs(wrap(odom[2] - start[2])) > Math.toRadians(0.5)) {
                stable = 0;
                start = odom;
            } else {
                stable++;
            }
            sleep(m, 75);
        }
        return freshMapPose(m, true);
    }

    private double checkContinuousReverse(double reverse, ParkingRouteStore.Segment[] segments) {
        for (ParkingRouteStore.Segment leg : segments) {
            if ("forward".equals(leg.mode) || "previewForward".equals(leg.mode)) reverse = 0;
            if ("reverse".equals(leg.mode) || "previewReverse".equals(leg.mode)) {
                reverse += leg.distanceM;
                if (!hw.allowsParkingReverse(reverse))
                    throw new IllegalArgumentException("预览路线累计倒车超过上限或未允许倒车，请调整终点或接入点");
            }
        }
        return reverse;
    }

    // Nav2 samples use the radar frame on the page. Determine motion at base_link, including on bends.
    static ParkingRouteStore.Segment[] confirmedSegments(double[][] path, double[] start, double[] end) {
        if (path == null || path.length < 2) throw new IllegalArgumentException("预览路径缺少轨迹点");
        for (double[] point : path) DemoRoute.validatePose(point);
        try {
            requireParkingPose(start, path[0], 0.32);
            requireParkingPose(path[path.length-1], end, 0.32);
        } catch (Refused e) {
            throw new IllegalArgumentException("预览路径端点或朝向无法衔接，请调整终点后重新规划");
        }
        java.util.List<ParkingRouteStore.Segment> runs = new java.util.ArrayList<>();
        int first = 0, direction = 0;
        double length = 0;
        for (int i = 1; i <= path.length; i++) {
            int sign = 0;
            double step = 0;
            if (i < path.length) {
                double along = parkingOffset(path[i-1], path[i], false);
                step = Math.hypot(along, parkingOffset(path[i-1], path[i], true));
                double yaw = Math.abs(wrap(path[i][2]-path[i-1][2]));
                if (step < 1e-5 && yaw < 1e-5) continue;
                if (step > 1.5 || step < 1e-5 || Math.abs(along) < step * 0.5 || yaw > Math.PI/4)
                    throw new IllegalArgumentException("预览路径存在跳点或不可跟踪的方向变化");
                sign = along > 0 ? 1 : -1;
            }
            if (direction != 0 && direction != sign) {
                if (length <= 0.32 || Math.hypot(parkingOffset(path[first],path[i-1],false),
                        parkingOffset(path[first],path[i-1],true)) <= 0.32)
                    throw new IllegalArgumentException("预览路径换向段过短，请调整终点或朝向");
                ParkingRouteStore.Segment run = new ParkingRouteStore.Segment();
                run.points = java.util.Arrays.copyOfRange(path, first, i);
                run.distanceM = length;
                run.mode = direction > 0 ? "previewForward" : "previewReverse";
                run.action = direction > 0 ? "前进" : "倒车";
                runs.add(run);
                first = i-1;
                length = 0;
            }
            direction = sign;
            length += step;
        }
        if (runs.isEmpty()) throw new IllegalArgumentException("预览路径没有有效位移");
        return runs.toArray(new ParkingRouteStore.Segment[0]);
    }

    // Search locally so crossing branches cannot silently advance the route.
    static int checkCurve(double[][] points, double[] pose, int cursor) throws Refused {
        double best = Double.POSITIVE_INFINITY, walked = 0;
        int nearest = cursor;
        for (int i = cursor; i+1 < points.length && walked < 1.6; i++) {
            double[] a = points[i], b = points[i+1];
            double x = parkingOffset(a,b,false), y = parkingOffset(a,b,true);
            double length = Math.hypot(x,y);
            if (length < 1e-5) continue;
            walked += length;
            double u = parkingOffset(a,pose,false), v = parkingOffset(a,pose,true);
            double t = Math.max(0, Math.min(1, (u*x+v*y)/(length*length)));
            double error = Math.hypot(u-t*x,v-t*y);
            if (error < best && Math.abs(wrap(pose[2]-a[2]-t*wrap(b[2]-a[2]))) <= Math.toRadians(10)) {
                nearest = i;
                best = error;
            }
        }
        if (best > 0.25) throw new Refused("车辆偏离预览路径或航向，已停止");
        return nearest;
    }

    private static final class FixedObstacle extends RuntimeException {}
    private void fixedManeuver(Mission m,double[] pose,double[] end,boolean turn,double radians) throws Exception {
        double original=turn?radians:parkingOffset(pose,end,true);
        while (true) {
            checkDemoSafety(m);
            double left=turn?wrap(end[2]-pose[2]):parkingOffset(pose,end,true);
            if (Math.abs(left)<=(turn?Math.toRadians(yawTolDeg):lateralTolM)) return;
            if (left*original<=0 || Math.abs(left)>Math.abs(original)+(turn?Math.toRadians(2):.12))
                throw new Refused("固定机动偏离原方向");
            try {
                if (fixedBlocked()) throw new FixedObstacle();
                if (turn) rotate(m,pose,left,false);
                else lateralMove(m,left,pose);
                return;
            } catch (FixedObstacle blocked) {
                pose=waitFixedClear(m,null,()->{
                    if (turn) return Boolean.TRUE.equals(rotationSafety.check().get("canRotate"));
                    double[] current=bridge.getEstimatedMapPose();
                    return NavigationGeometry.finitePose(current) && (left>0?guard.getLeftClearanceM():guard.getRightClearanceM())
                            >= Math.abs(parkingOffset(current,end,true))+lateralMarginM;
                });
                if (turn ? centerDistance(pose,end)>.12 : Math.abs(parkingOffset(end,pose,false))>.12
                        || Math.abs(wrap(pose[2]-end[2]))>Math.toRadians(2)) throw new Refused("等待后偏离固定机动位置");
            }
        }
    }

    private boolean fixedBlocked() {
        return hw.isObstacleOverride() || !(guard.getClearanceM()>=hw.getObstacleStopDistance());
    }

    // Only the mission worker waits. The independent safety monitor continues to enforce hard faults.
    private double[] waitFixedClear(Mission m, java.util.concurrent.CompletableFuture<Integer> old,
                                    java.util.function.BooleanSupplier extraClear) throws Exception {
        synchronized (missionLock) {
            checkDemoSafety(m);
            m.parkingControl=true;
            hw.setParkingPathDirection(0);
            if (old!=null && !old.isDone()) bridge.cancelParkingPath();
        }
        status(m,"navigating","固定轨迹遇障，停车等待连续净空 "+obstacleWaitS+" 秒",true);
        long requested=System.currentTimeMillis(), start=System.nanoTime(), stable=start, first=-1;
        double[] ref=bridge.getOdomPose(500);
        long observedBlock=hw.lastBlockedNs();
        while (true) {
            checkDemoSafety(m);
            long now=System.nanoTime();
            RobotHardwareService.PlcStatus fb=hw.readStatus();
            double[] od=bridge.getOdomPose(500);
            if (!hw.hasFreshFeedback() || fb.isFault() || fb.isExternalStop() || fb.isFaultEmergencyStop()
                    || fb.isFaultBumper() || !NavigationGeometry.finitePose(ref) || !NavigationGeometry.finitePose(od))
                throw new Refused("等待期间底盘或里程计异常");
            if (hw.getCurrentMode()!=RobotHardwareService.DriveMode.STOP || hw.getLastRpm()!=0
                    || fb.getSampledAtMs()<=requested || fb.isWalking() || fb.getFeedbackSpeed()!=0
                    || fb.getFeedbackMotorRpm()!=0 || Math.hypot(od[0]-ref[0],od[1]-ref[1])>.01
                    || Math.abs(wrap(od[2]-ref[2]))>Math.toRadians(.5)) {
                stable=now; ref=od; first=-1;
            }
            if (old!=null && old.isDone() && old.get()!=5 && old.get()!=4)
                throw new Refused("原固定轨迹异常结束");
            if ((old!=null && !old.isDone()) || bridge.hasOutstandingParkingPath() || now-stable<750000000L) {
                if (now-start>stopConfirmTimeoutS*1e9) throw new Refused("未确认固定轨迹取消或底盘停稳");
            } else {
                long latestBlock=hw.lastBlockedNs();
                if (observedBlock!=latestBlock) { first=-1; observedBlock=latestBlock; }
                long frame=guard.getLastUpdateMs();
                if (fixedBlocked() || !extraClear.getAsBoolean() || frame<=requested) first=-1;
                else if (first<0 || frame<first) first=frame;
                else if (frame-first>=obstacleWaitS*1000) {
                    double[] pose=freshMapPose(m,true);
                    checkDemoSafety(m);
                    checkDemoFootprint(pose);
                    fb=hw.readStatus();
                    if (!hw.hasFreshFeedback() || fb.isWalking() || fb.getFeedbackSpeed()!=0 || fb.getFeedbackMotorRpm()!=0
                            || fb.isFault() || fb.isExternalStop() || fb.isFaultEmergencyStop() || fb.isFaultBumper()
                            || hw.getCurrentMode()!=RobotHardwareService.DriveMode.STOP || hw.getLastRpm()!=0)
                        throw new Refused("刷新定位期间底盘未保持停稳");
                    if (!fixedBlocked() && extraClear.getAsBoolean() && observedBlock==hw.lastBlockedNs()) {
                        status(m,"navigating","障碍已消失，继续原固定轨迹",true);
                        return pose;
                    }
                    first=-1;
                }
            }
            if (now-start>(stopConfirmTimeoutS+obstacleTimeoutS+obstacleWaitS)*1e9)
                throw new Refused("固定轨迹等待净空超时");
            sleep(m,50);
        }
    }

    // Project onto the current edge, never restart from the entry or skip a crossing branch.
    static double[][] remainingFixed(double[][] points,int cursor,double[] pose) throws Refused {
        double[] a=points[cursor], b=points[cursor+1];
        double x=parkingOffset(a,b,false), y=parkingOffset(a,b,true);
        double len=x*x+y*y;
        if (len<1e-10) throw new Refused("固定轨迹恢复段无效");
        double u=Math.max(0,Math.min(1,(x*parkingOffset(a,pose,false)+y*parkingOffset(a,pose,true))/len));
        if (u>=.999 && cursor+2<points.length) return java.util.Arrays.copyOfRange(points,cursor+1,points.length);
        double[][] rest=java.util.Arrays.copyOfRange(points,cursor,points.length);
        rest[0]=new double[]{a[0]+u*(b[0]-a[0]),a[1]+u*(b[1]-a[1]),wrap(a[2]+u*wrap(b[2]-a[2]))};
        return rest;
    }

    private void followParkingSegment(Mission m, ParkingRouteStore.Segment segment, double[] parking, int direction) throws Exception {
        java.util.concurrent.CompletableFuture<Integer> result=null;
        int cursor=0;
        long t0=System.currentTimeMillis();
        double[][] remaining=segment.points;
        long lastBlock=hw.lastBlockedNs();
        while (true) {
            checkAlive(m,t0,Math.min(timeoutMs,demoLegTimeoutMs));
            checkDemoSafety(m);
            boolean resume=fixedBlocked() || lastBlock!=hw.lastBlockedNs();
            long paused=System.currentTimeMillis();
            double[] pose=resume ? waitFixedClear(m,result,()->true) : bridge.getEstimatedMapPose();
            if (!NavigationGeometry.finitePose(pose)) throw new Refused("固定轨迹缺少实时定位");
            if (parking==null) cursor=checkCurve(segment.points,pose,cursor);
            else {
                double longitudinal=parkingOffset(parking,pose,false);
                if (longitudinal<-.12 || longitudinal>segment.distanceM+.12) throw new Refused("车辆超出已验算的直行区间");
                double[] along=bodyToMap(parking,longitudinal,0);
                requireParkingPose(pose,new double[]{along[0],along[1],parking[2]},.12);
                if (resume) cursor=checkCurve(segment.points,pose,cursor);
            }
            checkDemoFootprint(pose);
            if (resume) {
                lastBlock=hw.lastBlockedNs();
                t0+=System.currentTimeMillis()-paused;
                if (cursor==segment.points.length-2 && centerDistance(pose,segment.points[cursor+1])<.03) break;
                remaining=remainingFixed(segment.points,cursor,pose);
                result=null;
            }
            if (result==null) {
                synchronized (missionLock) {
                    checkDemoSafety(m);
                    if (fixedBlocked()) continue;
                    if (direction<0 && !hw.allowsParkingReverse(segment.distanceM)) throw new Refused("连续倒车上限或倒车限速不允许执行本路线");
                    m.parkingControl=true;
                    hw.setParkingPathDirection(direction);
                    result=bridge.followParkingPath(parkingPathGoal(remaining));
                    status(m,"navigating",m.fixedLegStatus!=null?m.fixedLegStatus:direction>0?"沿固定直线出库":"沿固定直线倒回车位",true);
                }
            }
            try {
                int code=result.get(75,java.util.concurrent.TimeUnit.MILLISECONDS);
                if (code!=4) throw new Refused("Nav2 未完成固定路径");
                break;
            } catch (java.util.concurrent.TimeoutException waiting) {
                // Continue checking the original corridor.
            }
        }
        synchronized (missionLock) {
            checkDemoSafety(m);
            hw.setParkingPathDirection(0);
        }
    }

    JsonObject parkingPathGoal(double[][] points) {
        return buildParkingPathGoal(points, guard.getSteerCenterX(), guard.getSteerCenterY());
    }

    static JsonObject buildParkingPathGoal(double[][] points, double offsetX, double offsetY) {
        JsonObject header = new JsonObject();
        header.addProperty("frame_id", "map");
        com.google.gson.JsonArray poses = new com.google.gson.JsonArray();
        for (double[] point : points) {
            double[] base = bodyToMap(point, offsetX, offsetY);
            JsonObject position = new JsonObject();
            position.addProperty("x", base[0]);
            position.addProperty("y", base[1]);
            JsonObject orientation = new JsonObject();
            orientation.addProperty("z", Math.sin(point[2] / 2));
            orientation.addProperty("w", Math.cos(point[2] / 2));
            JsonObject pose = new JsonObject();
            pose.add("position", position);
            pose.add("orientation", orientation);
            JsonObject stamped = new JsonObject();
            stamped.add("header", header);
            stamped.add("pose", pose);
            poses.add(stamped);
        }
        JsonObject path = new JsonObject();
        path.add("header", header);
        path.add("poses", poses);
        JsonObject args = new JsonObject();
        args.add("path", path);
        args.addProperty("controller_id", "FollowPath");
        args.addProperty("goal_checker_id", "general_goal_checker");
        return args;
    }

    public double[] captureDemoParking(String mapName) throws Exception {
        DemoRoute.validateMapName(mapName);
        requireParkingCaptureReady(mapName);
        long request = preparationSequence.get();
        double[] before = bridge.getOdomPose(1000);
        StablePose stable = awaitStablePose(null, request);
        double[] after = bridge.getOdomPose(1000);
        requireParkingCaptureReady(mapName);
        if (request != preparationSequence.get() || before == null || after == null
                || Math.hypot(after[0] - before[0], after[1] - before[1]) > 0.02
                || Math.abs(wrap(after[2] - before[2])) > Math.toRadians(0.5)) {
            throw new Refused("记录期间车辆位置发生变化或里程计不可用，请停车后重试");
        }
        return stable.pose;
    }

    public Map<String, Object> checkDemoParking(String mapName, double[] parking) {
        DemoRoute.validateMapName(mapName);
        DemoRoute.validatePose(parking);
        synchronized (mapController) {
            if (!mapName.equals(mapController.navigationMapName())) {
                throw new IllegalArgumentException("请先加载车位所属地图");
            }
            return collisionData(parking, mapController.getGlobalFootprintPadding(), "demo-parking");
        }
    }

    private void requireParkingCaptureReady(String mapName) throws Refused {
        if (isRunning() || !bridge.isConnected() || !bridge.isNavMode()
                || !mapName.equals(mapController.navigationMapName())) {
            throw new Refused("请停车、加载对应地图并确认导航定位已连接");
        }
    }

    private void runDemoLeg(Mission m, boolean arrived) {
        try {
            if (arrived) sleep(m, settleMs);
            StablePose checked = awaitStablePose(m, 0);
            if (isStale(m)) return;
            m.poseSample = checked.sample;
            checkDemoSafety(m);
            DemoRoute route = m.demo;
            double[][] targets = {route.exit, route.rotation, route.returnApproach, route.parking};
            boolean sideParking = isSideParking(route.returnApproach, route.parking);
            if (arrived) {
                if (m.demoLeg == 2 && Math.hypot(checked.pose[0] - route.returnApproach[0],
                        checked.pose[1] - route.returnApproach[1]) <= 0.35
                        && Math.abs(wrap(route.returnApproach[2] - checked.pose[2])) > Math.toRadians(3)) {
                    status(m, "align", "演示路线：在回库对准点原地对正", true);
                    rotate(m, checked.pose, wrap(route.returnApproach[2] - checked.pose[2]), false);
                    sleep(m, settleMs);
                    checked = awaitStablePose(m, 0);
                    m.poseSample = checked.sample;
                }
                requireDemoPose(checked.pose, targets[m.demoLeg], "当前阶段未到达指定位置或朝向");
                if (m.demoLeg == 1) {
                    status(m, "align", "演示路线：原地旋转 360°", true);
                    rotate(m, checked.pose, 2 * Math.PI, true);
                    sleep(m, settleMs);
                    checked = awaitStablePose(m, 0);
                    requireDemoPose(checked.pose, route.rotation, "旋转后位置或朝向超出允许范围");
                    m.poseSample = checked.sample;
                }
                if (m.demoLeg == targets.length - 1) {
                    status(m, "done", "演示完成，车辆已回到车位", true);
                    return;
                }
                if (m.demoLeg == 2 && sideParking) {
                    parkSideways(m, checked.pose, route.parking);
                    return;
                }
                if (m.demoLeg == 2 && isStraightParking(route.returnApproach, route.parking)) {
                    checked = alignParkingCenterline(m, checked, route.parking);
                    m.poseSample = checked.sample;
                }
                m.demoLeg++;
            } else {
                requireDemoPose(checked.pose, route.parking, "车辆未停在演示车位或朝向不符");
                if (sideParking && Math.abs(parkingOffset(route.returnApproach, route.parking, true)) > lateralMaxM) {
                    throw new Refused("回库对准点的横向距离超过单次平移上限，请重新设置");
                }
                for (double[] target : targets) checkDemoFootprint(target);
                double[] center = bodyToMap(route.rotation, -rotationSafety.getCenterOffsetM(), rotationSafety.getCenterLeftM());
                String blocked = mapController.staticMapBlockedCircle(center[0], center[1], rotationSafety.getRequiredRadiusM());
                if (blocked != null) throw new Refused("旋转点静态净空不足：" + blocked);
            }
            checkDemoFootprint(checked.pose);
            double[] target = targets[m.demoLeg];
            m.gx = target[0];
            m.gy = target[1];
            m.gth = target[2];
            hw.resetReverseTracker();
            sendGoal(m);
        } catch (Aborted e) {
            // 取消或急停由原任务终态负责。
        } catch (Exception e) {
            failDemo(m, "演示已停止：" + e.getMessage());
        }
    }

    private static boolean isSideParking(double[] approach, double[] parking) {
        return Math.abs(wrap(approach[2] - parking[2])) <= Math.toRadians(3)
                && Math.abs(parkingOffset(approach, parking, false)) <= 0.15
                && Math.abs(parkingOffset(approach, parking, true)) >= 0.25;
    }

    private static boolean isStraightParking(double[] approach, double[] parking) {
        return Math.abs(wrap(approach[2] - parking[2])) <= Math.toRadians(3)
                && Math.abs(parkingOffset(approach, parking, true)) <= 0.15
                && Math.abs(parkingOffset(approach, parking, false)) > 0.35;
    }

    private StablePose alignParkingCenterline(Mission m, StablePose checked, double[] parking) throws Exception {
        if (Math.abs(wrap(checked.pose[2] - parking[2])) > Math.toRadians(3)) {
            throw new Refused("车头尚未对准车位轴线，未继续入库");
        }
        double lateral = -parkingOffset(parking, checked.pose, true);
        if (Math.abs(lateral) <= 0.10) return checked;
        status(m, "align", "演示路线：在车位外横移对准中线", true);
        lateralMove(m, lateral, checked.pose);
        sleep(m, settleMs);
        StablePose aligned = awaitStablePose(m, 0);
        if (Math.abs(parkingOffset(parking, aligned.pose, true)) > 0.10
                || Math.abs(wrap(aligned.pose[2] - parking[2])) > Math.toRadians(3)) {
            throw new Refused("横移后仍未对准车位中线，未继续入库");
        }
        return aligned;
    }

    // 保存的点仍是雷达位姿。转到同一底盘参考点再投影，避免航向误差产生虚假横移。
    static double parkingOffset(double[] from, double[] to, boolean lateral) {
        double[] a = bodyToMap(from, ObstacleGuardService.CHASSIS_X, ObstacleGuardService.CHASSIS_Y);
        double[] b = bodyToMap(to, ObstacleGuardService.CHASSIS_X, ObstacleGuardService.CHASSIS_Y);
        return projectedOffset(from[2], b[0] - a[0], b[1] - a[1], lateral);
    }

    private static double projectedOffset(double yaw, double dx, double dy, boolean lateral) {
        double cos = Math.cos(yaw), sin = Math.sin(yaw);
        return lateral ? -sin * dx + cos * dy : cos * dx + sin * dy;
    }

    private void parkSideways(Mission m, double[] actual, double[] parking) throws Exception {
        if (Math.abs(parkingOffset(actual, parking, false)) > 0.20
                || Math.abs(wrap(actual[2] - parking[2])) > Math.toRadians(3)) {
            throw new Refused("车身与车位尚未平行或前后没有对齐，未执行平移入库");
        }
        checkDemoFootprint(actual);
        checkDemoFootprint(parking);
        m.demoLeg = 3;
        m.gx = parking[0];
        m.gy = parking[1];
        m.gth = parking[2];
        status(m, "align", "演示路线：横向平移入库", true);
        lateralMove(m, parkingOffset(actual, parking, true), actual);
        sleep(m, settleMs);
        StablePose checked = awaitStablePose(m, 0);
        requireDemoPose(checked.pose, parking, "平移结束后车位位置或朝向超出允许范围");
        checkDemoFootprint(checked.pose);
        status(m, "done", "演示完成，车辆已平移入库", true);
    }

    private void checkDemoFootprint(double[] pose) throws Refused {
        if (mapController.staticMapPolygonHasOccupied(
                footprintPoly(pose[0], pose[1], pose[2], mapController.getGlobalFootprintPadding()))) {
            throw new Refused("演示点或当前车身的安全余量压到障碍或地图外");
        }
    }

    private static void requireDemoPose(double[] actual, double[] target, String message) throws Refused {
        if (Math.hypot(actual[0] - target[0], actual[1] - target[1]) > 0.35
                || Math.abs(wrap(actual[2] - target[2])) > Math.toRadians(5)) throw new Refused(message);
    }

    private void checkDemoSafety(Mission m) {
        if (isStale(m)) throw new Aborted("任务已中止");
        checkDemoInputs(m);
    }

    private void checkDemoInputs(Mission m) {
        if (!enabled) throw new IllegalStateException("底盘机动未启用");
        Zone active = m.passage;
        if (active == null && m.parkingRoute == null && m.demo == null) return; // monitor raced passage completion
        String mapName = active != null ? active.mapName : m.parkingRoute == null ? m.demo.mapName : m.parkingRoute.mapName;
        if (m.passageRunning && (!hw.hasFreshFeedback() || hw.readStatus().isExternalStop()
                || hw.readStatus().isFaultBumper() || hw.readStatus().isFaultEmergencyStop()))
            throw new IllegalStateException("底盘反馈或通行净空异常");
        if (!bridge.isConnected() || !bridge.isNavMode() || bridge.getOdomPose(1500) == null
                || !hw.isPlcWritable() || hw.isEmergencyStopActive() || hw.isPlcFaultActive() || hw.isTestActive()
                || !mapName.equals(mapController.navigationMapName())) {
            throw new IllegalStateException("地图、里程计、导航模式或 PLC 状态异常");
        }
        if (hw.getObstacleStopDistance() <= 0 || guard.getAgeMs() < 0 || guard.getAgeMs() > 1000
                || !Double.isFinite(hw.getObstacleStopDistance()) || Double.isNaN(guard.getClearanceM())
                || (hw.isObstacleOverride() && m.waitingSinceNs == 0 && !m.parkingControl && !m.passageRunning && m.parkingRoute==null)) {
            throw new IllegalStateException("前方障碍拦停、避障数据过期或避障未启用");
        }
    }

    private void failDemo(Mission m, String reason) {
        synchronized (missionLock) {
            if (isStale(m)) return;
            m.aborted = true;
            m.waitingSinceNs = 0;
            try { hw.emergencyStop(); }
            finally {
                haltParkingPath(m);
                status(m, "failed", reason, false);
                bridge.cancelAllNavGoals();
            }
        }
    }

    private void haltParkingPath(Mission m) {
        if (m.passageRunning) hw.limitPassageRpm(Integer.MAX_VALUE);
        if (!m.parkingControl) return;
        bridge.cancelParkingPath();
        try {
            hw.setParkingPathDirection(null);
            m.parkingControl = false;
        } catch (Exception e) {
            log.warn("固定轨迹停车时清空命令失败，保持急停锁", e);
        }
    }


    private static double[][] footprintPoly(double x, double y, double th, double pad) {
        return ParkingBay.sweptFootprint(new double[]{x, y, th}, 0, pad);
    }

    /** 车身在此位姿(含侧向对位预备位)是否放得下 */
    private boolean goalFits(double x, double y, double th, double side, double pad) {
        if (mapController.staticMapPolygonHasOccupied(footprintPoly(x, y, th, pad))) return false;
        return side == 0 || !mapController.staticMapPolygonHasOccupied(
                footprintPoly(x + side * Math.sin(th), y - side * Math.cos(th), th, pad));
    }

    /**
     * 在 (x,y,base) 附近找放得下车身的位姿，调整量越小越优先；先要求带外扩放得下，找不到再只要求实车放得下。
     * 指定朝向：朝向 ±6°(1°步) × 横向 ±0.2m(0.05 步)；自动朝向：全圆每 3° × 横向 0/±0.1/±0.2。
     * @return {x, y, theta, 横向调整m, 1=带外扩放得下/0=仅实车放得下}，都放不下返回 null
     */
    // Mission, collision diagnostics and persisted routes all retain the original LiDAR frame.
    private static double[] goalRadar(double x, double y, double yaw, boolean center) {
        double[] p = {x, y, yaw};
        return center ? bodyToMap(p, -ObstacleGuardService.CHASSIS_X, -ObstacleGuardService.CHASSIS_Y) : p;
    }

    private double[] findGoalFit(double x, double y, double base, double side, boolean fixedHeading, boolean center) {
        List<double[]> cands = new java.util.ArrayList<>();   // {dThetaDeg, dLat, score}
        double[] lats = fixedHeading ? new double[]{0, -0.05, 0.05, -0.1, 0.1, -0.15, 0.15, -0.2, 0.2}
                                     : new double[]{0, -0.1, 0.1, -0.2, 0.2};
        int maxDeg = fixedHeading ? 6 : 180, stepDeg = fixedHeading ? 1 : 3;
        for (int d = -maxDeg; d <= maxDeg; d += stepDeg) {
            for (double lat : lats) {
                // 1° 朝向 ≈ 0.05m 横向的代价，都往"改得最少"排
                cands.add(new double[]{d, lat, Math.abs(d) / (double) stepDeg + Math.abs(lat) / 0.05});
            }
        }
        cands.sort((a, b) -> Double.compare(a[2], b[2]));
        // 外扩和 Smac 用同一个值(MapController 写进 global_costmap 的 footprint_padding)
        for (double pad : new double[]{mapController.getGlobalFootprintPadding(), 0}) {
            for (double[] c : cands) {
                double th = wrap(base + Math.toRadians(c[0]));
                double[] radar = goalRadar(x, y, th, center);
                double gx = radar[0] - c[1] * Math.sin(th), gy = radar[1] + c[1] * Math.cos(th);
                if (goalFits(gx, gy, th, side, pad)) {
                    return new double[]{gx, gy, th, c[1], pad > 0 ? 1 : 0};
                }
            }
        }
        return null;
    }

    public void startManual(String token, String direction, int rpm, double angle) {
        synchronized (missionLock) {
            if (isRunning() || bridge.hasOutstandingParkingPath()) {
                throw new IllegalStateException("请先结束自动导航");
            }
            if (rpm < 0 || rpm > hw.getJogMaxRpm() || !Double.isFinite(angle) || Math.abs(angle) > 45) {
                throw new IllegalArgumentException("手动转速需为 0–" + hw.getJogMaxRpm() + " r/min，舵角需为 -45° 至 45°");
            }
            switch (direction) {
                case "forward":
                case "backward":
                case "forward-left":
                case "forward-right": break;
                default: throw new IllegalArgumentException("无效点动方向");
            }
            hw.startManual(token, direction, rpm, angle);
        }
    }

    boolean stopForLocalizationLoss() {
        synchronized (missionLock) {
            if (!isRunning() && !hw.hasMotionUsingLocalization()) return false;
            hw.emergencyStop();
            return true;
        }
    }

    public boolean isRunning() {
        synchronized (missionLock) {
            Mission m = mission;
            return m != null && !m.aborted && !m.finished;
        }
    }

    /** 取消任务：正在做的机动会在下一拍(≤50ms)停车退出 */
    public void abort(String why) {
        synchronized (missionLock) {
            preparationSequence.incrementAndGet();
            Mission m = mission;
            if (m != null && !m.aborted) {
                m.aborted = true;
                m.waitingSinceNs = 0;
                if ((m.passageRunning || m.demo != null || m.parkingRoute != null) && !m.finished && !hw.isEmergencyStopActive()) hw.emergencyStop();
                haltParkingPath(m);
                // 发布并缓存取消终态，刷新不能重新恢复最后一条 navigating/path。
                status(m, "canceled", "任务已中止：" + why, true);
                log.info("[任务#{}] 中止: {}", m.id, why);
            }
        }
    }

    // ======================== 流程 ========================

    private void runStart(Mission m) {
        if (startWithCorner(m)) return;
        if (enabled && !m.forwardStart) {
            try {
                double[] est = bridge.getEstimatedMapPose();
                double[] p = est != null ? est : bridge.getLastAmclPose();
                // 只看"目标朝向和当前车头差多少"，不看目标在不在身后 —— 在身后但朝向一样，倒过去就行
                if (p != null) {
                    double diff = Math.abs(wrap(m.gth - p[2]));
                    if (diff > Math.toRadians(preRotateMinDeg)) {
                        status(m, "pre-rotate", "目标朝向与车头相差 " + fmt(Math.toDegrees(diff)) + "°，尝试先原地转到目标朝向", true);
                        rotateTo(m, m.gth, false);
                    }
                }
            } catch (LocalizationRefused e) {
                status(m, "failed", e.getMessage(), false, e.data);
                return;
            } catch (Refused e) {
                status(m, "pre-rotate", "不原地转(" + e.getMessage() + ")，交给 Nav2 走弧线/倒车调头", true);
            } catch (Aborted e) {
                return;
            } catch (Exception e) {
                // 已经动过车了还出错(模式反馈超时、方向相反等)，不能当没事继续交给 Nav2
                status(m, "failed", "起点旋转出错，任务终止: " + e.getMessage(), false);
                return;
            }
        }
        if (isStale(m)) return;
        try { sendGoal(m); }
        catch (Exception e) { status(m, "failed", "发送 Nav2 目标失败: " + e.getMessage(), false); }
    }

    private static double centerDistance(double[] a, double[] b) {
        double[] p = bodyToMap(a, CHASSIS_X, CHASSIS_Y), q = bodyToMap(b, CHASSIS_X, CHASSIS_Y);
        return Math.hypot(p[0]-q[0], p[1]-q[1]);
    }

    private static String legName(Mission m) {
        if (m.parkingRoute == null) return "演示路线";
        if (m.destination == null) return "一键回车位";
        return m.outbound ? "演示去程" : "演示返程";
    }

    private static String legFailure(Mission m, String reason) {
        String advice = m.parkingRoute != null && !m.outbound && m.diagnostics.noPath > 0
                ? "。请检查库口净空，尝试将接入点外移到宽处并检查直入段" : "";
        return legName(m) + "：" + reason + m.diagnostics.summary() + advice;
    }

    private void sendGoal(Mission m) {
        sendGoal(m, 0);
    }

    private void sendGoal(Mission m, int retry) {
        synchronized (m) {
            if (isStale(m)) return;
            if (m.demo != null || m.parkingRoute != null) checkDemoSafety(m);
            // 侧向对位：Nav2 先去"终点往反方向挪 side"的预备位，到了再平移过去
            double sx = m.gx + m.side * Math.sin(m.gth);
            double sy = m.gy - m.side * Math.cos(m.gth);
            CornerPlanner.Plan corner = m.plannedCorner;
            double heading = m.gth;
            if (m.passage!=null) {
                sx=m.passage.entry[0]; sy=m.passage.entry[1]; heading=m.passage.entry[2];
            } else if (corner != null) {
                sx=corner.entry[0]; sy=corner.entry[1]; heading=corner.entry[2];
            }
            final long sentMs = System.currentTimeMillis();
            final long sentNs = sentMs * 1_000_000L;
            m.diagnostics = new LegDiagnostics();
            m.request = null;
            m.tracking = new TrackingLeg(bodyToMap(new double[]{sx, sy, heading}, CHASSIS_X, CHASSIS_Y), retry);
            m.waitingSinceNs = sentNs;
            navigation.sendNavigationGoal(sx, sy, heading);
            status(m, "navigating", retry > 0 ? "已停稳，重新规划原目标（" + retry + "/" + wallReplanAttempts + "），等待安全轨迹"
                    : m.passage!=null ? "导航至通行区入口 · "+m.passage.name
                    : corner != null ? "导航至弯前停车点，计划"+corner.description()+"，再前往原目标"
                    : m.outbound ? "完整演示：已出库，从接入点导航至终点" : m.parkingRoute != null ? "导航前往回库接入点" : m.demo != null
                    ? "演示路线：" + new String[]{"驶出车位", "前往旋转点", "前往回库对准点", "返回车位"}[m.demoLeg]
                    : m.side != 0
                    ? String.format("Nav2 前往预备位 (%.2f, %.2f)，到达后平移 %.2fm", sx, sy, m.side)
                    : "Nav2 导航中", true);
            timer.schedule(() -> checkPlanTimeout(m, sentNs), planTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (m.demo != null || m.parkingRoute != null) timer.schedule(() -> {
                if (m.waitingSinceNs == sentNs && !m.tracking.stopping) failDemo(m, legFailure(m, "导航路段超时"));
            }, demoLegTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private boolean canReplan(Mission m, TrackingLeg leg) {
        return leg != null && m.demo == null && m.parkingRoute == null
                && (leg.madeProgress || leg.retry < wallReplanAttempts);
    }

    /** 首条路径超时与收到路径后的进展计时独立。 */
    private void checkPlanTimeout(Mission m, long sentNs) {
        TrackingLeg leg = m.tracking;
        if (isStale(m) || m.waitingSinceNs != sentNs) return;
        // /plan 计数也包含旧路径，只有实时保护确认本段终点后才算收到有效路径。
        if (leg != null && (leg.stopping || leg.received)) return;
        if ((m.demo != null || m.parkingRoute != null) && m.diagnostics.plans > 0) return;
        if (canReplan(m, leg)) {
            pauseForReplan(m, leg, "等待首条路径超时");
            return;
        }
        if (leg != null && (leg.retry > 0 || m.demo != null || m.parkingRoute != null)) {
            finishStopped(m, leg, "规划超时，未取得可执行路线");
            return;
        }
        long seconds = planTimeoutMs / 1000;
        if (m.demo != null || m.parkingRoute != null) {
            failDemo(m, legFailure(m, "Nav2 在 " + seconds + " 秒内未返回路径"));
            return;
        }
        m.waitingSinceNs = 0;   // 这次目标的终态(取消)不再处理，免得和下面的流程打架
        boolean cancelled = bridge.cancelAllNavGoals();
        log.warn("[任务#{}] 发目标 {}s 仍没有路径，判定规划失败，已{}取消 Nav2 目标", m.id, seconds,
                cancelled ? "" : "尝试(调用未确认)");
        worker.submit(() -> {
            handlePlanningFailure(m, "Nav2 " + seconds + "s 内未返回路径" + m.diagnostics.summary());
        });
    }

    private void onNavTerminal(int status, long stampNs) {
        Mission m = mission;
        if (m == null || m.aborted || m.waitingSinceNs == 0) return;
        synchronized (m) {
            TrackingLeg leg = m.tracking;
            if (isStale(m) || m.waitingSinceNs == 0) return;
            // 当前目标已由 Nav2 终止，无需再次等待取消回执。人工取消绝不重发。
            if (status == 6 && leg != null && !leg.stopping && stampNs >= m.waitingSinceNs
                    && (canReplan(m, leg) || (leg.received && leg.retry < wallReplanAttempts
                        && (hw.isObstacleOverride() || (m.parkingRoute != null && !m.parkingControl))))) {
                leg.cornerCandidate = leg.received;
                leg.cancelled = true;
                pauseForReplan(m, leg, "Nav2 本轮未通过" + m.diagnostics.summary(), hw.isObstacleOverride());
                return;
            }
            if (leg != null && (leg.stopping || leg.retry > 0)) {
                if (stampNs < m.waitingSinceNs) return;
                if (leg.stopping) {
                    leg.cancelled = status == 5 || status == 6;
                    return;
                }
                if (status == 6) {
                    m.waitingSinceNs = 0;
                    hw.sendVelocity(0, 0, true);
                    worker.submit(() -> finishStopped(m, leg, "Nav2 未找到可执行的绕行路线" + m.diagnostics.summary()));
                    return;
                }
            }
            if (stampNs < m.waitingSinceNs - (m.cornerTried || m.demo != null || m.parkingRoute != null ? 0 : 2_000_000_000L)) return;
            m.waitingSinceNs = 0;
            m.request = null;
            hw.sendVelocity(0, 0, true);
            if (status == 6 && leg != null && (m.diagnostics.collision > 0 || m.diagnostics.noPath > 0
                    || m.demo != null || m.parkingRoute != null)) {
                worker.submit(() -> finishStopped(m, leg, "Nav2 未找到可执行的安全路线" + m.diagnostics.summary()));
                return;
            }
        }
        if (status==4 && m.passage!=null) {
            worker.submit(()->executePassage(m));
            return;
        }
        if (status == 4 && m.plannedCorner != null) {
            worker.submit(() -> executeCorner(m));
            return;
        }
        if (m.demo != null || m.parkingRoute != null) {
            if (status == 4) worker.submit(() -> {
                if (m.parkingRoute != null) runParkingRoute(m, true);
                else runDemoLeg(m, true);
            });
            else worker.submit(() -> failDemo(m, legFailure(m, status == 5 ? "Nav2 已取消" : "Nav2 导航失败")));
            return;
        }

        if (status == 4) {
            if (m.forwardStart) {
                worker.submit(() -> finishStopped(m, m.tracking, "尚未驶离起点尾角，禁止原地对位"));
            } else if (enabled && ((goalAlign && m.precise) || m.side != 0)) {
                worker.submit(() -> runArrive(m));
            } else {
                status(m, "done", "到达目标", true);
            }
        } else if (status == 6) {
            worker.submit(() -> handlePlanningFailure(m, "Nav2 返回导航失败" + m.diagnostics.summary()));
        } else {
            status(m, "canceled", "Nav2 目标已取消", false);
        }
    }

    private void runArrive(Mission m) {
        try {
            sleep(m, settleMs);
            double[] p = freshMapPose(m, true);
            double yawErr = wrap(m.gth - p[2]);
            if (Math.abs(yawErr) > Math.toRadians(yawTolDeg)) {
                try {
                    status(m, "align", "终点朝向差 " + fmt(Math.toDegrees(yawErr)) + "°，原地旋转对正", true);
                    rotateTo(m, m.gth, true);
                    sleep(m, settleMs);
                    p = freshMapPose(m, true);
                } catch (LocalizationRefused e) {
                    throw e;
                } catch (Refused e) {
                    status(m, "align", "不做朝向对正: " + e.getMessage(), true);
                }
            }
            // 平移方向是按当前车身横向走的，朝向还差得多时横移会斜着走，宁可不移
            if (Math.abs(wrap(m.gth - p[2])) > Math.toRadians(5)) {
                status(m, "done", "到达，但朝向偏差 " + fmt(Math.toDegrees(wrap(m.gth - p[2])))
                        + "° > 5°，跳过横向对位", m.side == 0);
                return;
            }
            double dx = m.gx - p[0], dy = m.gy - p[1];
            double ex =  Math.cos(m.gth) * dx + Math.sin(m.gth) * dy;
            double ey = -Math.sin(m.gth) * dx + Math.cos(m.gth) * dy;
            if (Math.abs(ey) > lateralTolM) {
                status(m, "align", String.format("横向偏差 %.2fm(纵向 %.2fm 不处理)，平移对位", ey, ex), true);
                lateralMove(m, ey);
            }
            status(m, "done", "到达并完成对位", true);
        } catch (LocalizationRefused e) {
            status(m, "failed", e.getMessage(), false, e.data);
        } catch (Refused e) {
            status(m, "done", "到达，对位未执行: " + e.getMessage(), m.side == 0);
        } catch (Aborted e) {
            // 被新目标/取消打断，什么都不用报
        } catch (Exception e) {
            status(m, "failed", "终点对位出错: " + e.getMessage(), false);
        }
    }

    private void runShiftRetry(Mission m, double[] p, String reason) {
        m.shiftTried = true;
        try {
            if (isStale(m)) return;
            double left  = sideClearance(p, true);
            double right = sideClearance(p, false);
            if (Math.min(left, right) >= corridorTightM) {
                reportNoShift(m, reason + String.format("；当前位置左右净空 %.2f m / %.2f m，未触发自动侧移", left, right));
                return;
            }
            if (Math.abs(left - right) < lateralTolM * 2) {
                reportNoShift(m, reason + String.format("；当前位置左右净空 %.2f m / %.2f m 接近，未触发自动侧移", left, right));
                return;
            }
            // 往空的一侧移，移到挤的那侧留出 外扩+0.15m 就够(不强行居中：空的那侧可能很远，没必要一口气移很多)
            boolean toLeft = left > right;
            double need = mapController.getGlobalFootprintPadding() + 0.15 - Math.min(left, right);
            double dist = Math.min(corridorShiftMaxM, Math.max(0.10, need));
            double shift = toLeft ? dist : -dist;
            boolean blockedLeft = !toLeft;
            double blockedCloud = blockedLeft ? guard.getLeftClearanceM() : guard.getRightClearanceM();
            status(m, "shift", String.format("规划失败，%s侧被挡(左%.2fm/右%.2fm，被挡侧点云 %s)，向%s平移 %.2fm 后重试一次",
                    blockedLeft ? "左" : "右", left, right, fmtClear(blockedCloud), toLeft ? "左" : "右", dist), true);
            lateralMove(m, shift);
            if (isStale(m)) return;

            // 移完先停稳、让点云和代价地图跟上，再判断到底移开没有
            sleep(m, settleMs);
            double after = blockedLeft ? guard.getLeftClearanceM() : guard.getRightClearanceM();
            if (blockedCloud < 0.10 && after < 0.10) {
                // 移了 dist 米，被挡那侧点云净空还是 0 → 那些点跟着车走，是车身自己的点(自身点过滤箱没罩住)
                status(m, "failed", String.format("平移 %.2fm 后%s侧点云净空仍是 %s：挡住的是车身自己的点(跟着车走)，侧移解决不了。"
                        + "检查机器人上 mapping.launch.py 里 livox_self_filter 的过滤箱是否已加余量", dist,
                        blockedLeft ? "左" : "右", fmtClear(after)), false);
                return;
            }
            // 代价地图里平移前标的旧障碍格还在，直接重发 Smac 大概率还说起点压障碍 —— 先清一次
            bridge.callService("/global_costmap/clear_entirely_global_costmap", "nav2_msgs/srv/ClearEntireCostmap",
                    new JsonObject(), 2000);
            bridge.callService("/local_costmap/clear_entirely_local_costmap", "nav2_msgs/srv/ClearEntireCostmap",
                    new JsonObject(), 2000);
            sleep(m, 1500);   // global_costmap 1Hz 刷新，等它按新位置重新标一遍
            sendGoal(m);
        } catch (LocalizationRefused e) {
            status(m, "failed", e.getMessage(), false, e.data);
        } catch (Refused e) {
            status(m, "failed", "Nav2 导航失败；侧移未执行: " + e.getMessage(), false);
        } catch (Aborted e) {
            // 被打断
        } catch (Exception e) {
            status(m, "failed", "侧移出错: " + e.getMessage(), false);
        }
    }

    // ======================== 机动原子动作 ========================

    /** 原地旋转到 map 系朝向 targetYaw。闭环用 /Odometry 的偏航增量(连续、50Hz，AMCL 小角度不更新) */
    private void rotateTo(Mission m, double targetYaw, boolean freshPose) throws Exception {
        double[] p = freshMapPose(m, freshPose);
        rotate(m, p, wrap(targetYaw - p[2]), false);
    }

    private void rotate(Mission m, double[] p, double err0, boolean fullTurn) throws Exception {
        double[] o0 = bridge.getOdomPose(1500);
        if (o0 == null) throw new Refused("/Odometry 没有新数据");
        double tol = Math.toRadians(yawTolDeg);
        if (Math.abs(err0) <= tol) return;
        if (!hw.isPlcWritable()) throw new Refused("PLC 未启用/未连接，机动不执行");

        Map<String, Object> rc = rotationSafety.check();
        if (m.parkingControl && Boolean.TRUE.equals(rc.get("obstructed"))) throw new FixedObstacle();
        if (!Boolean.TRUE.equals(rc.get("canRotate"))) throw new Refused("旋转判定: " + rc.get("message"));
        double[] c = bodyToMap(p, -rotationSafety.getCenterOffsetM(), rotationSafety.getCenterLeftM());
        String why = mapController.staticMapBlockedCircle(c[0], c[1], rotationSafety.getRequiredRadiusM());
        if (why != null) throw new Refused("静态地图扫转圆(半径 " + fmt(rotationSafety.getRequiredRadiusM()) + "m)不空: " + why);

        log.info("[任务#{}] 原地旋转 {}°", m.id, fmt(Math.toDegrees(err0)));
        long t0 = System.currentTimeMillis();
        Runnable rotationGuard = (m.cornerActive || m.demo != null || m.parkingRoute != null) ? () -> {
            checkAlive(m, t0, demoRotationTimeoutMs);
            if (m.cornerActive) checkCornerSafety(m); else checkDemoSafety(m);
            if (m.parkingControl && fixedBlocked()) throw new FixedObstacle();
            Map<String, Object> live = rotationSafety.check();
            if (m.parkingControl && Boolean.TRUE.equals(live.get("obstructed"))) throw new FixedObstacle();
            if (!Boolean.TRUE.equals(live.get("canRotate"))) {
                throw new IllegalStateException("旋转中净空检查失败：" + live.get("message"));
            }
        } : null;
        boolean restored;
        hw.beginManeuver();
        try {
            double turned = 0, prev = o0[2];
            int lastDir = 0, reversals = 0;
            while (true) {
                checkAlive(m, t0, fullTurn ? demoRotationTimeoutMs : timeoutMs);
                hw.maneuverKeepalive();
                // 1s：/Odometry 走 rosbridge、和大点云挤同一条 WebSocket，偶尔晚到几百毫秒是正常的
                double[] o = bridge.getOdomPose(1000);
                if (o == null) throw new IllegalStateException("/Odometry 超过 1s 没更新，无法闭环");
                double delta = wrap(o[2] - prev);
                if ((fullTurn || m.parkingRoute != null || m.cornerActive) && Math.abs(delta) > Math.toRadians(30)) throw new Refused("旋转里程计角度跳变");
                turned += delta;
                prev = o[2];
                double rem = err0 - turned;
                if (Math.abs(rem) <= tol) break;
                if (fullTurn && rem < 0) throw new Refused("旋转超出允许角度");
                // 第一段就往反方向转了 3° 以上 = 左右旋点位映射和预期相反，立刻停
                if (reversals == 0 && Math.abs(turned) > Math.toRadians(3) && Math.signum(turned) != Math.signum(err0)) {
                    throw new IllegalStateException("旋转方向与指令相反(V1001.5/V1001.6 映射需现场核对)");
                }
                if ((m.parkingRoute != null || m.cornerActive) && Math.signum(rem) != Math.signum(err0)) throw new Refused("旋转过冲，已停止");
                int dir = rem > 0 ? +1 : -1;               // +1 = 左旋 = 偏航增大
                if (lastDir != 0 && dir != lastDir && ++reversals > 2) {
                    log.warn("[任务#{}] 旋转来回过冲 {} 次，停在剩余 {}°", m.id, reversals, fmt(Math.toDegrees(rem)));
                    break;
                }
                lastDir = dir;
                int rpm = Math.abs(rem) < Math.toRadians(rotateSlowDeg) ? rotateSlowRpm : rotateRpm;
                if (rotationGuard == null) hw.maneuverDrive(RobotHardwareService.ManeuverKind.ROTATE, dir, rpm);
                else hw.maneuverDrive(RobotHardwareService.ManeuverKind.ROTATE, dir, rpm, rotationGuard);
                Thread.sleep(50);
            }
        } finally {
            restored = hw.stopAndRestoreManeuver();
            if (rotationGuard != null && !restored) throw new Refused("旋转结束后直行模式未恢复");
        }
    }

    /** 沿车身横向平移 dyLeft 米(左正)。闭环用 /Odometry 位移在起始车身系的横向分量 */
    private void lateralMove(Mission m, double dyLeft) throws Exception {
        if (Math.abs(dyLeft) <= lateralTolM) return;
        lateralMove(m, dyLeft, freshMapPose(m, true));
    }

    private void lateralMove(Mission m, double dyLeft, double[] p) throws Exception {
        if (Math.abs(dyLeft) <= lateralTolM) return;
        if (Math.abs(dyLeft) > lateralMaxM) {
            throw new Refused(String.format("需平移 %.2fm 超过单次上限 %.2fm", dyLeft, lateralMaxM));
        }
        if (!hw.isPlcWritable()) throw new Refused("PLC 未启用/未连接，机动不执行");
        double[] o0 = bridge.getOdomPose(1500);
        if (o0 == null) throw new Refused("/Odometry 没有新数据");
        boolean toLeft = dyLeft > 0;
        double need = Math.abs(dyLeft) + lateralMarginM;

        // ① 点云：看得见的那段侧边外 need 米内不能有东西
        long age = guard.getAgeMs();
        if (age < 0 || age > 1000) throw new Refused("侧向点云判定数据过期(" + age + "ms)");
        double seen = toLeft ? guard.getLeftClearanceM() : guard.getRightClearanceM();
        if (m.parkingControl && seen < need) throw new FixedObstacle();
        if (seen < need) throw new Refused(String.format("%s侧点云净空 %.2fm < 需要 %.2fm", toLeft ? "左" : "右", seen, need));

        // ② 静态地图：整条车身长度的扫掠带(车身后段点云看不到，靠它兜)
        double[][] strip = ParkingBay.sweptFootprint(p, 0, 0, toLeft ? need : -need);
        if (mapController.staticMapPolygonHasOccupied(strip)) throw new Refused("静态地图平移扫掠带有障碍");

        log.info("[任务#{}] 平移 {}{}m", m.id, toLeft ? "向左 " : "向右 ", fmt(Math.abs(dyLeft)));
        long t0 = System.currentTimeMillis();
        Runnable lateralGuard = (m.cornerActive || m.demo != null || m.parkingRoute != null) ? () -> {
            checkAlive(m, t0);
            if (m.cornerActive) checkCornerSafety(m); else checkDemoSafety(m);
            if (m.parkingControl && fixedBlocked()) throw new FixedObstacle();
            double live = toLeft ? guard.getLeftClearanceM() : guard.getRightClearanceM();
            if (m.parkingControl && live < lateralMarginM) throw new FixedObstacle();
            if (live < lateralMarginM) throw new IllegalStateException("平移方向净空不足，停止入库");
        } : null;
        boolean restored;
        hw.beginManeuver();
        try {
            int lastDir = 0, reversals = 0;
            while (true) {
                checkAlive(m, t0);
                hw.maneuverKeepalive();
                // 1s：/Odometry 走 rosbridge、和大点云挤同一条 WebSocket，偶尔晚到几百毫秒是正常的
                double[] o = bridge.getOdomPose(1000);
                if (o == null) throw new IllegalStateException("/Odometry 超过 1s 没更新，无法闭环");
                double wx = o[0] - o0[0], wy = o[1] - o0[1];
                double moved = -Math.sin(o0[2]) * wx + Math.cos(o0[2]) * wy;   // 起始车身系横向位移，左正
                if (Math.abs(wrap(o[2] - o0[2])) > Math.toRadians(5)) {
                    throw new IllegalStateException("平移中车头偏转超过 5°，停止");
                }
                double rem = dyLeft - moved;
                if (Math.abs(rem) <= lateralTolM) break;
                if (reversals == 0 && Math.abs(moved) > 0.05 && Math.signum(moved) != Math.signum(dyLeft)) {
                    throw new IllegalStateException("平移方向与指令相反(平移模式 V1001.5=左/V1001.6=右 需现场核对)");
                }
                // 移动中持续盯点云：侧边到障碍小于余量立刻停
                double live = rem > 0 ? guard.getLeftClearanceM() : guard.getRightClearanceM();
                long liveAge = guard.getAgeMs();
                if (liveAge < 0 || liveAge > 1000) throw new IllegalStateException("平移中点云判定中断");
                if (m.parkingControl && live < lateralMarginM) throw new FixedObstacle();
                if (live < lateralMarginM) {
                    throw new IllegalStateException(String.format("平移中侧边净空 %.2fm < 余量 %.2fm，停止", live, lateralMarginM));
                }
                // 现场确认(2026-09-15)：平移模式 V1001.5("前进")=向左，V1001.6("后退")=向右
                int dir = rem > 0 ? +1 : -1;               // 需要向左 → V1001.5
                if (lateralGuard != null && dir != (toLeft ? 1 : -1)) {
                    throw new Refused("平移入库发生过冲，车辆已停车");
                }
                if (lastDir != 0 && dir != lastDir && ++reversals > 2) {
                    log.warn("[任务#{}] 平移来回过冲，停在剩余 {}m", m.id, fmt(rem));
                    break;
                }
                lastDir = dir;
                int rpm = Math.abs(rem) < lateralSlowM ? lateralSlowRpm : lateralRpm;
                if (lateralGuard == null) hw.maneuverDrive(RobotHardwareService.ManeuverKind.LATERAL, dir, rpm);
                else hw.maneuverDrive(RobotHardwareService.ManeuverKind.LATERAL, dir, rpm, lateralGuard);
                Thread.sleep(50);
            }
        } finally {
            restored = hw.stopAndRestoreManeuver();
            if (lateralGuard != null && !restored) throw new Refused("平移结束后直行模式未恢复");
        }
    }

    // ======================== 工具 ========================

    /**
     * 车当前在 map 系的位姿(雷达点)。
     * AMCL 只在车动过 update_min_d/a 才出新值，车刚停时缓存里可能是 0.25m 之前的位置 ——
     * 对位要精确就先调 /request_nomotion_update 逼它就地更新一次，等到新值再用。
     */
    private double[] freshMapPose(Mission m, boolean requireFresh) throws Exception {
        if (requireFresh) {
            StablePose checked = awaitStablePose(m, 0);
            m.poseSample = checked.sample;
            return checked.pose;
        }
        double[] p = bridge.getEstimatedMapPose();
        if (p == null) throw new Refused("没有可用的定位和新鲜里程计，本次机动未执行");
        return p;
    }

    private StablePose awaitStablePose(Mission m, long preparationId) throws Refused, InterruptedException {
        long started = System.currentTimeMillis();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(localizationCheckTimeoutMs);
        long lastKick = 0;
        int stable = 0;
        ROS2BridgeService.AmclSample previous = bridge.getAmclSample();
        ROS2BridgeService.AmclSample settleOrigin=previous;
        while (System.nanoTime() < deadline) {
            if (m != null && isStale(m)) throw new Aborted("任务已中止");
            if (m == null && preparationSequence.get() != preparationId) throw new IllegalArgumentException("定位检查已取消");
            previous=bridge.refreshAmclSample(previous);
            if(settleOrigin.odomReference==null) settleOrigin=previous;
            for(ROS2BridgeService.AmclSample current:bridge.getAmclSamplesAfter(previous.sequence)) {
                if(current.receivedAtMs<started){previous=current;continue;}
                if(current.odomReference==null) break; // Do not overwrite a pending observation with a newer one.
                double[] correction=NavigationGeometry.correction(previous.pose,previous.odomReference,current.pose,current.odomReference);
                double[] cumulative=NavigationGeometry.correction(settleOrigin.pose,settleOrigin.odomReference,current.pose,current.odomReference);
                if(m==null && cumulative!=null && (cumulative[0]>localizationSettleMaxCorrectionM || cumulative[1]>Math.toRadians(localizationSettleMaxCorrectionDeg)))
                    throw localizationJump(settleOrigin,current,cumulative,m==null ? "目标预检查" : "机动前检查");
                if(correction!=null && correctionTooLarge(correction)) {
                    boolean stationary=previous.odomReference!=null &&
                            Math.hypot(current.odomReference[0]-previous.odomReference[0],current.odomReference[1]-previous.odomReference[1])<=0.02 &&
                            Math.abs(NavigationGeometry.wrap(current.odomReference[2]-previous.odomReference[2]))<=Math.toRadians(0.5);
                    if(m==null && stationary && correction[0]<=localizationSettleMaxCorrectionM &&
                            correction[1]<=Math.toRadians(localizationSettleMaxCorrectionDeg)) {
                        log.info("[定位预检查] 尚未发目标，静止时定位修正 {}m/{}deg，重新等待连续稳定更新",fmt(correction[0]),fmt(Math.toDegrees(correction[1])));
                        stable=0;previous=current;continue;
                    }
                    throw localizationJump(previous,current,correction,m==null ? "目标预检查" : "机动前检查");
                }
                stable=correction==null ? 0 : stable+1;
                previous=current;
                if(stable>=Math.max(2,localizationStableUpdates)) {
                    double[] now=NavigationGeometry.predict(current.pose,current.odomReference,bridge.getOdomPose(1500));
                    if(now==null) throw new LocalizationRefused("定位检查失败：没有新鲜里程计，无法确认定位稳定，本次未执行",localizationErrorData());
                    log.info("[定位稳定检查] 新更新={} 位姿=({}, {}, {}deg)",stable,fmt(now[0]),fmt(now[1]),fmt(Math.toDegrees(now[2])));
                    return new StablePose(now,current);
                }
            }
            if (System.currentTimeMillis() - lastKick >= 400) {
                bridge.callService("/request_nomotion_update", "std_srvs/srv/Empty", new JsonObject(), 1000);
                lastKick = System.currentTimeMillis();
            }
            Thread.sleep(50);
        }
        Map<String,Object> data=localizationErrorData();
        data.put("timing",bridge.localizationTiming(null));
        log.warn("[定位时间对齐] 预检查超时 timing={}",data.get("timing"));
        throw new LocalizationRefused("定位检查超时：未获得连续稳定的新 AMCL 位姿及对应里程计；时间诊断已记录到 Java 日志",data);
    }

    private boolean correctionTooLarge(double[] correction) {
        return correction[0] > localizationMaxCorrectionM || correction[1] > Math.toRadians(localizationMaxCorrectionDeg);
    }

    private Map<String, Object> localizationErrorData() {
        Map<String, Object> d = new java.util.LinkedHashMap<>();
        d.put("code", "LOCALIZATION_UNSTABLE"); d.put("clearDiagnostic", true);
        return d;
    }

    private LocalizationRefused localizationJump(ROS2BridgeService.AmclSample previous, ROS2BridgeService.AmclSample current, double[] correction) {
        return localizationJump(previous,current,correction,"导航运行检查");
    }
    private LocalizationRefused localizationJump(ROS2BridgeService.AmclSample previous, ROS2BridgeService.AmclSample current, double[] correction,String stage) {
        Map<String, Object> d = localizationErrorData();
        d.put("stage",stage);d.put("previousOdom",previous.odomReference);d.put("currentOdom",current.odomReference);
        d.put("previousRosStampNs",previous.rosStampNs);d.put("currentRosStampNs",current.rosStampNs);
        d.put("previousPose", previous.pose); d.put("currentPose", current.pose);
        d.put("timing",bridge.localizationTiming(current));
        d.put("correctionM", correction[0]); d.put("correctionDeg", Math.toDegrees(correction[1]));
        log.warn("[定位修正超限] stage={} previousMap={} currentMap={} previousOdom={} currentOdom={} correctionM={} correctionDeg={} timing={}",
                stage,java.util.Arrays.toString(previous.pose),java.util.Arrays.toString(current.pose),java.util.Arrays.toString(previous.odomReference),
                java.util.Arrays.toString(current.odomReference),correction[0],Math.toDegrees(correction[1]),d.get("timing"));
        return new LocalizationRefused(String.format("定位发生跳变：扣除里程计运动后偏移 %.2fm、朝向 %.1f°；停止本次任务及自动侧移；请核对定位，稳定后重试上次目标；明显偏离实际车位时再重设初始位姿",
                correction[0], Math.toDegrees(correction[1])), d);
    }

    private LocalizationRefused alignmentFailure(ROS2BridgeService.AmclSample sample,String reason) {
        Map<String,Object> data=localizationErrorData();
        data.put("code","LOCALIZATION_TIME_UNALIGNED");
        Map<String,Object> timing=bridge.localizationTiming(sample);data.put("timing",timing);
        log.warn("[定位时间对齐失败] reason={} timing={}",reason,timing);
        Object odomValue=timing.get("odom");
        Map<?,?> odom=odomValue instanceof Map ? (Map<?,?>)odomValue : java.util.Collections.emptyMap();
        String code=String.valueOf(odom.get("reason"));
        String detail="AFTER_LATEST".equals(code) ? "定位时间晚于已收到的里程计" :
                "BEFORE_HISTORY".equals(code) ? "定位时间早于里程计历史窗口" :
                "ODOM_GAP_TOO_LARGE".equals(code) ? "里程计采样间隔过大" :
                "MISSING_AMCL_STAMP".equals(code) ? "定位消息缺少时间戳" :
                "NO_ODOMETRY".equals(code) ? "未收到有时间戳的里程计" : code;
        if(odom.get("bracketGapMs") instanceof Number) detail+=String.format("，间隔%.1fms",((Number)odom.get("bracketGapMs")).doubleValue());
        if(odom.get("amclMinusLatestMs") instanceof Number) detail+=String.format("，定位比最新里程计%+.1fms",((Number)odom.get("amclMinusLatestMs")).doubleValue());
        return new LocalizationRefused(reason+"；"+detail+"。时间诊断已写入 Java 日志，请保留日志和 timing.json",data);
    }

    // Only the active Nav2 leg uses the mailbox. Zero velocity never waits for a map scan.
    private boolean interceptVelocity(double linear, double angular) {
        Mission m = mission;
        if (m == null) return false;
        synchronized (m) {
            if (isStale(m)) return linear != 0 || angular != 0;
            if (m.parkingControl) return false;
            TrackingLeg leg = m.tracking;
            if (Math.abs(linear) <= 0.01) {
                m.request = null;
                hw.sendVelocity(0, 0, true);
                return true;
            }
            if (leg != null && m.waitingSinceNs != 0 && !leg.stopping && leg.received) {
                m.request = new DriveRequest(linear, angular, leg);
            }
            return true;
        }
    }

    private boolean forwardMotion() {
        Mission m = mission;
        if (m == null || isStale(m) || m.demo != null || m.parkingRoute != null || m.waitingSinceNs == 0) return false;
        DriveRequest r = m.request;
        if (!forwardTailOverlayEnabled || r == null || r.leg != m.tracking || r.leg.stopping || !r.leg.received
                || !Double.isFinite(r.linear) || !Double.isFinite(r.angular) || r.linear <= 0.01
                || System.nanoTime() - r.receivedNs > 300_000_000L) return false;
        RobotHardwareService.DriveMode mode = hw.getCurrentMode();
        return mode == RobotHardwareService.DriveMode.STRAIGHT_FORWARD
                || (mode == RobotHardwareService.DriveMode.STOP && hw.getLastRpm() == 0);
    }

    private void checkDriveRequest(Mission m, TrackingLeg leg, double[] pose) {
        double limit = hw.getObstacleStopDistance();
        long age = guard.getAgeMs();
        if (!Double.isFinite(limit) || limit <= 0 || age < 0 || age > 1000) {
            stopDriving(m, leg, "雷达停车距离未启用或避障数据过期", null);
            return;
        }
        DriveRequest request = m.request;
        if (m.forwardStart && request != null && request.linear < 0) {
            finishStopped(m, leg, "起点车尾附近有占用，当前路线要求倒车，禁止起步");
            return;
        }
        if (request != null && request.linear < 0 && guard.isForwardFrame()) {
            // 换向前先停，等按原规则检查过的新帧，禁止借用前进净空倒车。
            hw.sendVelocity(0, 0, true);
            return;
        }
        if (hw.isObstacleOverride() || guard.getClearanceM() < limit) {
            // 规划往往先于第一条速度到达。静止时给点云一次按前进方向复核的机会，期间不发车。
            if (m.demo == null && m.parkingRoute == null && !guard.isForwardFrame()
                    && hw.getCurrentMode() == RobotHardwareService.DriveMode.STOP && hw.getLastRpm() == 0
                    && (request == null || request.linear > 0.01)) {
                long now = System.nanoTime();
                if (leg.blockedStartNs == 0) leg.blockedStartNs = now;
                if (now - leg.blockedStartNs < 1_000_000_000L) return;
            }
            pauseForReplan(m, leg, String.format("雷达%s净空 %.2f m，低于停车阈值 %.2f m", guard.getHitDirection(), guard.getClearanceM(), limit), true);
            return;
        }
        leg.blockedStartNs = 0;
        if (request == null || request.leg != leg) return;
        if (!Double.isFinite(request.linear) || !Double.isFinite(request.angular)) {
            stopDriving(m, leg, "导航速度指令无效", null);
            return;
        }
        double travel = Math.copySign(limit, request.linear);
        double k = guard.requestedCurvature(request.linear, request.angular);
        double free = mapController.predictedWallDistance(pose, k, travel, m.forwardStart);
        // While steering, the wheel feedback can differ from the requested arc.
        if (hw.getLastRpm() != 0) {
            double actual = guard.drivingCurvature(hw.getSteerAngleForGuardDeg());
            double signed = hw.getCurrentMode() == RobotHardwareService.DriveMode.STRAIGHT_BACKWARD ? -limit : limit;
            if (signed != travel || Math.abs(k - actual) > 1e-6) {
                free = Math.min(free, mapController.predictedWallDistance(pose, actual, signed, m.forwardStart));
            }
        }
        if (free <= limit) {
            leg.cornerCandidate = leg.retry > 0;
            pauseForReplan(m, leg, String.format("预测整车再行驶约 %.2f m 将遇到墙体或未知区，停车距离 %.2f m", free, limit));
            return;
        }
        synchronized (m) {
            if (isStale(m) || m.waitingSinceNs == 0 || m.tracking != leg || leg.stopping ||
                    request != m.request || request.sent || System.nanoTime() - request.receivedNs > 300_000_000L ||
                    hw.getObstacleStopDistance() != limit || hw.isObstacleOverride()
                    || (request.linear < 0 && guard.isForwardFrame())) return;
            request.sent = true;
            hw.sendVelocity(request.linear, request.angular, true);
        }
    }

    private void pauseForReplan(Mission m, TrackingLeg leg, String reason) {
        pauseForReplan(m, leg, reason, false);
    }

    private void pauseForReplan(Mission m, TrackingLeg leg, String reason, boolean lidarBlocked) {
        synchronized (m) {
            if (isStale(m) || m.tracking != leg || leg.stopping || m.waitingSinceNs == 0) return;
            leg.stopping = true;
            m.request = null;
            hw.sendVelocity(0, 0, true);
        }
        status(m, "navigating", reason + "，正在停车确认", true);
        worker.submit(() -> retryAfterStop(m, leg, reason, lidarBlocked));
    }

    private void checkCornerSafety(Mission m) {
        if (isStale(m)) throw new Aborted("任务已中止");
        if (m.passageRunning || m.parkingRoute != null) checkDemoSafety(m);
        if (m.plannedCorner!=null && !m.cornerMap.equals(mapController.navigationMapName()))
            throw new IllegalStateException("窄弯地图已切换");
        long age = guard.getAgeMs();
        double limit = hw.getObstacleStopDistance();
        if (!bridge.isConnected() || !bridge.isNavMode() || bridge.getOdomPose(500) == null
                || !hw.isPlcWritable() || !hw.hasFreshFeedback() || hw.isEmergencyStopActive()
                || hw.isPlcFaultActive() || hw.isTestActive() || hw.readStatus().isExternalStop()
                || hw.readStatus().isFaultBumper() || age < 0 || age > 1000 || !(limit > 0)
                || (!m.parkingControl && fixedBlocked())) {
            throw new IllegalStateException("窄弯机动保护条件不满足");
        }
    }

    private boolean tryCorner(Mission m, TrackingLeg leg) throws Exception {
        if (!enabled || !corridorShift || m.cornerTried || m.forwardStart || m.parkingControl || m.demo != null
                || !leg.cornerCandidate || leg.validatedPath == null || !leg.cancelled) return false;
        m.cornerTried = true;
        sleep(m, settleMs);
        double[] p = freshMapPose(m, true);
        checkCornerSafety(m);
        if (hw.readStatus().isWalking() || hw.readStatus().getFeedbackSpeed() != 0
                || hw.readStatus().getFeedbackMotorRpm() != 0) throw new IllegalStateException("窄弯机动前未停稳");
        double[] center = bodyToMap(p, CHASSIS_X, CHASSIS_Y);
        double angle = leg.validatedPath.turnCorrection(center[0], center[1], p[2]);
        if (!Double.isFinite(angle)) return false;
        double left = sideClearance(p, true), right = sideClearance(p, false);
        double gap = Math.min(left, right);
        double distance = Math.min(Math.min(corridorShiftMaxM, lateralMaxM),
                Math.min(Math.abs(left-right)/2, corridorTightM-gap));
        m.cornerActive = true;
        try {
            if (distance > lateralTolM && Math.max(left,right) >= distance + lateralMarginM) {
                double shift = left > right ? distance : -distance;
                status(m, "shift", String.format("窄弯停稳，检查向%s横移 %.2f m 的整车净空", shift > 0 ? "左" : "右", distance), true);
                lateralMove(m, shift, p);
            } else if (Math.abs(angle) >= Math.toRadians(15) && Math.abs(angle) <= Math.toRadians(60)) {
                status(m, "pre-rotate", String.format("检查扫转圆，尝试沿本段路径旋转 %.1f°", Math.toDegrees(angle)), true);
                rotate(m, p, angle, false);
            } else return false;
            return true;
        } finally {
            m.cornerActive = false;
        }
    }

    private void retryAfterStop(Mission m, TrackingLeg leg, String reason, boolean lidarBlocked) {
        if (isStale(m) || m.tracking != leg) return;
        try {
            int consecutive = leg.madeProgress ? 0 : leg.retry;
            if (consecutive >= wallReplanAttempts && !lidarBlocked && leg.diversion==null) {
                finishStopped(m, leg, reason + "，已达到重规划上限");
                return;
            }
            boolean cancelSent = leg.cancelled || bridge.cancelAllNavGoals();
            long start = System.nanoTime(), stableSince = start;
            long firstClearFrame = -1;
            long observedBlock=hw.lastBlockedNs();
            long obstacleWaitStart = 0;
            long stopRequestedMs = System.currentTimeMillis();
            boolean confirmed = false;
            double[] reference = bridge.getOdomPose(500);
            for (;;) {
                if (isStale(m) || m.tracking != leg) return;
                long now = System.nanoTime();
                double[] odom = bridge.getOdomPose(500);
                if (!NavigationGeometry.finitePose(reference) || !NavigationGeometry.finitePose(odom) || !hw.isPlcWritable() || hw.isPlcFaultActive()
                        || hw.isTestActive() || hw.isEmergencyStopActive() || !bridge.isConnected() || !bridge.isNavMode()) {
                    throw new IllegalStateException("定位、连接或底盘状态异常");
                }
                if (hw.getCurrentMode() != RobotHardwareService.DriveMode.STOP || hw.getLastRpm() != 0 ||
                        Math.hypot(odom[0]-reference[0], odom[1]-reference[1]) > 0.01 ||
                        Math.abs(wrap(odom[2]-reference[2])) > Math.toRadians(0.5)) {
                    reference = odom;
                    stableSince = now;
                }
                RobotHardwareService.PlcStatus feedback = hw.readStatus();
                if (feedback.isExternalStop() || feedback.isFault() || feedback.isFaultBumper() || feedback.isFaultEmergencyStop()) {
                    throw new IllegalStateException("底盘保护已触发");
                }
                boolean stationary = hw.hasFreshFeedback()
                        && feedback.getSampledAtMs() > stopRequestedMs && !feedback.isWalking()
                        && feedback.getFeedbackSpeed() == 0 && feedback.getFeedbackMotorRpm() == 0;
                boolean stopped = stationary && now - stableSince >= 750_000_000L;
                if (!stopped) firstClearFrame = -1;
                if (confirmed && !stopped && stationary && hw.getCurrentMode() == RobotHardwareService.DriveMode.STOP
                        && hw.getLastRpm() == 0) {
                    // 等待时里程计缓慢漂移也会越过 1cm，重新确认，不沿用先前的连续净空。
                    confirmed = false;
                    start = now;
                }
                if (!stopped && (confirmed || now - start > stopConfirmTimeoutS * 1e9)) {
                    throw new IllegalStateException("未确认停稳，模式=" + hw.getCurrentMode() + "，指令转速=" + hw.getLastRpm()
                            + "，反馈速度=" + feedback.getFeedbackSpeed() + "，反馈转速=" + feedback.getFeedbackMotorRpm()
                            + "，里程计稳定时间=" + (now - stableSince) / 1_000_000L + "ms");
                }
                confirmed |= stopped;
                double limit = hw.getObstacleStopDistance();
                long age = guard.getAgeMs();
                if (stopped && (age < 0 || age > 1000 || !Double.isFinite(limit) || limit <= 0)) {
                    finishStopped(m, leg, "雷达避障未就绪，不能自动恢复");
                    return;
                }
                boolean cancelled = cancelSent && leg.cancelled;
                if (!cancelled && now - start > 8_000_000_000L) {
                    finishStopped(m, leg, reason + "，旧导航未确认取消");
                    return;
                }
                if (stopped && cancelled) {
                    boolean clear = !hw.isObstacleOverride() && guard.getClearanceM() >= limit;
                    if (!clear) lidarBlocked = true;
                    if (!lidarBlocked) {
                        if (leg.diversion!=null || !tryCorner(m, leg)) break;
                        // 机动结束后重新等待 PLC 零速及里程计稳定，不能沿用机动前的停稳确认。
                        confirmed = false;
                        start = stableSince = System.nanoTime();
                        stopRequestedMs = System.currentTimeMillis();
                        reference = bridge.getOdomPose(500);
                        continue;
                    }
                    if (obstacleWaitStart == 0) {
                        obstacleWaitStart = now;
                        status(m, "navigating", String.format("已停稳，等待障碍离开，连续净空 %.1f 秒后恢复", obstacleWaitS), true);
                    }
                    long latestBlock=hw.lastBlockedNs();
                    if (observedBlock!=latestBlock) { firstClearFrame=-1; observedBlock=latestBlock; }
                    long frame = guard.getLastUpdateMs();
                    if (!clear) firstClearFrame = -1;
                    else if (firstClearFrame < 0) firstClearFrame = frame;
                    else if (frame - firstClearFrame >= obstacleWaitS * 1000.0) break;
                    if (now - obstacleWaitStart > (obstacleTimeoutS + obstacleWaitS) * 1e9) {
                        finishStopped(m, leg, "等待障碍离开超时，未确认持续净空");
                        return;
                    }
                }
                sleep(m, 50);
            }
            if (!isStale(m) && m.tracking == leg) {
                if (lidarBlocked) status(m, "navigating", "障碍已离开，重新检查原路线", true);
                if (leg.diversion!=null) {
                    try { divertToPassage(m,leg); }
                    catch (java.io.IOException | IllegalArgumentException e) {
                        finishStopped(m,leg,"通行区衔接失败："+e.getMessage());
                    }
                    return;
                }
                sendGoal(m, lidarBlocked ? consecutive : consecutive + 1);
            }
        } catch (Refused refused) {
            finishStopped(m, leg, "窄弯机动未通过：" + refused.getMessage());
        } catch (Aborted ignored) {
            // Manual cancellation or replacement owns the stop.
        } catch (Exception e) {
            if (!isStale(m)) stopDriving(m, m.tracking, "停车重规划失败：" + e.getMessage(), null);
        }
    }

    /** No route is a normal stop, never a PLC alarm reset or emergency pulse. */
    private void finishStopped(Mission m, TrackingLeg leg, String reason) {
        synchronized (missionLock) {
            if (isStale(m) || m.tracking != leg) return;
            m.aborted = true;
            m.waitingSinceNs = 0;
            m.request = null;
            hw.sendVelocity(0, 0, true);
            try { bridge.cancelAllNavGoals(); }
            finally { status(m, "failed", reason + "，保持停车，任务结束", false); }
        }
    }

    /** Independent of Nav2 planning latency and the 32 s steering/progress window. */
    private void monitorDriving() {
        Mission m = mission;
        if (m == null || isStale(m)) return;
        TrackingLeg leg = m.tracking;
        try {
            boolean automatic = m.waitingSinceNs != 0;
            if (!automatic && !m.parkingControl && !hw.isManeuverActive()) return;
            // Use a paired AMCL sample, never a historical or smoothed marker from the UI.
            ROS2BridgeService.AmclSample anchor = bridge.getAmclSample();
            // A new AMCL observation can arrive before its matching odometry. Project the
            // last paired observation in the interim, without advancing the jump monitor.
            if (anchor == null || anchor.odomReference == null) anchor = m.poseSample;
            double[] pose = anchor == null ? null :
                    NavigationGeometry.predict(anchor.pose, anchor.odomReference, bridge.getOdomPose(500));
            if (!NavigationGeometry.finitePose(pose)) {
                stopDriving(m, leg, "缺少配对定位或新鲜里程计", null);
                return;
            }
            boolean occupied = mapController.staticMapPolygonHasOccupied(footprintPoly(pose[0], pose[1], pose[2], 0));
            if (!occupied) m.forwardStart = false;
            else if (!m.forwardStart || hw.getCurrentMode() == RobotHardwareService.DriveMode.STRAIGHT_BACKWARD
                    || !mapController.canDepartForward(pose)) {
                stopDriving(m, leg, "行驶中实车轮廓与静态障碍或地图边界相交", pose);
                return;
            }
            // Fixed parking legs have their own corridor checks and must never use a prior /plan.
            if (!automatic || leg == null || m.tracking != leg || m.waitingSinceNs == 0) return;
            if (leg.stopping) return;
            double[] center = bodyToMap(pose, CHASSIS_X, CHASSIS_Y);
            if (leg.restartCenter == null) leg.restartCenter = center;
            if (leg.retry > 0 && Math.hypot(center[0] - leg.restartCenter[0], center[1] - leg.restartCenter[1])
                    >= Math.max(hw.getObstacleStopDistance(), maxPathDeviationM)) leg.madeProgress = true;
            NavigationGeometry.TrackingPath path = bridge.getTrackingPath();
            if (path == null || path.receivedNs < leg.startedNs) {
                if (leg.waitingCenter == null) leg.waitingCenter = center;
                if (leg.received || Math.hypot(center[0] - leg.waitingCenter[0], center[1] - leg.waitingCenter[1]) > 0.10) {
                    stopDriving(m, leg, "未收到本段有效规划，无法确认行驶路线", null);
                }
                return;
            }
            // Smac permits 0.50 m goal tolerance plus one 5 cm map cell.
            if (path.endpointDistance(leg.goal[0], leg.goal[1]) > 0.55) {
                stopDriving(m, leg, "当前规划终点与本段目标不一致", null);
                return;
            }
            leg.received = true;
            double deviation = path.distance(center[0], center[1]);
            if (!Double.isFinite(deviation)) stopDriving(m, leg, "无法计算路径偏差", null);
            else if (deviation > maxPathDeviationM) {
                pauseForReplan(m, leg, String.format("底盘中心偏离路线 %.2f m，超过纠偏阈值 %.2f m",
                        deviation, maxPathDeviationM));
            } else {
                if (leg.validatedPath!=path && m.passage==null && m.demo==null && !m.forwardStart && !m.zones.isEmpty()) {
                    Zone hit=NarrowPassages.match(m.zones,path.remaining(center),m.passed);
                    if (hit!=null) {
                        leg.diversion=hit;
                        pauseForReplan(m,leg,"新路线经过窄弯通行区 · "+hit.name);
                        return;
                    }
                }
                leg.validatedPath = path;
                checkDriveRequest(m, leg, pose);
                if (!leg.stopping && m.demo == null && m.parkingRoute == null) {
                    RobotHardwareService.SteeringFeedback steering = hw.latestSteeringFeedback();
                    if (leg.stalled(center, System.nanoTime(), steeringWaitS, steeringPauseMaxS, steering)) {
                        leg.cornerCandidate = true;
                        pauseForReplan(m, leg, canReplan(m, leg)
                                ? String.format("扣除 %.1f 秒实测打舵后仍未移动 0.10 m，重新规划", leg.steeringPausedNs / 1e9)
                                : "多次重规划后仍未前进");
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.error("[行驶保护] 任务 #{} 实时检查失败", m.id, ex);
            stopDriving(m, leg, "无法完成实时地图和轨迹检查", null);
        }
    }

    private void stopDriving(Mission m, TrackingLeg leg, String reason, double[] hitPose) {
        synchronized (missionLock) {
            if (isStale(m) || m.tracking != leg) return;
            preparationSequence.incrementAndGet();
            m.aborted = true;
            m.waitingSinceNs = 0;
            // Latch the existing stop before cancellation, diagnostics or any client notification.
            try { if (!hw.isEmergencyStopActive()) hw.emergencyStop(); }
            catch (RuntimeException e) { log.error("行驶保护急停异常", e); }
            try { haltParkingPath(m); }
            catch (RuntimeException e) { log.error("取消固定路径失败", e); }
            try { bridge.cancelAllNavGoals(); }
            catch (RuntimeException e) { log.error("取消导航失败", e); }
            Map<String, Object> detail = null;
            if (hitPose != null) {
                try {
                    detail = collisionData(hitPose, mapController.getGlobalFootprintPadding(), "driving");
                    reason += "，" + detail.get("sideSummary");
                } catch (RuntimeException e) { log.warn("保存行驶压线快照失败", e); }
            }
            status(m, "failed", "行驶保护已触发急停：" + reason + "。请核对车身位置、定位和地图后再启动", false, detail);
        }
    }

    private void monitorLocalization() {
        Mission m = mission;
        if (m == null || m.finished || isStale(m)) return;
        try {
            if (m.passageRunning || m.demo != null || m.parkingRoute != null) {
                try { checkDemoSafety(m); }
                catch (Aborted e) { return; }
                catch (IllegalStateException e) { failDemo(m, "演示已停止：" + e.getMessage()); return; }
            }
            if (m.poseSample == null) return;
            LocalizationRefused failure=null;
            synchronized(m) {
                ROS2BridgeService.AmclSample previous=bridge.refreshAmclSample(m.poseSample);
                for(ROS2BridgeService.AmclSample current:bridge.getAmclSamplesAfter(previous.sequence)) {
                    if(current.sequence>previous.sequence+1) {
                        failure=alignmentFailure(current,"AMCL样本历史缺失，无法检查中间定位修正");break;
                    }
                    double[] correction=NavigationGeometry.correction(previous.pose,previous.odomReference,current.pose,current.odomReference);
                    if(correction==null) {
                        if(m.unmatchedSinceMs==0)m.unmatchedSinceMs=System.currentTimeMillis();
                        if(System.currentTimeMillis()-m.unmatchedSinceMs>=1500) failure=alignmentFailure(current,"定位与里程计时间无法对齐，已停止任务");
                        break;
                    }
                    m.unmatchedSinceMs=0;
                    m.poseSample=current;
                    if(correctionTooLarge(correction)){failure=localizationJump(previous,current,correction);break;}
                    previous=current;
                }
                if (failure == null && (m.waitingSinceNs != 0 || m.passageRunning || m.demo != null || m.parkingRoute != null)
                        && System.currentTimeMillis() - previous.receivedAtMs > 4000) {
                    double[] reference = previous.odomReference;
                    double[] currentOdom = bridge.getOdomPose(1500);
                    if (reference == null || currentOdom == null
                            || Math.hypot(currentOdom[0] - reference[0], currentOdom[1] - reference[1]) > 1.2
                            || Math.abs(wrap(currentOdom[2] - reference[2])) > Math.toRadians(45)) {
                        failure = alignmentFailure(previous, "车辆已移动但地图定位未更新，停止本次任务");
                    }
                }
                if(System.currentTimeMillis()-m.lastTimingLogMs>=5000) {
                    m.lastTimingLogMs=System.currentTimeMillis();
                    log.info("[定位时间对齐] task={} checkedSequence={} timing={}",m.id,m.poseSample.sequence,bridge.localizationTiming(null));
                }
                if(failure!=null){m.aborted=true;m.waitingSinceNs=0;}
            }
            if (failure != null) {
                synchronized (missionLock) {
                    if (mission != m || m.finished) return;
                    long stopNs = System.nanoTime();
                    long stopMs = System.currentTimeMillis();
                    try { hw.emergencyStop(); }
                    finally {
                        haltParkingPath(m);
                        try {
                            if (localizationTrace != null) {
                                localizationTrace.markStop(stopNs, stopMs, m.id, failure.getMessage(), failure.data);
                                failure.data.put("localizationTrace", localizationTrace.status());
                            }
                        } catch (RuntimeException e) {
                            log.warn("无法缓存定位停车诊断", e);
                        } finally {
                            status(m, "failed", failure.getMessage(), false, failure.data);
                            bridge.cancelAllNavGoals();
                        }
                    }
                }
            }
        } catch (Exception e) { log.error("[定位监测失败] task={}", m.id, e); }
    }

    /** 车身某一侧(沿整车长度取前/中/后三处)到障碍的净空：点云与静态地图取小 */
    private double sideClearance(double[] p, boolean left) {
        double cloud = left ? guard.getLeftClearanceM() : guard.getRightClearanceM();
        double edge  = left ? FOOTPRINT_LEFT_M + 0.05 : -(FOOTPRINT_RIGHT_M + 0.05);
        double ux = -Math.sin(p[2]) * (left ? 1 : -1), uy = Math.cos(p[2]) * (left ? 1 : -1);
        double map = Double.MAX_VALUE;
        for (double bx : new double[]{FOOTPRINT_FRONT_M, (FOOTPRINT_FRONT_M + FOOTPRINT_BACK_M) / 2, FOOTPRINT_BACK_M}) {
            double[] s = bodyToMap(p, bx, edge);
            map = Math.min(map, mapController.staticMapFreeDistance(s[0], s[1], ux, uy, 3.0));
        }
        return Math.min(cloud, map);
    }

    private static String fmtClear(double v) {
        return v == Double.MAX_VALUE ? "3m 内无" : String.format("%.2fm", v);
    }

    private static double[] bodyToMap(double[] pose, double bx, double by) {
        double c = Math.cos(pose[2]), s = Math.sin(pose[2]);
        return new double[]{pose[0] + c * bx - s * by, pose[1] + s * bx + c * by};
    }

    private void checkAlive(Mission m, long t0) {
        checkAlive(m, t0, timeoutMs);
    }

    private void checkAlive(Mission m, long t0, long limitMs) {
        if (m.aborted || mission != m) throw new Aborted("任务已中止");
        if (hw.isEmergencyStopActive()) throw new IllegalStateException("急停触发");
        if (System.currentTimeMillis() - t0 > limitMs) throw new IllegalStateException("机动超时 " + limitMs + "ms");
    }

    private void sleep(Mission m, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (m.aborted || mission != m) throw new Aborted("任务已中止");
            Thread.sleep(50);
        }
    }

    private boolean isStale(Mission m) {
        return m.aborted || m.finished || mission != m;
    }

    /**
     * Nav2 失败时查一下"车现在停的地方车身(含外扩)压没压静态地图障碍"。
     * Nav2 报 `Starting point in lethal space` 时起点就规划不出来，controller 一条速度都不会发，
     * 前端只会说"0 条控制指令、查 TF"，完全看不出是车身贴着东西。这里把压到的格子推给前端画在车身上。
     * 静态地图未命中时不能归因；实时障碍、目标可达性和规划器日志仍需核对。
     */
    private void handlePlanningFailure(Mission m, String reason) {
        if (isStale(m)) return;
        try {
            status(m, "checking", reason + "，正在刷新定位并检查压线位置", true);
            sleep(m, settleMs);
            StablePose checked = awaitStablePose(m, 0);
            m.poseSample = checked.sample;
            if (isStale(m)) return;
            Map<String, Object> diagnostic = collisionData(checked.pose, mapController.getGlobalFootprintPadding(), "start");
            int body = ((Number) diagnostic.get("bodyCount")).intValue();
            int padding = ((Number) diagnostic.get("paddingCount")).intValue();
            String detail = body > 0 ? "刷新定位后，起点实车轮廓与静态地图障碍相交：" + diagnostic.get("sideSummary")
                    : padding > 0 ? "起点实车未压线，仅安全余量内有障碍：" + diagnostic.get("sideSummary")
                    : "刷新定位后，起点实车和安全余量均未压静态地图；需检查 Nav2 规划日志、实时障碍和目标可达性";
            log.info("[任务#{}] 压线诊断 | 位姿={} 实车={} 仅余量={} 外扩={}m", m.id,
                    java.util.Arrays.toString(checked.pose), body, padding, mapController.getGlobalFootprintPadding());
            status(m, "diagnostic", detail, body == 0 && padding == 0, diagnostic);
            if (body > 0) {
                status(m, "failed", reason + "；" + detail + "。本次不执行自动机动，请核对定位和地图", false, diagnostic);
            } else if (enabled && !m.forwardStart && corridorShift && !m.shiftTried) {
                runShiftRetry(m, checked.pose, reason);
            } else {
                status(m, "failed", reason + "；" + detail, false, diagnostic);
            }
        } catch (LocalizationRefused e) {
            status(m, "failed", e.getMessage(), false, e.data);
        } catch (Aborted e) {
            // A newer goal or user cancellation owns the UI and control now.
        } catch (Exception e) {
            status(m, "failed", reason + "；检查未完成: " + e.getMessage(), false);
        }
    }

    private void reportNoShift(Mission m, String message) {
        // Check the exact endpoint sent to Nav2, which may differ from the parking point when a side offset is used.
        double[] endpoint = {m.gx + m.side * Math.sin(m.gth), m.gy - m.side * Math.cos(m.gth), m.gth};
        Map<String, Object> goal = collisionData(endpoint, mapController.getGlobalFootprintPadding(),
                m.side == 0 ? "goal" : "preparation");
        String label = m.side == 0 ? "目标点" : "侧移预备位";
        if (((Number) goal.get("bodyCount")).intValue() > 0) {
            status(m, "failed", message + "；" + label + "实车轮廓与静态障碍相交：" + goal.get("sideSummary"), false, goal);
        } else if (((Number) goal.get("paddingCount")).intValue() > 0) {
            status(m, "failed", message + "；" + label + "安全余量内有静态障碍：" + goal.get("sideSummary"), false, goal);
        } else {
            status(m, "failed", message + "；" + label + "轮廓及余量未命中静态障碍，路径或控制失败原因需查 Nav2 日志", false);
        }
    }

    private Map<String, Object> collisionData(double[] p, double pad, String kind) {
        double resolution = mapController.getStaticMapResolution();
        double[][] bodyPoly = footprintPoly(p[0], p[1], p[2], 0);
        double[][] paddedPoly = footprintPoly(p[0], p[1], p[2], pad);
        List<double[]> bodyHits = mapController.staticMapOccupiedPoints(bodyPoly, 400);
        List<double[]> hits = mapController.staticMapOccupiedPoints(paddedPoly, 400);
        List<double[]> paddingHits = new java.util.ArrayList<>();
        for (double[] h : hits) if (!NavigationGeometry.cellIntersects(bodyPoly, h[0], h[1], resolution)) paddingHits.add(h);
        Map<String, Integer> sides = new java.util.LinkedHashMap<>();
        String[] edges = {"车头","左侧","车尾","右侧"};
        for (String side : edges) sides.put(side, 0);
        for (double[] h : bodyHits.isEmpty() ? paddingHits : bodyHits) {
            int nearest = 0;
            double best = Double.POSITIVE_INFINITY;
            for (int i = 0; i < bodyPoly.length; i++) {
                double[] a = bodyPoly[i], b = bodyPoly[(i+1)%bodyPoly.length];
                double dx = b[0]-a[0], dy = b[1]-a[1];
                double f = Math.max(0, Math.min(1, ((h[0]-a[0])*dx+(h[1]-a[1])*dy)/(dx*dx+dy*dy)));
                double distance = Math.hypot(h[0]-a[0]-f*dx, h[1]-a[1]-f*dy);
                if (distance < best) { best = distance; nearest = i; }
            }
            String side = edges[nearest];
            sides.put(side, sides.get(side) + 1);
        }
        StringBuilder summary = new StringBuilder();
        for (Map.Entry<String, Integer> entry : sides.entrySet()) if (entry.getValue() > 0) {
            if (summary.length() > 0) summary.append("、");
            summary.append(entry.getKey()).append(entry.getValue()).append("格");
        }
        Map<String, Object> d = new java.util.LinkedHashMap<>();
        d.put("kind", kind); d.put("x", p[0]); d.put("y", p[1]); d.put("theta", p[2]);
        d.put("padding", pad); d.put("resolution", resolution); d.put("footprint", paddedPoly); d.put("bodyFootprint", bodyPoly);
        d.put("hits", hits); d.put("bodyHits", bodyHits); d.put("paddingHits", paddingHits);
        d.put("bodyCount", bodyHits.size()); d.put("paddingCount", paddingHits.size()); d.put("sides", sides);
        d.put("sideSummary", summary.length() > 0 ? summary.toString() : "无静态地图命中");
        d.put("checkedAtMs", System.currentTimeMillis()); d.put("capped", hits.size() >= 400 || bodyHits.size() >= 400);
        return d;
    }

    private void status(Mission m, String phase, String msg, boolean ok) {
        status(m, phase, msg, ok, null);
    }

    private void status(Mission m, String phase, String msg, boolean ok, Map<String, Object> extra) {
        synchronized (missionLock) {
            if (mission != m || m.finished) return;
            if ("failed".equals(phase) || "done".equals(phase) || "canceled".equals(phase)) {
                m.finished = true; m.waitingSinceNs = 0;
            }
            if (ok) log.info("[任务#{}] {} | {}", m.id, phase, msg);
            else    log.warn("[任务#{}] {} | {}", m.id, phase, msg);
            JSONObject d = new JSONObject();
            if (extra != null) d.putAll(extra);
            d.put("missionId", m.id);
            d.put("startedAtMs", m.startedAtMs);
            d.put("goal", new double[]{m.gx, m.gy, m.gth});
            d.put("sideApproachM",m.side);
            d.put("precise",m.precise);
            if (m.demo != null) d.put("demoLeg", m.demoLeg + 1);
            if (m.parkingRoute != null) d.put("parkingTask", m.destination != null ? "demo" : m.returnOnly ? "return" : "round-trip");
            d.put("phase", phase);
            d.put("message", msg);
            d.put("ok", ok);
            if (localizationTrace != null) {
                Map<String, Object> event = new java.util.LinkedHashMap<>();
                for (String key : new String[]{"missionId", "goal", "phase", "message", "ok", "demoLeg", "parkingTask", "reasonCode"}) {
                    if (d.containsKey(key)) event.put(key, d.get(key));
                }
                localizationTrace.event("navigation-mission", event);
            }
            push.pushToAll("maneuver_status", d);
        }
    }

    private static double wrap(double a) {
        while (a >  Math.PI) a -= 2 * Math.PI;
        while (a < -Math.PI) a += 2 * Math.PI;
        return a;
    }

    private static String fmt(double v) {
        return String.format("%.2f", v);
    }
}
