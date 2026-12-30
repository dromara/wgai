package org.jeecg.modules.ros2.service;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;
import org.jeecg.modules.ros2.config.ROS2Config;
import org.jeecg.modules.ros2.config.ROS2WebSocketHandler;
import org.jeecg.modules.ros2.service.RobotHardwareService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.WebSocketClient;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
@Service
public class ROS2BridgeService {

    @Autowired
    private ROS2Config ros2Config;

    @Autowired
    private WebSocketClient webSocketClient;

    @Autowired
    private VelocityMonitorService velocityService;

    @Autowired
    private WebSocketPushService pushService;

    @Autowired
    private RobotHardwareService hardwareService; // 底盘硬件控制（手动遥控时直发）

    @Autowired
    private RotationSafetyService rotationSafetyService; // 原地旋转净空判定（点云在抽稀前喂给它）

    @Autowired
    private MappingGridService mappingGridService; // 建图占据栅格（同样吃抽稀前的全量点）

    @Autowired
    private ObstacleGuardService obstacleGuardService; // 前向走廊避障（自动导航"前面有东西就停"）

    @org.springframework.beans.factory.annotation.Value("${ros.pointcloud.preview-full-resolution:false}")
    private boolean fullResolutionPreview;

    private volatile WebSocketSession session;
    private final Gson gson = new Gson();
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);

    /** 等待 service_response 的请求，按 rosbridge id 配对 */
    private final Map<String, CompletableFuture<JsonObject>> pendingServiceCalls = new ConcurrentHashMap<>();
    private final AtomicLong serviceCallSeq = new AtomicLong();
    private volatile ParkingPathAction parkingPathAction;
    @org.springframework.beans.factory.annotation.Value("${plc.maneuver.plan-timeout-ms:22000}")
    private long previewTimeoutMs = 22000;
    @org.springframework.beans.factory.annotation.Value("${plc.maneuver.short-plan-timeout-ms:5000}")
    private long shortPreviewTimeoutMs = 5000;
    private final Nav2PreviewPlanner previewPlanner = new Nav2PreviewPlanner();
    private final java.util.concurrent.atomic.AtomicBoolean previewBusy = new java.util.concurrent.atomic.AtomicBoolean();

    boolean planningPreview() { return previewBusy.get(); }

    void reservePreview() throws IOException {
        ROS2WebSocketHandler handler = activeHandler;
        if (!isConnected() || !isNavMode()) throw new IOException("请先连接 ROS 并启动 Nav2 导航栈");
        if (hasOutstandingParkingPath() || (handler != null && handler.hasActiveNavigation())
                || !previewBusy.compareAndSet(false, true)) throw new IOException("导航或规划正在进行，请稍后再预览");
    }

    void releasePreview() { previewBusy.set(false); }

    double[][] previewReturn(double[] entry) throws IOException {
        WebSocketSession client = session;
        if (!planningPreview() || client == null || !client.isOpen()) throw new IOException("预览连接不可用");
        double[] current = getEstimatedMapPose();
        if (!isAmclAlive(60000) || current == null || !NavigationGeometry.finitePose(current)) {
            throw new IOException("当前定位或配对里程计不可用，请确认定位后再试算");
        }
        return previewBetween(current, entry, "导航路线");
    }

    private volatile Map<String,Object> latticeResult;
    double[][] previewGuide(double[] start,double[] goal) throws IOException {
        if (!isAmclAlive(60000)) throw new IOException("引导路线缺少有效定位");
        return previewBetween(start,goal,Nav2PreviewPlanner.GUIDE);
    }

    long shortPlanTimeoutMs() { return Math.min(previewTimeoutMs,shortPreviewTimeoutMs); }

    double[][] previewShortLattice(double[] start,double[] goal,String label) throws IOException {
        WebSocketSession client=session;
        if (!planningPreview() || client==null || !client.isOpen()) throw new IOException("预览连接不可用");
        // 只限制本次 ComputePathToPose。临时改共享规划时限，断线时会污染完整回库搜索。
        requirePreviewSession(client);
        return previewLattice(start,goal,label,shortPlanTimeoutMs());
    }

    Map<String,Object> lastLatticePlan() { return latticeResult; }

    double[][] previewLattice(double[] start,double[] goal,String label) throws IOException {
        return previewLattice(start,goal,label,previewTimeoutMs);
    }

    private double[][] previewLattice(double[] start,double[] goal,String label,long timeout) throws IOException {
        WebSocketSession client=session;
        if (!planningPreview() || client==null || !client.isOpen() || !isAmclAlive(60000))
            throw new IOException("State Lattice 规划连接或定位不可用");
        Map<String,Object> attempt=new java.util.LinkedHashMap<>();
        attempt.put("label",label);
        try {
            double[][] path=previewPlanner.compute(client,start,goal,label,timeout,LatticePrimitives.ID);
            requirePreviewSession(client);
            attempt.put("points",path.length);
            return path;
        } finally {
            attempt.put("time",System.currentTimeMillis());
            if (client==session) latticeResult=attempt;
        }
    }

    double[][] previewBetween(double[] start, double[] goal, String label) throws IOException {
        WebSocketSession client = session;
        if (!planningPreview() || client == null || !client.isOpen()) throw new IOException("路线试算连接不可用");
        double[][] path = previewPlanner.compute(client, start, goal, label, previewTimeoutMs);
        requirePreviewSession(client);
        return path;
    }

    List<ParkingPreview.Leg> previewRoundTrip(ParkingRouteStore.Route route, double[] destination) throws IOException {
        WebSocketSession client = session;
        if (!planningPreview() || client == null || !client.isOpen()) throw new IOException("预览连接不可用");
        double[][] out = previewPlanner.compute(client, route.entry(), destination, "去程", previewTimeoutMs);
        requirePreviewSession(client);
        double[][] back = previewPlanner.compute(client, destination, route.entry(), "返程", previewTimeoutMs);
        requirePreviewSession(client);
        return ParkingPreview.combine(route, "Nav2 全局规划", out, back);
    }

    private void requirePreviewSession(WebSocketSession client) throws IOException {
        if (client != session || !client.isOpen() || !isNavMode() ||
                (activeHandler != null && activeHandler.hasActiveNavigation())) {
            throw new IOException("规划期间 ROS 连接或导航状态变化，请重新预览");
        }
    }

    private static final class ParkingPathAction {
        final String id = "parking_path_" + java.util.UUID.randomUUID();
        final CompletableFuture<Integer> result = new CompletableFuture<>();
        final long sentMs=System.currentTimeMillis();
        long cancelledMs, terminalMs, acceptedNs;
        int terminalStatus;
        JsonObject goalId;
        boolean ambiguous;
    }

    public synchronized CompletableFuture<Integer> followParkingPath(JsonObject args) throws IOException {
        if (!isConnected() || parkingPathAction != null) throw new IOException("轨迹控制器未连接或上段未结束");
        ParkingPathAction action = new ParkingPathAction();
        parkingPathAction = action;
        JsonObject message = new JsonObject();
        message.addProperty("op", "send_action_goal");
        message.addProperty("id", action.id);
        message.addProperty("action", "/follow_path");
        message.addProperty("action_type", "nav2_msgs/action/FollowPath");
        message.add("args", args);
        try {
            session.sendMessage(new TextMessage(message.toString()));
        } catch (IOException | RuntimeException failure) {
            // 发送失败并不证明服务端没有收取消息。
            cancelParkingPath();
            throw failure;
        }
        return action.result;
    }

    public boolean hasOutstandingParkingPath() {
        return parkingPathAction != null;
    }

    public synchronized void cancelParkingPath() {
        ParkingPathAction action=parkingPathAction;
        if (action==null) return;
        sendParkingCancel(action);
        if (action.cancelledMs!=0) return;
        action.cancelledMs=System.currentTimeMillis();
        // 首次取消可能早于服务器接受目标。仅重试同一 rosbridge ID，绝不取消下一段。
        for (long delay:new long[]{400,1200}) odomWatchdog.schedule(() -> {
            synchronized (this) {
                if (parkingPathAction!=action || action.terminalMs!=0) return;
                sendParkingCancel(action);
            }
            cancelMatchedFollowPath(action);
        },delay,TimeUnit.MILLISECONDS);
    }

    // 有些 rosbridge 版本收到了取消帧但控制器仍在输出。仅按已关联的 ROS UUID 补取消。
    // 时间戳必须为零，否则还会取消该时间以前的其他目标。服务响应不作为终态。
    private void cancelMatchedFollowPath(ParkingPathAction action) {
        JsonObject info=new JsonObject(),stamp=new JsonObject(),args=new JsonObject();
        synchronized (this) {
            if (action!=parkingPathAction || action.cancelledMs==0 || action.terminalMs!=0
                    || action.ambiguous || action.goalId==null) return;
            info.add("goal_id",action.goalId);
        }
        stamp.addProperty("sec",0);
        stamp.addProperty("nanosec",0);
        info.add("stamp",stamp);
        args.add("goal_info",info);
        JsonObject reply=callService("/follow_path/_action/cancel_goal","action_msgs/srv/CancelGoal",args,500);
        log.info("固定轨迹补取消 id={} response={}",action.id,reply);
    }

    private void sendParkingCancel(ParkingPathAction action) {
        JsonObject message=new JsonObject();
        message.addProperty("op","cancel_action_goal");
        message.addProperty("id",action.id);
        message.addProperty("action","/follow_path");
        send(message.toString());
    }

    // rosbridge 的请求 ID 与 ROS 的 UUID 不同。只关联本段发出后唯一的运行中目标。
    // 仅在取消后补收终态。历史结果、空列表、并发目标、CANCELING 均不得解锁。
    synchronized void onFollowPathStatus(JsonObject update) {
        ParkingPathAction action=parkingPathAction;
        if (action==null || action.ambiguous) return;
        int terminal=0;
        boolean running=false;
        for (com.google.gson.JsonElement entry:update.getAsJsonArray("status_list")) {
            JsonObject state=entry.getAsJsonObject(), info=state.getAsJsonObject("goal_info");
            JsonObject stamp=info.getAsJsonObject("stamp"), id=info.getAsJsonObject("goal_id");
            long acceptedNs=stamp.get("sec").getAsLong()*1000000000L+stamp.get("nanosec").getAsLong();
            long accepted=acceptedNs/1000000L;
            int code=state.get("status").getAsInt();
            if (code>=1 && code<=3) {
                running=true;
                if (accepted<action.sentMs || accepted>System.currentTimeMillis()
                        || !validGoalId(id) || (action.goalId!=null &&
                        (!action.goalId.equals(id) || acceptedNs!=action.acceptedNs))) {
                    action.ambiguous=true;
                    return;
                }
                action.goalId=id;
                action.acceptedNs=acceptedNs;
            } else if (code>=4 && code<=6 && id!=null && id.equals(action.goalId) && acceptedNs==action.acceptedNs) {
                terminal=code;
            }
        }
        if (running) action.terminalMs=0;
        if (terminal!=0 && !running && action.terminalMs==0) {
            action.terminalStatus=terminal;
            action.terminalMs=System.currentTimeMillis();
            // 等待该终态以后的新 PLC 零速。收不到则保留锁，不能用固定超时冒充停稳。
            for (long delay:new long[]{250,1000,2000,4000}) odomWatchdog.schedule(() ->
                    finishCancelledPath(action),delay,TimeUnit.MILLISECONDS);
        }
    }

    private static boolean validGoalId(JsonObject id) {
        if (id==null || !id.has("uuid")) return false;
        com.google.gson.JsonElement uuid=id.get("uuid");
        if (uuid.isJsonArray()) {
            if (uuid.getAsJsonArray().size()!=16) return false;
            boolean any=false;
            for (com.google.gson.JsonElement n:uuid.getAsJsonArray()) {
                if (!n.isJsonPrimitive() || !n.getAsJsonPrimitive().isNumber()
                        || !(n.getAsDouble()>=0 && n.getAsDouble()<=255 && n.getAsDouble()==n.getAsInt())) return false;
                any |= n.getAsInt()!=0;
            }
            return any;
        }
        if (!uuid.isJsonPrimitive() || !uuid.getAsJsonPrimitive().isString()) return false;
        try {
            byte[] bytes=java.util.Base64.getDecoder().decode(uuid.getAsString());
            return bytes.length==16 && !java.util.Arrays.equals(bytes,new byte[16]);
        } catch (IllegalArgumentException invalidBase64) {
            return false;
        }
    }

    private synchronized void finishCancelledPath(ParkingPathAction action) {
        if (action!=parkingPathAction || action.ambiguous || action.cancelledMs==0 || action.terminalMs==0
                || hardwareService==null || !hardwareService.hasFreshFeedback()) return;
        RobotHardwareService.PlcStatus fb=hardwareService.readStatus();
        if (fb.getSampledAtMs()<=action.terminalMs || fb.isWalking() || fb.getFeedbackSpeed()!=0
                || fb.getFeedbackMotorRpm()!=0 || hardwareService.getLastRpm()!=0
                || hardwareService.getCurrentMode()!=RobotHardwareService.DriveMode.STOP) return;
        parkingPathAction=null;
        // 仅凭状态补收时不宣告成功。ABORTED 必须中止后续动作，不能当作主动暂停后续跑。
        action.result.complete(action.terminalStatus==6 ? 6 : 5);
        log.info("已从 FollowPath 终态和新 PLC 零速确认旧轨迹结束 {}",action.id);
    }

    void recheckParkingStop() {
        ParkingPathAction old=parkingPathAction;
        if (old!=null) finishCancelledPath(old);
    }

    private synchronized void onParkingPathResult(JsonObject message) {
        ParkingPathAction action = parkingPathAction;
        if (action == null || !message.has("id") || !action.id.equals(message.get("id").getAsString())
                || !message.has("action") || !"/follow_path".equals(message.get("action").getAsString())) return;
        int status = message.has("status") ? message.get("status").getAsInt() : 0;
        if (status<4 || status>6) {
            if (status!=0 || action.goalId!=null || action.cancelledMs!=0
                    || !message.has("result") || message.get("result").getAsBoolean()) return;
        }
        boolean ok=status==4 && message.has("result") && message.get("result").getAsBoolean();
        parkingPathAction = null;
        action.result.complete(ok ? 4 : status==5 ? 5 : 6);
    }
    private ROS2WebSocketHandler webSocketHandler;
    // ===================== /amcl_pose 订阅缓存 =====================
    /** 最新 AMCL 位姿: [x, y, theta]，null 表示尚未收到 */
    private volatile double[] lastAmclPose = null;
    /** 最新 AMCL 位姿收到的时间戳(毫秒) */
    private volatile long lastAmclPoseMs = 0L;
    private long lastAmclSequence;
    private long lastAmclRosStampNs;

    /** One atomic AMCL sample and its matching odometry reference. */
    public static final class AmclSample {
        public final long sequence, receivedAtMs, rosStampNs;
        public final double[] pose, odomReference;
        AmclSample(long sequence, long receivedAtMs, double[] pose, double[] odomReference) {
            this(sequence,receivedAtMs,0,pose,odomReference);
        }
        AmclSample(long sequence,long receivedAtMs,long rosStampNs,double[] pose,double[] odomReference) {
            this.rosStampNs=rosStampNs;
            this.sequence = sequence; this.receivedAtMs = receivedAtMs;
            this.pose = pose == null ? null : pose.clone();
            this.odomReference = odomReference == null ? null : odomReference.clone();
        }
    }

    public double[] getOdomPoseAt(long stampNs) {
        ROS2WebSocketHandler h=activeHandler;
        return h==null ? null : h.getOdomPoseAt(stampNs);
    }
    // Pending samples must survive newer AMCL messages until their ROS-time odometry arrives.
    private final java.util.ArrayDeque<AmclSample> amclHistory=new java.util.ArrayDeque<>();
    public synchronized AmclSample refreshAmclSample(AmclSample sample) {
        if(sample==null || sample.odomReference!=null || sample.rosStampNs<=0) return sample;
        return new AmclSample(sample.sequence,sample.receivedAtMs,sample.rosStampNs,sample.pose,getOdomPoseAt(sample.rosStampNs));
    }
    public synchronized AmclSample getAmclSample() {
        if (amclOdomRef==null && lastAmclRosStampNs>0) amclOdomRef=getOdomPoseAt(lastAmclRosStampNs);
        return new AmclSample(lastAmclSequence,lastAmclPoseMs,lastAmclRosStampNs,lastAmclPose,amclOdomRef);
    }
    /** Chronological observations: inspect every correction, including superseded pending samples. */
    public synchronized java.util.List<AmclSample> getAmclSamplesAfter(long sequence) {
        java.util.List<AmclSample> result=new java.util.ArrayList<>();
        if(amclHistory.isEmpty()) {
            AmclSample sample=getAmclSample();
            if(sample.sequence>sequence) result.add(sample);
        } else {
            for(AmclSample sample:amclHistory) if(sample.sequence>sequence) result.add(refreshAmclSample(sample));
        }
        return result;
    }
    public synchronized Map<String,Object> localizationTiming(AmclSample sample) {
        Map<String,Object> d=new java.util.LinkedHashMap<>();
        AmclSample latest=getAmclSample();
        if(sample==null) sample=latest;
        d.put("amclSequence",sample.sequence);d.put("amclStampNs",sample.rosStampNs);
        d.put("amclReceiptAgeMs",Math.max(0,System.currentTimeMillis()-sample.receivedAtMs));
        d.put("latestAmclSequence",latest.sequence);d.put("latestAmclStampNs",latest.rosStampNs);
        if(sample.rosStampNs>0)d.put("amclAgeAtReceiptMs",sample.receivedAtMs-sample.rosStampNs/1_000_000L);
        ROS2WebSocketHandler h=activeHandler;
        d.put("odom",h==null ? java.util.Collections.singletonMap("reason","NO_ROS_HANDLER") : h.getOdomTiming(sample.rosStampNs));
        d.put("amclHistoryCount",amclHistory.size());
        return d;
    }
    /** 最新 AMCL 位姿协方差: x方差(covariance[0]) / y方差(covariance[7]), 用于判断是否真正收敛 */
    private volatile double lastAmclCovXX = Double.MAX_VALUE;
    private volatile double lastAmclCovYY = Double.MAX_VALUE;

    /** connect() 每次重连都 new 一个 handler，这里始终指向最新那个(odom 位姿缓存在它身上) */
    private volatile ROS2WebSocketHandler activeHandler;
    private volatile java.util.function.BiPredicate<Double, Double> velocityIntercept = (v, w) -> false;

    void setVelocityIntercept(java.util.function.BiPredicate<Double, Double> intercept) {
        velocityIntercept = intercept;
    }

    public NavigationGeometry.TrackingPath getTrackingPath() {
        ROS2WebSocketHandler handler = activeHandler;
        return handler == null ? null : handler.getTrackingPath();
    }

    private final List<java.util.function.BiConsumer<Integer, Long>> navTerminalListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /** 订阅导航终态 (status 4/5/6, goal stamp 纳秒)。handler 重连换了也不用重新注册 */
    public void addNavTerminalListener(java.util.function.BiConsumer<Integer, Long> l) {
        navTerminalListeners.add(l);
    }

    private final List<Runnable> planListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile java.util.function.Consumer<String> navigationWarning;
    void setNavigationWarning(java.util.function.Consumer<String> listener) { navigationWarning = listener; }

    /** 订阅"收到一条 /plan" */
    public void addPlanListener(Runnable l) {
        planListeners.add(l);
    }

    /** 取消 Nav2 当前全部导航目标(走 rosbridge，毫秒级；不 fork ros2 CLI)。成功返回 true */
    public boolean cancelAllNavGoals() {
        com.google.gson.JsonArray uuid = new com.google.gson.JsonArray();
        for (int i = 0; i < 16; i++) uuid.add(0);
        JsonObject goalId = new JsonObject();
        goalId.add("uuid", uuid);
        JsonObject stamp = new JsonObject();
        stamp.addProperty("sec", 0);
        stamp.addProperty("nanosec", 0);
        JsonObject info = new JsonObject();
        info.add("goal_id", goalId);
        info.add("stamp", stamp);
        JsonObject args = new JsonObject();
        args.add("goal_info", info);   // 全零 uuid + 零时间戳 = 取消所有目标
        return callService("/navigate_to_pose/_action/cancel_goal", "action_msgs/srv/CancelGoal", args, 3000) != null;
    }

    private void fireNavTerminal(Integer status, Long stampNs) {
        for (java.util.function.BiConsumer<Integer, Long> l : navTerminalListeners) {
            l.accept(status, stampNs);
        }
    }

    /**
     * 最近一次 /Odometry 位姿 [x, y, theta](camera_init 系)，超过 maxAgeMs 没更新返回 null。
     * 50Hz 连续不跳变，适合做机动闭环；AMCL 只在车动过阈值才更新，原地小角度转根本不出新值。
     */
    public double[] getOdomPose(long maxAgeMs) {
        ROS2WebSocketHandler h = activeHandler;
        double[] p = h == null ? null : h.getOdomPose();
        if (p == null || System.currentTimeMillis() - (long) p[3] > maxAgeMs) return null;
        return new double[]{p[0], p[1], p[2]};
    }

    public void setWebSocketHandler(ROS2WebSocketHandler handler) {
        this.webSocketHandler = handler;
    }

    /**
     * 期望的位姿来源模式，connect() 里要重新喂给新 handler。
     * ⚠ handler 是每次(重)连都 new 的实例，它自己的 navMode 会重置回 true；
     *   而且 setWebSocketHandler 从来没人调过 → setNavMode 一直只打印"handler 还未注入,跳过"，
     *   建图时位姿源切不到 /Odometry，图标用的还是 AMCL 的 map 系坐标，
     *   和 camera_init 系的点云差多少就偏多少(2026-09-16 现场"建图时圆点位置不对")
     */
    private volatile boolean desiredNavMode = true;

    // === 加个对外的开关方法 ===
    public void setNavMode(boolean nav) {
        desiredNavMode = nav;
        ROS2WebSocketHandler h = activeHandler != null ? activeHandler : webSocketHandler;
        if (h != null) {
            h.setNavMode(nav);
        } else {
            log.warn("setNavMode({}) 时还没有连接上 rosbridge，已记下，连上后自动应用", nav);
        }
    }

    public boolean isNavMode() {
        return desiredNavMode;
    }
    @PostConstruct
    public void init() {
        if (ros2Config.isAutoConnect()) {
            connect();
        }
        odomWatchdog.scheduleWithFixedDelay(this::checkOdomAlive, 5, 2, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * 返回最新 AMCL 位姿缓存 [x, y, theta]。
     * 如果从未收到过数据，返回 null。
     * MapController 的位姿自动保存定时任务直接调此方法，无需 fork 任何进程。
     */
    public synchronized double[] getLastAmclPose() {
        return lastAmclPose == null ? null : lastAmclPose.clone();
    }

    /** 最近一次 /amcl_pose 的 ROS 时间戳对应的里程计位姿 [x,y,theta]，null = 当时没有新鲜里程计 */
    private volatile double[] amclOdomRef = null;
    private double[] displayedMapPose;
    private long displayedAmclTimeMs;
    private long displayedOdomStampNs;
    private long minimumDisplayAnchor;

    public synchronized void resetNavigationDisplayPose() {
        displayedMapPose = null;
        displayedAmclTimeMs = 0;
        displayedOdomStampNs = 0;
        minimumDisplayAnchor = lastAmclSequence + 1;
    }

    /** Read-only display stream, independent of navigation and localization-stop decisions. */
    public synchronized Map<String, Object> getNavigationDisplayPose() {
        AmclSample anchor = getAmclSample();
        if (anchor.pose == null || anchor.sequence < minimumDisplayAnchor) return null;
        OdomPoseHistory.Sample odometry = getLatestDisplayOdometry();
        long now = System.currentTimeMillis();
        double[] predicted = null;
        if (anchor.rosStampNs > 0 && odometry != null && odometry.stamp >= anchor.rosStampNs
                && odometry.stamp >= displayedOdomStampNs && now >= odometry.receivedAtMs
                && now - odometry.receivedAtMs <= 1000) {
            predicted = NavigationGeometry.predict(anchor.pose, anchor.odomReference, odometry.copyPose());
        }
        if (predicted != null) {
            displayedMapPose = predicted;
            displayedAmclTimeMs = anchor.receivedAtMs;
            displayedOdomStampNs = odometry.stamp;
        } else if (displayedMapPose == null) {
            // An initial historical pose is useful on page load. Once tracking has begun,
            // never replace the displayed position with a delayed, unpaired AMCL observation.
            displayedMapPose = anchor.pose.clone();
            displayedAmclTimeMs = anchor.receivedAtMs;
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("x", displayedMapPose[0]);
        result.put("y", displayedMapPose[1]);
        result.put("theta", displayedMapPose[2]);
        result.put("frame", "map");
        result.put("source", predicted == null ? "地图位姿待同步" : "AMCL + FAST-LIO");
        result.put("receivedAtMs", displayedAmclTimeMs);
        result.put("ageMs", Math.max(0, now - displayedAmclTimeMs));
        return result;
    }

    protected OdomPoseHistory.Sample getLatestDisplayOdometry() {
        ROS2WebSocketHandler handler = activeHandler;
        return handler == null ? null : handler.getLatestStampedOdometry();
    }

    /**
     * 当前车在 map 系的估计位姿 = 最近一次 AMCL 位姿 ⊕ 此后 fast_lio 里程计的相对位移。
     * AMCL 车静止时不发新位姿、request_nomotion_update 有时也催不出来(现场"AMCL 5s 内没有新位姿")，
     * 但 fast_lio 一直在跑，拿它把上次 AMCL 位姿推到现在，精度≈AMCL 本身 + 里程计短时漂移(厘米级)。
     * @return null = 没有 AMCL 位姿，或里程计(当时/现在)不新鲜
     */
    public synchronized double[] getEstimatedMapPose() {
        getAmclSample(); // Matching odometry can arrive after AMCL.
        return NavigationGeometry.predict(lastAmclPose, amclOdomRef, getOdomPose(1500));
    }

    /** 最近一次收到 /amcl_pose 的时刻(ms)，0 = 没收到过 */
    public long getLastAmclPoseMs() {
        return lastAmclPoseMs;
    }

    /**
     * 判断 AMCL 是否"活跃"：在 maxAgeMs 毫秒内收到过 /amcl_pose 消息。
     * 用于 isNav2Active() 判断，替代 ros2 service list shell 命令。
     *
     * @param maxAgeMs 心跳有效期，建议 60000（60秒）
     */
    public boolean isAmclAlive(long maxAgeMs) {
        return lastAmclPose != null
                && (System.currentTimeMillis() - lastAmclPoseMs) < maxAgeMs;
    }

    /**
     * 判断 AMCL 是否已真正收敛(而不是只看是否过了固定等待时间)。
     * PoseWithCovarianceStamped.pose.covariance 是 6x6 行优先展开的 36 元素数组,
     * covariance[0]=x方差, covariance[7]=y方差(行1列1, index=row*6+col=1*6+1=7)。
     *
     * @param threshold 方差阈值(单位 m²), 越小要求越严格; 现场建议 0.05
     */
    public boolean isAmclConverged(double threshold) {
        return lastAmclPose != null
                && lastAmclCovXX < threshold
                && lastAmclCovYY < threshold;
    }

    public double getLastAmclCovXX() { return lastAmclCovXX; }
    public double getLastAmclCovYY() { return lastAmclCovYY; }

    /**
     * 由 ROS2WebSocketHandler 在每次收到 /amcl_pose 消息时回调，更新本地缓存。
     * msg 是 rosbridge publish 帧里的 "msg" 字段（geometry_msgs/PoseWithCovarianceStamped）。
     */
    @Autowired
    private LocalizationTrace localizationTrace;

    public synchronized boolean updateAmclPose(JsonObject msg) {
        long receivedNs = System.nanoTime();
        long receivedMs = System.currentTimeMillis();
        try {
            JsonObject poseWithCov = msg.getAsJsonObject("pose");
            JsonObject pose        = poseWithCov.getAsJsonObject("pose");
            JsonObject position    = pose.getAsJsonObject("position");
            JsonObject orientation = pose.getAsJsonObject("orientation");

            double x     = position.get("x").getAsDouble();
            double y     = position.get("y").getAsDouble();
            double qx = orientation.has("x") ? orientation.get("x").getAsDouble() : 0;
            double qy = orientation.has("y") ? orientation.get("y").getAsDouble() : 0;
            double qz = orientation.get("z").getAsDouble(), qw = orientation.get("w").getAsDouble();
            double theta = Math.atan2(2 * (qw * qz + qx * qy), 1 - 2 * (qy * qy + qz * qz));
            if (!NavigationGeometry.finitePose(new double[]{x, y, theta})) {
                log.warn("[定位数据无效] 忽略非有限 AMCL 位姿");
                return false;
            }
            long stampNs = 0;
            String frame = null;
            if (msg.has("header") && msg.getAsJsonObject("header").has("stamp")) {
                JsonObject header = msg.getAsJsonObject("header");
                JsonObject stamp = header.getAsJsonObject("stamp");
                stampNs = stamp.get("sec").getAsLong() * 1_000_000_000L + stamp.get("nanosec").getAsLong();
                if (header.has("frame_id") && header.get("frame_id").isJsonPrimitive()) {
                    frame = header.get("frame_id").getAsString();
                }
            }
            boolean stale = stampNs > 0 && stampNs <= lastAmclRosStampNs;
            if (localizationTrace != null) {
                localizationTrace.pose("amcl", receivedNs, receivedMs, stampNs, frame, x, y, theta, !stale);
            }
            if (stale) return false;
            lastAmclRosStampNs = stampNs;
            lastAmclSequence++;
            lastAmclPose   = new double[]{x, y, theta};
            lastAmclPoseMs = System.currentTimeMillis();
            amclOdomRef    = getOdomPoseAt(stampNs);   // 按 ROS 时间戳插值；缺少匹配样本时不使用到达时刻的里程计

            amclHistory.addLast(new AmclSample(lastAmclSequence,lastAmclPoseMs,stampNs,lastAmclPose,amclOdomRef));
            while(amclHistory.size()>256) amclHistory.removeFirst();

            if (poseWithCov.has("covariance")) {
                com.google.gson.JsonArray cov = poseWithCov.getAsJsonArray("covariance");
                if (cov.size() >= 8) {
                    lastAmclCovXX = cov.get(0).getAsDouble();
                    lastAmclCovYY = cov.get(7).getAsDouble();
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("[amcl_pose缓存] 解析失败: {}", e.getMessage());
            return false;
        }
    }


    public void connect() {
        try {
            log.info("开始连接 ROS2 Bridge: {}", ros2Config.getBridgeUrl());

            ROS2WebSocketHandler handler = new ROS2WebSocketHandler(
                    velocityService,
                    pushService,
                    hardwareService,
                    rotationSafetyService,
                    mappingGridService,
                    obstacleGuardService,
                    this::onConnected,
                    this::attemptReconnect,
                    this::onServiceResponse,
                    this::updateAmclPose      // ← 新增：/amcl_pose 收到时更新本地缓存
            );
            previewPlanner.setTrace(localizationTrace);
            handler.setPlannerLog(previewPlanner::onPlannerLog);
            handler.setFollowPathStatus(msg -> { if (activeHandler==handler) onFollowPathStatus(msg); });
            handler.setNavigationWarning(line -> {
                java.util.function.Consumer<String> listener = navigationWarning;
                if (listener != null && !planningPreview()) listener.accept(line);
            });
            handler.setPreviewFilters(this::planningPreview, previewPlanner::isPreviewPlan);
            handler.setFullResolutionPreview(fullResolutionPreview);
            handler.setNavTerminalListener(this::fireNavTerminal);
            handler.setPlanListener(() -> planListeners.forEach(Runnable::run));
            handler.setVelocityIntercept((v, w) -> activeHandler != handler || velocityIntercept.test(v, w));
            handler.setLocalizationTrace(localizationTrace);
            handler.setNavigationDisplayPose(this::getNavigationDisplayPose);
            handler.setNavMode(desiredNavMode);   // 重连后把位姿来源模式重新喂给新 handler
            synchronized(this) { amclHistory.clear(); amclOdomRef=null; resetNavigationDisplayPose(); }
            activeHandler = handler;
            webSocketHandler = handler;

            URI uri = new URI(ros2Config.getBridgeUrl());
            session = webSocketClient.doHandshake(handler, new WebSocketHttpHeaders(), uri).get();

            log.info("✅ ROS2 Bridge 连接成功，Session: {}", session.getId());
            reconnectAttempts.set(0);

        } catch (Exception e) {
            log.error("连接 ROS2 Bridge 失败: {}", e.getMessage());
            attemptReconnect();
        }
    }

    private void onConnected(WebSocketSession connectedSession) {
        // ⚠ 必须无条件换成新连接。原来写的是 if (session == null)：Java 刚启动时 session 为空没问题，
        //   但 rosbridge 断开重连时 session 还是旧的已关闭连接 → 下面的订阅全发到死连接上丢了，
        //   等 connect() 里 doHandshake().get() 返回才换成新 session，订阅早错过了 →
        //   /Odometry /amcl_pose /plan 点云全收不到、isConnected() 却是 true。
        //   现场表现"重启 ROS 栈、切菜单都没用，只有重启 Java 才恢复"(2026-09-15)
        this.session = connectedSession;
        latticeResult=null;
        connectedAtMs = System.currentTimeMillis();
        subscribeToTopics();
        for (Runnable l : connectListeners) {
            try { l.run(); } catch (Exception e) { log.warn("重连回调异常: {}", e.getMessage()); }
        }
    }

    private volatile long connectedAtMs = 0L;
    private final List<Runnable> connectListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** 每次(重新)连上 rosbridge 后回调，用来重置 advertise 之类只对单个连接有效的状态 */
    public void addConnectListener(Runnable l) {
        connectListeners.add(l);
    }

    /**
     * ✅ 关键修复：订阅 fast_lio 真实发布的 topic
     *
     * fast_lio 发布：
     *   /cloud_registered  → sensor_msgs/PointCloud2  实时建图点云
     *   /Odometry          → nav_msgs/Odometry         机器人位姿
     *   /path              → nav_msgs/Path             轨迹（如果开启）
     *
     * ❌ fast_lio 不发布：/map (那是 SLAM Toolbox 的格式)
     */
    private void subscribeToTopics() {
        log.info("开始订阅话题...");

        // ================================================================
        // 订阅说明：
        //
        // 【订阅】= 接收数据（只读），用于前端显示
        // 【发布】= 发送指令（写），用于控制机器人
        //
        // ┌─────────────────────────────────────────────────────────────┐
        // │  话题           方向    作用                                  │
        // │  /cloud_registered 订阅  fast_lio点云 → 前端建图显示           │
        // │  /Odometry         订阅  fast_lio位姿 → 前端机器人图标位置      │
        // │  /amcl_pose        订阅  导航精确定位 → 前端机器人图标位置      │
        // │  /plan             订阅  Nav2规划路径 → 前端画绿色路径线        │
        // │  /cmd_vel          订阅  监控当前速度（只看，不控制）            │
        // │                                                               │
        // │  /cmd_vel          发布  ← 这才是控制车子移动的！               │
        // │                         由 publish("/cmd_vel",...) 发送        │
        // │                         D-PAD/键盘 → RobotController          │
        // │                         → publish("/cmd_vel") → 车子运动       │
        // │  /goal_pose        发布  ← 设置 Nav2 导航目标点                 │
        // │                         由 NavigationService.sendGoal() 发送   │
        // └─────────────────────────────────────────────────────────────┘
        // ================================================================

        // ① fast_lio 点云（建图实时显示）
        subscribe("/cloud_registered", "sensor_msgs/PointCloud2", 200);

        // ② fast_lio 里程计（机器人实时位姿）
        subscribe("/Odometry", "nav_msgs/Odometry", 0);

        // ③ AMCL 定位（导航时比里程计更准）
        subscribe("/amcl_pose", "geometry_msgs/PoseWithCovarianceStamped", 0);

        // ④ Nav2 规划路径（路径不显示的原因就是没订阅这个！）
        //    Nav2 把规划路径发布到 /plan，前端需要这个来画路径线
        //    注意：/path 是 fast_lio 轨迹，/plan 才是 Nav2 导航路径
        // 试算和正式路径可能相隔不足 500 ms，单次发布的正式路径不能被节流丢弃。
        subscribe("/plan", "nav_msgs/Path", 0);
        subscribe("/rosout", "rcl_interfaces/Log", 0);

        // 自动控制输入不能被页面的 200ms 节流丢掉，尤其是最后一条零速。
        subscribe("/cmd_vel", "geometry_msgs/Twist", 0);
        subscribe("/cmd_vel_smoothed", "geometry_msgs/Twist", 0);

        // ⑥ ✅ 【新增】导航动作状态（到达/失败/取消 → 前端弹提示+清路径线）
        //    Nav2 在以下情况推送：
        //      status=4 到达目标 → 前端弹"导航完成"、清除路径线
        //      status=6 导航失败 → 前端弹"导航失败"警告
        // Event stream: throttling can drop CANCELED immediately after CANCELING.
        subscribe("/follow_path/_action/status", "action_msgs/GoalStatusArray", 0);
        subscribe("/navigate_to_pose/_action/status", "action_msgs/GoalStatusArray", 0);

        log.info("✅ 话题订阅完成: /cloud_registered /Odometry /amcl_pose /plan /cmd_vel /navigate_to_pose/_action/status");
    }

    private void subscribe(String topic, String type, int throttleRate) {
        JsonObject json = new JsonObject();
        json.addProperty("op", "subscribe");
        json.addProperty("topic", topic);
        json.addProperty("type", type);
        if ("/cloud_registered".equals(topic) || "/cmd_vel".equals(topic) || "/cmd_vel_smoothed".equals(topic))
            json.addProperty("queue_length", 1);
        json.addProperty("throttle_rate", throttleRate);
        send(json.toString());
        log.info("  已订阅: {} ({}), 节流: {}ms", topic, type, throttleRate);
    }

    private void subscribe(String topic, String type) {
        subscribe(topic, type, 0);
    }

    // 停车复核时单独重绑 AMCL，不打断 /plan、动作终态和里程计。
    void refreshAmclSubscription() {
        if (!isConnected() || !isNavMode()) return;
        JsonObject off=new JsonObject();
        off.addProperty("op","unsubscribe");
        off.addProperty("topic","/amcl_pose");
        send(off.toString());
        subscribe("/amcl_pose","geometry_msgs/PoseWithCovarianceStamped",0);
    }

    void sendGoalFrame(JsonObject action) {
        WebSocketSession socket=session;
        if (socket==null || !socket.isOpen()) throw new IllegalStateException("精停目标发送前连接中断");
        try { socket.sendMessage(new TextMessage(action.toString())); }
        catch (IOException e) { throw new IllegalStateException("精停目标未确认发送",e); }
    }

    public void send(String message) {
        try {
            if (session == null || !session.isOpen()) {
                log.warn("ROS2 Bridge 未连接");
                return;
            }
            session.sendMessage(new TextMessage(message));
        } catch (Exception e) {
            log.error("发送消息失败: {}", e.getMessage());
        }
    }
    /**
     * 重新订阅 Nav2 相关 topic
     * 必须在 Nav2 完全启动后调用,否则订阅会绑到不存在的 publisher 上
     */
    public void resubscribeNav2Topics() {
        if (!isConnected()) {
            log.warn("rosbridge 未连接,无法重新订阅");
            return;
        }
        log.info("🔄 重新订阅 Nav2 相关 topic(确保绑到新启动的 publisher)...");

        // 先 unsubscribe(rosbridge 协议支持)
        for (String topic : new String[]{
                "/plan", "/amcl_pose", "/navigate_to_pose/_action/status", "/follow_path/_action/status"
        }) {
            JsonObject json = new JsonObject();
            json.addProperty("op", "unsubscribe");
            json.addProperty("topic", topic);
            send(json.toString());
        }

        // 等 rosbridge 处理完 unsubscribe 再订(50ms 在点云繁忙时不够，见 resubscribeFastLioTopics)
        try { Thread.sleep(300); } catch (InterruptedException ignored) {}

        // 再 subscribe(此时 Nav2 已起来,DDS discovery 能正确握手)
        // 试算和正式路径可能相隔不足 500 ms，单次发布的正式路径不能被节流丢弃。
        subscribe("/plan", "nav_msgs/Path", 0);
        subscribe("/amcl_pose",   "geometry_msgs/PoseWithCovarianceStamped", 0);
        subscribe("/follow_path/_action/status", "action_msgs/GoalStatusArray", 0);
        subscribe("/navigate_to_pose/_action/status",
                "action_msgs/GoalStatusArray", 0);
        log.info("✅ Nav2 topic 已重新订阅");
    }

    /**
     * 重新订阅 fast_lio 相关 topic（/cloud_registered、/Odometry）
     * 原理同 resubscribeNav2Topics：rosbridge 的订阅会绑死在当时的 publisher 上，
     * fast_lio 进程重启（stop 再 start）后是全新的 publisher，旧订阅收不到新数据，
     * 表现为"停止建图再开始建图后前端收不到点云，只有重启 Java 才恢复"。
     * MappingController 每次成功(重新)启动 fast_lio 后都要调用一次。
     */
    public void resubscribeFastLioTopics() {
        if (!isConnected()) {
            log.warn("rosbridge 未连接,无法重新订阅");
            return;
        }
        log.info("🔄 重新订阅 fast_lio 相关 topic(确保绑到新启动的 publisher)...");

        for (String topic : new String[]{"/cloud_registered", "/Odometry"}) {
            JsonObject json = new JsonObject();
            json.addProperty("op", "unsubscribe");
            json.addProperty("topic", topic);
            send(json.toString());
        }

        // ⚠ 50ms 不够：WebSocket 上正挤着大点云，rosbridge 可能在新 subscribe 之后才处理到 unsubscribe，
        //   结果把刚订上的又退掉 → Java 永久收不到 /Odometry(2026-09-15 现场"切个菜单回来里程计就没了")。
        //   另有 startOdomWatchdog() 兜底自愈
        try { Thread.sleep(300); } catch (InterruptedException ignored) {}

        subscribe("/cloud_registered", "sensor_msgs/PointCloud2", 200);
        subscribe("/Odometry", "nav_msgs/Odometry", 0);
        log.info("✅ fast_lio topic 已重新订阅");
    }

    private final java.util.concurrent.ScheduledExecutorService odomWatchdog =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "odom-watchdog");
                t.setDaemon(true);
                return t;
            });
    private volatile long lastOdomResubMs = 0L;

    /**
     * /Odometry 断流自愈：曾经收到过、现在超过 3s 没来、rosbridge 还连着 → 只补发 subscribe(不先 unsubscribe，
     * 避免再撞上面那个乱序)。rosbridge 对同一客户端同一 topic 重复 subscribe 不会重复推送。
     * 10s 内最多补一次，免得 fast_lio 真挂了时刷屏。
     */
    private void checkOdomAlive() {
        try {
            ROS2WebSocketHandler h = activeHandler;
            if (h == null || !isConnected()) return;
            double[] p = h.getOdomPose();
            long now = System.currentTimeMillis();
            if (p == null) {
                // 这个连接上一条都没收到过(重连后订阅没发出去的老症状)：连上 8s 还没有就把全部话题重订一遍
                if (now - connectedAtMs > 8000 && now - lastOdomResubMs > 10_000) {
                    lastOdomResubMs = now;
                    log.warn("[里程计看门狗] 连上 rosbridge {}ms 仍未收到任何 /Odometry，重新订阅全部话题", now - connectedAtMs);
                    subscribeToTopics();
                }
                return;
            }
            if (now - (long) p[3] > 3000 && now - lastOdomResubMs > 10_000) {
                lastOdomResubMs = now;
                log.warn("[里程计看门狗] {}ms 没收到 /Odometry，补发订阅 /Odometry /cloud_registered。"
                        + "若持续出现，在机器人上 ros2 topic hz /Odometry 确认 fast_lio 是否在跑", now - (long) p[3]);
                subscribe("/Odometry", "nav_msgs/Odometry", 0);
                subscribe("/cloud_registered", "sensor_msgs/PointCloud2", 200);
            }
        } catch (Exception e) {
            log.debug("[里程计看门狗] 异常: {}", e.getMessage());
        }
    }
    /**
     * 预先声明话题类型
     * rosbridge 在第一次 publish 时如果话题还没被其他节点广播，
     * 则不知道消息类型，报 "Cannot infer topic type" 错误。
     * 解决方法：publish 前先 advertise 一次告知类型。
     */
    public void advertise(String topic, String type) {
        JsonObject json = new JsonObject();
        json.addProperty("op",    "advertise");
        json.addProperty("topic", topic);
        json.addProperty("type",  type);
        send(json.toString());
        log.info("[RosBridge] advertise: {} ({})", topic, type);
    }

    public void publish(String topic, String type, JsonObject message) {
        JsonObject json = new JsonObject();
        json.addProperty("op", "publish");
        json.addProperty("topic", topic);
        json.addProperty("type", type);
        json.add("msg", message);
        send(json.toString());
    }

    /** Publish an initial pose on one connection and surface failures to the caller. */
    void publishInitialPoseChecked(JsonObject pose) throws java.io.IOException {
        WebSocketSession target = session;
        if (target == null || !target.isOpen()) throw new java.io.IOException("ROS bridge 未连接");
        JsonObject frame = new JsonObject();
        frame.addProperty("topic", "/initialpose");
        frame.addProperty("type", "geometry_msgs/PoseWithCovarianceStamped");
        frame.addProperty("op", "advertise");
        target.sendMessage(new TextMessage(frame.toString()));
        if (target != session || !target.isOpen()) throw new java.io.IOException("ROS bridge 已断开或正在重连");
        frame.addProperty("op", "publish");
        frame.add("msg", pose);
        target.sendMessage(new TextMessage(frame.toString()));
    }

    /**
     * 通过 rosbridge 同步调用一个 ROS2 service。
     * 复用现有长连接，不再 spawn ros2 CLI 子进程，杜绝孤儿进程与 SHM 残留。
     *
     * @return service_response 里的 values 对象；未连接/超时返回 null。
     */
    // Multi-megabyte GetCostmap responses must not queue behind /Odometry or
    // block its decoder. This connection has no subscriptions or drive callbacks.
    private final Object costmapLock=new Object();
    private WebSocketSession costmapSession,costmapOwner;
    @PreDestroy
    public void closeCostmapChannel() {
        synchronized(costmapLock) {
            try { if(costmapSession!=null) costmapSession.close(); }
            catch(IOException e) { log.debug("关闭代价地图连接失败",e); }
            costmapSession=null; costmapOwner=null;
        }
    }

    private JsonObject requestCostmap(JsonObject request,CompletableFuture<JsonObject> reply,long timeout) throws Exception {
        synchronized(costmapLock) {
            WebSocketSession owner=session;
            if(owner==null || !owner.isOpen()) return null;
            if(costmapSession==null || !costmapSession.isOpen() || costmapOwner!=owner) {
                closeCostmapChannel();
                org.springframework.web.socket.handler.TextWebSocketHandler reader=
                        new org.springframework.web.socket.handler.TextWebSocketHandler() {
                    @Override public void afterConnectionEstablished(WebSocketSession socket) {
                        socket.setTextMessageSizeLimit(64*1024*1024);
                    }
                    private final StringBuilder fragments=new StringBuilder();
                    @Override public boolean supportsPartialMessages() { return true; }
                    @Override protected void handleTextMessage(WebSocketSession socket,TextMessage frame) throws IOException {
                        if((long)fragments.length()+frame.getPayloadLength()>64L*1024*1024)
                            throw new IOException("代价地图响应过大");
                        fragments.append(frame.getPayload());
                        if(!frame.isLast()) return;
                        String payload=fragments.toString();
                        fragments.setLength(0);
                        JsonObject msg=new com.google.gson.JsonParser().parse(payload).getAsJsonObject();
                        if(!msg.has("op") || !"service_response".equals(msg.get("op").getAsString())
                                || !msg.has("id") || !msg.get("id").getAsString().startsWith("grid_")) return;
                        onServiceResponse(msg);
                    }
                };
                org.springframework.util.concurrent.ListenableFuture<WebSocketSession> connecting=
                        webSocketClient.doHandshake(reader,new WebSocketHttpHeaders(),new URI(ros2Config.getBridgeUrl()));
                try { costmapSession=connecting.get(1500,TimeUnit.MILLISECONDS); }
                catch(Exception e) { connecting.cancel(true); throw e; }
                costmapOwner=owner;
            }
            try {
                costmapSession.sendMessage(new TextMessage(request.toString()));
                JsonObject result=reply.get(timeout,TimeUnit.MILLISECONDS);
                if(session==owner && owner.isOpen() && result!=null && result.has("map")) return result;
                closeCostmapChannel();
                return null;
            } catch(Exception e) {
                closeCostmapChannel();
                throw e;
            }
        }
    }

    public JsonObject callService(String service, String type, JsonObject args, long timeoutMs) {
        if (!isConnected()) {
            log.warn("[callService] rosbridge 未连接，无法调用 {}", service);
            return null;
        }
        boolean grid="/global_costmap/get_costmap".equals(service);
        String id = (grid?"grid_":"svc_") + serviceCallSeq.incrementAndGet() + "_" + System.currentTimeMillis();
        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        pendingServiceCalls.put(id, future);

        JsonObject json = new JsonObject();
        json.addProperty("op", "call_service");
        json.addProperty("id", id);
        json.addProperty("service", service);
        if (type != null && !type.isEmpty()) json.addProperty("type", type);
        if (args != null) json.add("args", args);

        try {
            if(grid) return requestCostmap(json,future,timeoutMs);
            send(json.toString());
            log.info("[callService] -> {} id={} args={}", service, id, args);
            JsonObject values = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            log.info("[callService] <- {} id={} ok", service, id);
            return values;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (TimeoutException te) {
            log.error("[callService] ★超时 {}ms 未收到响应: {} id={}", timeoutMs, service, id);
            return null;
        } catch (Exception e) {
            log.error("[callService] 调用异常 {} id={}: {}", service, id, e.getMessage());
            return null;
        } finally {
            pendingServiceCalls.remove(id);   // 防止泄漏
        }
    }

    /** 由 ROS2WebSocketHandler 在收到 op=="service_response" 时回调 */
    public void onServiceResponse(JsonObject msg) {
        try {
            if (msg == null || !msg.has("id")) return;
            if (msg.has("op") && "action_result".equals(msg.get("op").getAsString())) {
                if (!previewPlanner.accept(msg)) onParkingPathResult(msg);
                return;
            }
            String id = msg.get("id").getAsString();
            CompletableFuture<JsonObject> future = pendingServiceCalls.get(id);
            if (future == null) {                  // 多半是已超时被移除的迟到响应
                log.warn("[callService] service_response 未匹配到 id={}", id);
                return;
            }
            // rosbridge 层 result=true 才算调用成功；真正的 srv 字段在 values 里
            boolean bridgeOk = !msg.has("result") || msg.get("result").getAsBoolean();
            if (!bridgeOk && id.startsWith("grid_")) {
                log.warn("[callService] 全局代价地图服务返回失败 id={}",id);
                future.complete(null);
                return;
            }
            if (!bridgeOk) {
                log.warn("[callService] rosbridge result=false id={} msg={}", id, msg);
                future.complete(null);
                return;
            }
            JsonObject values = (msg.has("values") && msg.get("values").isJsonObject())
                    ? msg.getAsJsonObject("values") : new JsonObject();
            future.complete(values);
        } catch (Exception e) {
            log.error("[callService] 处理 service_response 失败: {}", e.getMessage());
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean reconnectScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * 断线重连。
     * ⚠ 以前超过 maxReconnectAttempts(10 次×5s=50s)就永久放弃，ROS 栈重启慢一点 Java 就再也连不回去，
     *   只能重启 Java。现在超过次数后不放弃，改成每 30s 试一次。
     *   也不再在回调线程里 sleep + 递归 connect()(断得久了栈会越压越深)，改为调度执行，同一时刻只排一个。
     */
    private void attemptReconnect() {
        if (!reconnectScheduled.compareAndSet(false, true)) return;
        int attempts = reconnectAttempts.incrementAndGet();
        int max = ros2Config.getMaxReconnectAttempts();
        long delay = (max > 0 && attempts > max) ? 30_000L : ros2Config.getReconnectInterval();
        log.info("{}ms 后尝试重连 (第 {} 次{})", delay, attempts, (max > 0 && attempts > max) ? "，已超过快速重连次数，改为每 30s 一次" : "");
        odomWatchdog.schedule(() -> {
            reconnectScheduled.set(false);
            if (isConnected()) return;
            connect();
        }, delay, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * 手动遥控发送速度指令
     * 同时做两件事：
     *   1. 发给底盘硬件（直接生效，不经过Nav2）
     *   2. 发布 /cmd_vel 到 ROS2（供 Nav2 监控，避免状态不一致）
     *
     * 由 RobotController（D-PAD接口）调用
     */
    public void sendCmdVel(double linear, double angular) {
        // ① 直接发底盘（实时性最好，不经过 rosbridge 延迟）
        hardwareService.sendVelocity(linear, angular);

        // ② 同步发到 ROS2 /cmd_vel（让 Nav2 感知当前速度，可选）
//        JsonObject linearVec  = new JsonObject();
//        linearVec.addProperty("x", linear);
//        linearVec.addProperty("y", 0.0);
//        linearVec.addProperty("z", 0.0);
//        JsonObject angularVec = new JsonObject();
//        angularVec.addProperty("x", 0.0);
//        angularVec.addProperty("y", 0.0);
//        angularVec.addProperty("z", angular);
//        JsonObject twist = new JsonObject();
//        twist.add("linear",  linearVec);
//        twist.add("angular", angularVec);
//        publish("/cmd_vel", "geometry_msgs/Twist", twist);
    }

    public boolean isConnected() {
        return session != null && session.isOpen();
    }

    @PreDestroy
    public void disconnect() {
        try {
            if (session != null && session.isOpen()) session.close();
        } catch (Exception e) {
            log.error("关闭连接失败", e);
        }
    }
}
