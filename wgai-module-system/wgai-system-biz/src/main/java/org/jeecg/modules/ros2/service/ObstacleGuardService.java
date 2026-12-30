package org.jeecg.modules.ros2.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 前向走廊避障判定 —— 自动导航时「前面多少米有东西就停」的数据来源。
 *
 * ─── 为什么单独写一个，不复用 RotationSafetyService ─────────────────────────
 * 旋转判定那套是**按方位角分扇区的滚动窗口**，而且「车一动就 clearBins()」——
 * 因为累积出来的扇区数据在车体系下会随车移动而失效。可是自动导航时车一直在动，
 * 那套窗口在行进途中基本永远是空的，拿它做行进避障等于没有。
 *
 * 这里反过来：**逐帧算、不累积**。mid360 单帧在正前方的点是足够密的(前向不是盲区，
 * 稀疏的是侧后方)，一帧就能判出"前面这条走廊里最近的东西有多远"。
 *
 * ─── 判定几何 ─────────────────────────────────────────────────────────────
 * 点云是 camera_init 世界系，先用 /Odometry 位姿反变换回车体系(body 原点=雷达安装点)。
 * 然后分两种情况：
 *
 * ① 直行(舵角≈0)：矩形走廊
 *   纵向  bx ∈ [车头 0.5m, 车头 + range]
 *   横向以实际左右边缘为准。扩展带保留对突出物、斜墙及稀疏点的保护，
 *   只有连续、平行且不进入实际扫掠区的侧墙可排除。
 *
 * ② 打舵：以底盘中心为参考，按实测转向曲率计算车体四条边的首次相交弧长。
 *   前端内切和尾部外摆均参与判定，前方保留直线保险杠保护。
 *
 * 高度带两种情况通用：离地 [groundClearance, vehicleHeight]  ← z 离地高度 = z + 雷达安装高度
 *
 * ─── 为什么要 minPoints ───────────────────────────────────────────────────
 * 单个飞点/雨雾回波就能把最近距离拉到 0.2m，自动导航会被一路刹停。
 * 要求走廊内落在"最近那一档"的点数达到 minPoints 才算数，单点噪声直接忽略。
 *
 * ⚠ 只判定、只上报，不下发任何 PLC 指令。真正的停车在 RobotHardwareService 里做。
 */
@Slf4j
@Service
public class ObstacleGuardService {

    // ⚠ 2026-09-18 现场卷尺复测值。改这里必须同步 MapController.FP_*、RotationSafetyService.FOOTPRINT_*、
    //   前端 utreeNavigat.vue 的 robotFrontM/BackM/LeftM/RightM、
    //   机器人端 mapping.launch.py 里 livox_self_filter 的 box_* —— 五处，漏一个就前后不一致。
    /** 车体前端距雷达(body 原点)，与 MapController.FP_* / RotationSafetyService 一致 */
    public static final double FOOTPRINT_FRONT_M = 0.50;
    /** 车体左侧距雷达 */
    public static final double FOOTPRINT_LEFT_M  = 1.20;
    /** 车体右侧距雷达(正值参与计算，用到符号的地方写 -FOOTPRINT_RIGHT_M) */
    public static final double FOOTPRINT_RIGHT_M = 0.90;
    /** 车体后端距雷达(负值)，打舵扫掠判定要算整车，不能只算车头 */
    public static final double FOOTPRINT_BACK_M  = -5.00;

    // 下面这批 @Value 字段全部 volatile：AgvParamService 会在运行时(HTTP 线程)按
    // tab_ros_python.agv_param 的内容反射改写它们，而读取发生在点云回调线程。不加 volatile
    // 就可能出现"页面显示已生效、判定用的还是旧值"。加参数时记得一并加。

    /**
     * 等效轴距(m)。转弯半径 R = 等效轴距 / tan(前轮舵角)。
     * 车是**前轮转向 + 后轮辅助转向**：后轮反向打 k 倍前轮角时 R = 轴距/((1+k)·tanδ)，
     * 所以这里填的不是机械轴距，而是 轴距/(1+k)。现场标定：舵打满 45° 慢速走一圈，
     * 转弯圆心到车体中线的垂直距离就是它(tan45°=1)。
     * 同一个数还喂给 RobotHardwareService 的舵角换算、MapController 写进 Smac 的最小转弯半径。
     */
    @Value("${plc.wheel.wheelbase-m:2.1}")
    private volatile double wheelbaseM;
    @org.springframework.beans.factory.annotation.Autowired
    private SteeringCurve steeringCurve = new SteeringCurve(true, 2.071, 1.341, 1.989, 1.278);


    // body 在雷达处，+x 向前、+y 向左。车头至底盘前缘 1.90m，底盘长 2.10m，左右齐平。
    // 这是固定几何参考点。转弯曲率仍由等效轴距和舵角计算。
    public static final double CHASSIS_HALF_M = 1.05;
    public static final double TAIL_HALF_M = 0.40; // 输送机和下料口。未实测扒粮口纵深，底盘前方一律按全宽。
    public static final double CHASSIS_X = FOOTPRINT_FRONT_M - 1.90 - CHASSIS_HALF_M;
    public static final double CHASSIS_Y = (FOOTPRINT_LEFT_M - FOOTPRINT_RIGHT_M) / 2.0;

    public double planningRadiusM() {
        return Math.max(steeringCurve.radius(-45, wheelbaseM), steeringCurve.radius(45, wheelbaseM));
    }

    // Map predictions must never replace live clearance, timestamps or obstacle state.
    ObstacleGuardService predictionGuard() {
        ObstacleGuardService copy=new ObstacleGuardService();
        copy.wheelbaseM=wheelbaseM;
        copy.steeringCurve=steeringCurve;
        copy.straightAngleDeg=straightAngleDeg;
        copy.bumperGuardM=bumperGuardM;
        copy.corridorMarginM=corridorMarginM;
        copy.parallelWallSpreadM=parallelWallSpreadM;
        copy.corridorRangeM=corridorRangeM;
        copy.minPoints=minPoints;
        copy.bucketM=bucketM;
        // Synthetic cells have no elevation. They all lie inside the height band.
        copy.lidarHeightM=1;
        copy.vehicleHeightM=2;
        copy.groundClearanceM=0;
        return copy;
    }

    double predictionAngle(double curvature) { return steeringCurve.angle(curvature,wheelbaseM); }
    double corridorMargin() { return corridorMarginM; }
    double predictionBucket() { return bucketM; }
    double predictionRange() { return corridorRangeM; }

    public boolean calibratedSteering() { return steeringCurve.calibrated(); }

    public double steeringRadiusM(double signedDegrees) {
        return steeringCurve.radius(signedDegrees,wheelbaseM);
    }

    public double getWheelbaseM() { return wheelbaseM; }

    /** Signed curvature about base_link, positive left. Same calibration as the lidar arc. */
    double drivingCurvature(double steeringDeg) {
        if (!Double.isFinite(steeringDeg)) throw new IllegalArgumentException("转角无效");
        if (Math.abs(steeringDeg) < 1e-6) return 0;
        return Math.copySign(1.0 / steeringCurve.radius(steeringDeg, wheelbaseM), -steeringDeg);
    }

    double requestedCurvature(double linear, double angular) {
        return drivingCurvature(steeringCurve.angle(angular / linear, wheelbaseM));
    }

    public static final double SHOULDER_X = CHASSIS_X - CHASSIS_HALF_M;

    /** 转向中心(= Nav2 base_link 原点)在 body 系的 x */
    public double getSteerCenterX() { return CHASSIS_X; }

    /** 转向中心在 body 系的 y：车身横向中线。雷达偏右装，中线在雷达左侧 (1.2-0.9)/2 = 0.15m */
    public double getSteerCenterY() { return CHASSIS_Y; }

    /** 舵角小于该值按直行处理(矩形走廊)。太小的舵角转弯半径大到没意义，还会放大数值误差 */
    @Value("${plc.obstacle.straight-angle-deg:1.0}")
    private volatile double straightAngleDeg;

    /**
     * 保险杠兜底距离(m)。打舵时车头正前方这一段仍然按**直线矩形**判，和圆弧扫掠取最小值。
     * 圆弧几何依赖轴距/后轴位置这两个估算值，估偏了走廊会弯过头把正前方的东西漏掉 —— 这一段是
     * 不管舵角多大都不会漏的底线。设 0 关闭(不建议)。
     */
    @Value("${plc.obstacle.bumper-guard-m:2.0}")
    private volatile double bumperGuardM;

    /** 额外观察带，不改变实际车身宽度。 */
    @Value("${plc.obstacle.corridor-margin-m:0.3}")
    private volatile double corridorMarginM;

    @Value("${plc.obstacle.parallel-wall-spread-m:0.04}")
    private double parallelWallSpreadM = 0.04;

    /** 走廊往前看多远。超过这个距离的东西不参与判定(也不必要，Nav2 自己会绕) */
    @Value("${plc.obstacle.corridor-range-m:8.0}")
    private volatile double corridorRangeM;

    /** 要有多少个点落在同一距离档位才算真障碍，用来挡掉单点飞点 */
    @Value("${plc.obstacle.min-points:3}")
    private volatile int minPoints;

    /** 距离分档粒度(米)，minPoints 是在同一档里计数的 */
    @Value("${plc.obstacle.bucket-m:0.10}")
    private volatile double bucketM;

    /** 雷达安装高度(离地)，把点云 z 换算成离地高度。和 plc.rotate.lidar-height-m 是同一个物理量 */
    @Value("${plc.rotate.lidar-height-m:1.0}")
    private volatile double lidarHeightM;

    /** 车体总高，高于此高度的点撞不到车 */
    @Value("${plc.rotate.vehicle-height-m:2.3}")
    private volatile double vehicleHeightM;

    /** 地面滤除高度，低于此离地高度视为地面反射 */
    @Value("${plc.rotate.ground-clearance-m:0.10}")
    private volatile double groundClearanceM;

    /** 侧向净空只看车身两侧这么远，平移/侧移单次也不会超过这个量级 */
    private static final double SIDE_RANGE_M = 3.0;
    private volatile double lastLeftClearM  = Double.MAX_VALUE;
    private volatile double lastRightClearM = Double.MAX_VALUE;

    /** 最近一次判定结果：当前行驶方向净空(m)，Double.MAX_VALUE = 走廊内没东西 */
    private volatile double lastClearanceM = Double.MAX_VALUE;
    /** 最近一次判定时刻，用于上游判断数据是否已经过期 */
    private volatile long   lastUpdateMs   = 0L;
    /** 最近一次判定时走廊内命中的点数，排查"到底是没东西还是没数据"用 */
    // 静止且方向未确认时保留原判定，前进、倒车各自检查相应方向。
    private volatile java.util.function.BooleanSupplier forwardMotion = () -> false;
    private volatile java.util.function.BooleanSupplier reverseMotion = () -> false;
    static final class WallRelease {
        final double[] map,odom;
        final double limit;
        final double edgeStop;
        final java.util.function.BooleanSupplier active;
        final java.util.function.BiPredicate<Double,Double> wall;
        WallRelease(double[] map,double[] odom,double limit,java.util.function.BooleanSupplier active,
                    java.util.function.BiPredicate<Double,Double> wall) {
            this(map,odom,limit,active,wall,0);
        }
        WallRelease(double[] map,double[] odom,double limit,java.util.function.BooleanSupplier active,
                    java.util.function.BiPredicate<Double,Double> wall,double edgeStop) {
            this.edgeStop=edgeStop;
            this.map=map.clone();this.odom=odom.clone();this.limit=limit;this.active=active;this.wall=wall;
        }
        boolean aligned(double x,double y,double yaw) {
            double dx=x-odom[0],dy=y-odom[1],c=Math.cos(odom[2]),s=Math.sin(odom[2]);
            double back=-dx*c-dy*s;
            return back>=-.005 && back<=limit+.02 && Math.abs(-dx*s+dy*c)<=.02 &&
                    Math.cos(yaw-odom[2])>=Math.cos(Math.toRadians(.5)) && active.getAsBoolean();
        }
        boolean matches(double px,double py) {
            double angle=map[2]-odom[2],dx=px-odom[0],dy=py-odom[1];
            return wall.test(map[0]+dx*Math.cos(angle)-dy*Math.sin(angle),
                    map[1]+dx*Math.sin(angle)+dy*Math.cos(angle));
        }
    }
    private volatile WallRelease release,lastRelease;
    void setWallRelease(WallRelease value) { release=value; }
    boolean ownsRelease(WallRelease value) { return release==value; }
    boolean hasReleaseFrame(WallRelease value) { return lastRelease==value; }
    private volatile int lastDirection;
    void setReverseMotion(java.util.function.BooleanSupplier motion) { reverseMotion = motion; }
    boolean isReverseFrame() { return lastDirection < 0; }

    void setForwardMotion(java.util.function.BooleanSupplier motion) { forwardMotion = motion; }
    boolean isForwardFrame() { return lastDirection > 0; }

    private volatile String lastHitDirection = "";

    public String getHitDirection() { return lastHitDirection; }

    // 以实际车体为准，在右转镜像前分类。同一档可能同时命中多个区域。
    static int directionBit(double x, double y) {
        int row = x >= FOOTPRINT_FRONT_M ? 0 : x <= FOOTPRINT_BACK_M ? 6 : 3;
        return 1 << (row + (y > CHASSIS_Y + 0.35 ? 0 : y < CHASSIS_Y - 0.35 ? 2 : 1));
    }

    private static final String[] REGIONS = {"左前方","正前方","右前方","左侧","车身中部","右侧","左后方","正后方","右后方"};

    private static String describeDirections(int mask) {
        java.util.StringJoiner names = new java.util.StringJoiner("、");
        for (int i = 0; i < REGIONS.length; i++) if ((mask & (1 << i)) != 0) names.add(REGIONS[i]);
        return names.toString();
    }

    private volatile int    lastHitPoints  = 0;
    /** 最近一次判定用的舵角，排查"为什么走廊是弯的/是直的" */
    private volatile double lastSteerAngleDeg = 0;
    /** 最近一次判定的转弯半径，Double.MAX_VALUE = 按直行算的 */
    private volatile double lastTurnRadiusM   = Double.MAX_VALUE;

    /**
     * 用一帧**全量**点云(抽稀前)刷新行驶方向净空。
     *
     * @param raw         PointCloud2 原始字节
     * @param pointStep   每点字节数
     * @param totalPoints 点数
     * @param xOff/yOff/zOff 各字段字节偏移
     * @param poseX/poseY/poseTheta 车体在 camera_init 系的位姿
     * @param steerAngleDeg 当前舵角(VW1006 实际下发值，负=左 正=右)。0 按直行走矩形走廊，
     *                      否则按转弯圆弧扫掠判定
     * @return 行驶方向可行驶距离(m)，打舵时是弧长；无障碍时返回 Double.MAX_VALUE
     */
    public double updateFromCloud(byte[] raw, int pointStep, int totalPoints,
                                  int xOff, int yOff, int zOff,
                                  double poseX, double poseY, double poseTheta,
                                  double steerAngleDeg) {
        return updateFromCloud(raw,pointStep,totalPoints,xOff,yOff,zOff,poseX,poseY,poseTheta,steerAngleDeg,null);
    }

    /** Optional trace only. Keep one original point from the winning bin after wall exclusion. */
    public double updateFromCloud(byte[] raw,int pointStep,int totalPoints,int xOff,int yOff,int zOff,
                                  double poseX,double poseY,double poseTheta,double steerAngleDeg,
                                  Map<String,Object> trace) {
        return updateFromCloud(raw,pointStep,totalPoints,xOff,yOff,zOff,poseX,poseY,poseTheta,steerAngleDeg,trace,false);
    }

    double updateFromCloud(byte[] raw,int pointStep,int totalPoints,int xOff,int yOff,int zOff,
                           double poseX,double poseY,double poseTheta,double steerAngleDeg,
                           Map<String,Object> trace,boolean verifiedDeparture) {
        // 点云 z 在 camera_init 系(原点=雷达开机位置)，离地高度 = z + 雷达安装高度
        double zMin = -lidarHeightM + groundClearanceM;
        double zMax = -lidarHeightM + vehicleHeightM;

        double cos = Math.cos(poseTheta);
        double sin = Math.sin(poseTheta);

        final boolean reverse = reverseMotion.getAsBoolean();
        WallRelease requested=release;
        WallRelease live=requested!=null && reverse && steerAngleDeg==0 &&
                requested.aligned(poseX,poseY,poseTheta)?requested:null;
        int recedingPoints=0,validPoints=0;
        boolean edge=live!=null && live.edgeStop>0;
        int matchedFront=0;
        boolean unsafeEdge=false;
        int[] rear=edge?new int[3]:null;
        final boolean forward = !reverse && forwardMotion.getAsBoolean();
        final double range = corridorRangeM, margin = corridorMarginM;
        final double bucket = Math.max(0.01, bucketM);
        final int minimum = Math.max(1, minPoints);
        boolean arc = Math.abs(steerAngleDeg) >= straightAngleDeg && Math.abs(steerAngleDeg) > 1e-6;
        boolean mirror = steerAngleDeg > 0;
        double left = mirror ? FOOTPRINT_RIGHT_M : FOOTPRINT_LEFT_M;
        double right = -(mirror ? FOOTPRINT_LEFT_M : FOOTPRINT_RIGHT_M);
        // 小舵角仍检查实车弧线，额外保留直行走廊。右转先镜像成左转。
        double curvature = Math.abs(drivingCurvature(steerAngleDeg));
        double turnR = curvature > 1e-8 ? 1 / curvature : Double.MAX_VALUE;
        double cy = turnR + (mirror ? -CHASSIS_Y : CHASSIS_Y);
        double straightRange = arc ? Math.min(range, bumperGuardM) : range;
        WallProfile leftWall = new WallProfile(range), rightWall = new WallProfile(range);

        // 按距离分档计数：档号 = floor(净空 / bucketM)。只需要最近的那几档，用稀疏计数即可
        final int buckets = (int) Math.ceil(range / bucket) + 1;
        int[] hist = new int[buckets], directions = new int[buckets];
        int[] witness = trace==null ? null : new int[buckets];

        // 左右侧向净空(平移对位/窄通道侧移用)：车身纵向范围内，离左/右侧边多远有东西。同样分档 + minPoints 去飞点
        final int sideBuckets = (int) Math.ceil(SIDE_RANGE_M / Math.max(0.01, bucketM)) + 1;
        int[] leftHist  = new int[sideBuckets];
        int[] rightHist = new int[sideBuckets];

        for (int i = 0; i < totalPoints; i++) {
            int base = i * pointStep;
            if (base + pointStep > raw.length) break;

            // 先判高度，band 外的点直接跳过，省两次 float 解析
            float pz = readFloat(raw, base + zOff);
            if (Float.isNaN(pz) || Float.isInfinite(pz)) continue;
            if (pz < zMin || pz > zMax) continue;

            float px = readFloat(raw, base + xOff);
            float py = readFloat(raw, base + yOff);
            if (Float.isNaN(px) || Float.isInfinite(px)
                    || Float.isNaN(py) || Float.isInfinite(py)) continue;

            validPoints++;
            // camera_init 世界系 → 车体系(逆旋转)
            double dx = px - poseX;
            double dy = py - poseY;
            double bx =  dx * cos + dy * sin;
            double by = -dx * sin + dy * cos;

            if (bx >= FOOTPRINT_BACK_M && bx <= FOOTPRINT_FRONT_M) {
                double half = bx < SHOULDER_X ? TAIL_HALF_M : CHASSIS_HALF_M;
                double side = Math.abs(by - CHASSIS_Y) - half;
                if (side >= 0 && side <= SIDE_RANGE_M) {
                    int sb = (int) (side / bucketM);
                    if (sb < sideBuckets) {
                        if (by > CHASSIS_Y) leftHist[sb]++; else rightHist[sb]++;
                    }
                }
            }

            int direction = directionBit(bx, by);
            if (mirror) by = -by;
            double gap = Math.max(by - left, right - by);
            // 后退时窄尾和底盘后沿都是迎障面。两侧凹口不能当作自身回波丢掉。
            double inset = CHASSIS_HALF_M - TAIL_HALF_M;
            double sideGap = bx < SHOULDER_X ? gap + inset : gap;
            double ahead = bx - FOOTPRINT_FRONT_M;
            // Only the verified straight departure can discount a mapped front wall.
            boolean receding=reverse && steerAngleDeg==0 && ahead>.05 && bx>FOOTPRINT_FRONT_M &&
                    (verifiedDeparture || live!=null && gap<=margin && ahead<=straightRange && live.matches(px,py));
            if(edge && gap<=margin) {
                // A new point in the stop band must not hide behind a mapped return.
                double initial=(px-live.odom[0])*Math.cos(live.odom[2])+(py-live.odom[1])*Math.sin(live.odom[2]);
                double front=initial-FOOTPRINT_FRONT_M;
                if(bx>=FOOTPRINT_FRONT_M && front<live.edgeStop) {
                    if(!receding || front<=.05) unsafeEdge=true;
                    else matchedFront++;
                } else if(bx<=FOOTPRINT_BACK_M) {
                    double behind=FOOTPRINT_BACK_M-initial;
                    if(behind<=live.limit+live.edgeStop) unsafeEdge=true;
                    else if(gap<=0 && behind<=range) rear[by<CHASSIS_Y-.35?0:by>CHASSIS_Y+.35?2:1]++;
                }
            }
            if(receding) recedingPoints++;
            boolean bumper = !receding && ahead >= 0 && ahead <= straightRange;
            if (bx < FOOTPRINT_FRONT_M && bx > FOOTPRINT_BACK_M &&
                    (gap + inset < 0 || (bx > SHOULDER_X && gap < 0))) continue;
            double hit = bumper && gap <= 0 ? ahead : Double.POSITIVE_INFINITY;
            double extra = bumper && gap <= margin ? ahead : Double.POSITIVE_INFINITY;
            if (reverse && bx <= SHOULDER_X) {
                double shoulder = SHOULDER_X - bx;
                double tail = FOOTPRINT_BACK_M - bx;
                if (gap<=0 && shoulder<=straightRange) hit=shoulder;
                if (gap<=margin && shoulder<=straightRange) extra=shoulder;
                if (tail>=0 && tail<=straightRange) {
                    if (gap+inset<=0) hit=tail;
                    if (gap+inset<=margin) extra=tail;
                }
            }
            if (turnR != Double.MAX_VALUE) {
                hit = Math.min(hit, arcTravelToHit(bx, by, cy, turnR, left, right, reverse, false));
            }
            int bodyBin = hit <= range ? (int) (hit / bucket) : -1;
            if (bodyBin >= 0 && bodyBin < buckets) { if(witness!=null) witness[bodyBin]=i+1; hist[bodyBin]++; directions[bodyBin] |= direction; }

            if (margin <= 0) continue;
            // 只有原本在车身侧边外的点有资格作为平行墙。实车碰撞档始终保留。
            WallProfile wall = by > left ? leftWall : rightWall;
            int cell = gap > 0 && gap <= margin ? wall.observe(reverse ? FOOTPRINT_FRONT_M + FOOTPRINT_BACK_M - bx : bx, gap) : -1;
            if (turnR != Double.MAX_VALUE) {
                extra = Math.min(extra, arcTravelToHit(bx, by, cy, turnR, left + margin, right - margin,
                        reverse, sideGap > 0 && sideGap <= margin && (reverse
                                ? bx <= FOOTPRINT_FRONT_M && bx > CHASSIS_X
                                : forward && bx >= FOOTPRINT_BACK_M && bx < CHASSIS_X)));
            }
            if (extra >= hit || extra > range) continue;
            int bin = (int) (extra / bucket);
            if (bin == bodyBin || bin >= buckets) continue;
            if (cell < 0) { if(witness!=null && witness[bin]<=0) witness[bin]=-i-1; hist[bin]++; directions[bin] |= direction; }
            else wall.defer(cell, bin, buckets, direction, witness==null?0:i+1);
        }

        int excluded = leftWall.merge(hist, directions, minimum, parallelWallSpreadM,witness)
                + rightWall.merge(hist, directions, minimum, parallelWallSpreadM,witness);
        lastParallelBins = excluded;
        double clearance = Double.MAX_VALUE;
        int hitPoints = 0, hitMask = 0;
        for (int b = 0; b < buckets; b++) {
            if (hist[b] >= minimum) {
                clearance = b * bucket;
                hitPoints = hist[b];
                hitMask = directions[b];
                if(witness!=null && witness[b]!=0) {
                    int offset=(Math.abs(witness[b])-1)*pointStep;
                    trace.put("hitXYZ",new double[]{readFloat(raw,offset+xOff),readFloat(raw,offset+yOff),readFloat(raw,offset+zOff)});
                    trace.put("hitBand",witness[b]>0?"body":"margin");
                }
                break;
            }
        }

        lastLeftClearM  = firstHit(leftHist);
        lastRightClearM = firstHit(rightHist);

        if(requested!=null && (live==null || release!=requested || !live.active.getAsBoolean()
                || (edge && (unsafeEdge || matchedFront<minimum || rear[0]<minimum || rear[1]<minimum || rear[2]<minimum))
                || validPoints<minimum || (long)pointStep*totalPoints>raw.length)) {
            clearance=0;
            live=null;
        }
        if(live!=null && (lastLeftClearM<margin || lastRightClearM<margin)) {
            clearance=0;
            lastHitDirection=lastLeftClearM<margin?"左侧":"右侧";
        }
        if(trace!=null && requested!=null) {
            trace.put("wallRelease",live!=null);
            trace.put("recedingWallPoints",recedingPoints);
        }
        lastClearanceM   = clearance;
        lastHitPoints    = hitPoints;
        if(live==null || !(lastLeftClearM<margin || lastRightClearM<margin)) lastHitDirection = describeDirections(hitMask);
        lastSteerAngleDeg = steerAngleDeg;
        lastTurnRadiusM  = arc ? turnR : Double.MAX_VALUE;
        lastUpdateMs     = System.currentTimeMillis();
        lastDirection = reverse ? -1 : forward ? 1 : 0;
        lastRelease=live;
        return clearance;
    }

    private volatile int lastParallelBins;

    /** 单帧按车身纵向分格，左右两侧独立。六个连续 20 cm 格覆盖至少 1 m。
     * 每格都须有足够的回波，整段的横向极差也必须小于容差。
     * 遇到断点、柱子或向内突出时，不沿用前一帧或另一侧的墙面判断。 */
    private static final class WallProfile {
        private static final double CELL = 0.20;
        private static final int WINDOW = 6;
        final double[] near, far;
        final int[] count;
        final int[][] deferred, regions;
        int[][] points;

        WallProfile(double range) {
            int n = (int) Math.ceil((FOOTPRINT_FRONT_M - FOOTPRINT_BACK_M + range) / CELL) + 1;
            near = new double[n];
            far = new double[n];
            count = new int[n];
            deferred = new int[n][];
            regions = new int[n][];
        }

        int observe(double x, double gap) {
            if (x < FOOTPRINT_BACK_M) return -1;
            int i = (int) ((x - FOOTPRINT_BACK_M) / CELL);
            if (i >= count.length) return -1;
            if (count[i]++ == 0 || gap < near[i]) near[i] = gap;
            far[i] = Math.max(far[i], gap);
            return i;
        }

        void defer(int i, int bin, int bins, int direction,int point) {
            if(point!=0) {
                if(points==null) points=new int[count.length][];
                if(points[i]==null) points[i]=new int[bins];
                points[i][bin]=point;
            }
            if (regions[i] == null) regions[i] = new int[bins];
            regions[i][bin] |= direction;
            if (deferred[i] == null) deferred[i] = new int[bins];
            deferred[i][bin]++;
        }

        int merge(int[] hist, int[] directions, int minimum, double tolerance,int[] witness) {
            boolean[] parallel = new boolean[count.length];
            for (int start = 0; start + WINDOW <= count.length; start++) {
                double min = Double.POSITIVE_INFINITY, max = 0;
                for (int i = start; i < start + WINDOW; i++) {
                    if (count[i] < minimum) { min = 0; break; }
                    min = Math.min(min, near[i]);
                    max = Math.max(max, far[i]);
                }
                // 不确定度内可能擦车时保留余量。零容差关闭墙面豁免。
                if (tolerance > 0 && min > tolerance && max - min <= tolerance) {
                    java.util.Arrays.fill(parallel, start, start + WINDOW, true);
                }
            }
            int excluded = 0;
            for (int i = 0; i < count.length; i++) {
                if (deferred[i] == null) continue;
                if (parallel[i]) { excluded++; continue; }
                for (int b = 0; b < hist.length; b++) {
                    if(witness!=null && witness[b]==0 && points!=null && points[i]!=null) witness[b]=-points[i][b];
                    hist[b] += deferred[i][b];
                    directions[b] |= regions[i][b];
                }
            }
            return excluded;
        }
    }

    /** 镜像后前进时障碍相对车体顺时针转动，倒车时逆时针。求轨迹圆与四条有限边的全部交点，
     * 取最先遇到的交点。只取 X 正向的交点会漏掉转弯时车尾向外扫到的点。 */
    private static double arcTravelToHit(double x, double y, double cy, double radius,
                                         double left, double right, boolean reverse, boolean leavingTrailingMargin) {
        double inset = CHASSIS_HALF_M - TAIL_HALF_M;
        // 雷达纵向坐标已经相对传感器。只镜像 Y，宽段和尾段分别求最早接触。
        return Math.min(arcBox(x,y,cy,radius,FOOTPRINT_FRONT_M,SHOULDER_X,left,right,reverse,leavingTrailingMargin),
                arcBox(x,y,cy,radius,SHOULDER_X,FOOTPRINT_BACK_M,left-inset,right+inset,reverse,leavingTrailingMargin));
    }

    private static double arcBox(double x,double y,double cy,double radius,double xmax,double xmin,
                                 double left,double right,boolean reverse,boolean leavingTrailingMargin) {
        double px = x - CHASSIS_X, py = y - cy;
        double front = xmax - CHASSIS_X, rear = xmin - CHASSIS_X;
        double top = left - cy, bottom = right - cy;
        double rr = px * px + py * py;
        double closest = Math.max(0, Math.max(bottom, -top));
        double outer = Math.max(top * top, bottom * bottom) + Math.max(front * front, rear * rear);
        if (rr < closest * closest || rr > outer) return Double.POSITIVE_INFINITY;
        double best = Double.POSITIVE_INFINITY;
        for (int i = 0; i < 4; i++) {
            boolean vertical = i < 2;
            double a = i == 0 ? front : i == 1 ? rear : i == 2 ? top : bottom;
            double square = rr - a * a;
            if (square < 0) continue;
            double root = Math.sqrt(square);
            for (int sign = -1; sign <= 1; sign += 2) {
                double b = sign * root;
                if (vertical ? (b < bottom || b > top) : (b < rear || b > front)) continue;
                double qx = vertical ? a : b, qy = vertical ? b : a;
                // Relative velocity is (qy,-qx) forward and (-qy,qx) in reverse.
                // Ignore only outward crossings of the trailing margin, never body contacts.
                if (leavingTrailingMargin && (reverse
                        ? (i == 0 && qy < -1e-8) || (i == 2 && qx > 1e-8)
                        : (i == 1 && qy < -1e-8) || (i == 2 && qx < -1e-8))) continue;
                double cross = qx * py - qy * px;
                double angle = Math.atan2(reverse ? -cross : cross, qx * px + qy * py);
                if (angle >= 0) best = Math.min(best, angle * radius);
            }
        }
        return best;
    }

    private double firstHit(int[] h) {
        for (int b = 0; b < h.length; b++) {
            if (h[b] >= minPoints) return b * bucketM;
        }
        return Double.MAX_VALUE;
    }

    /** 车头前方最近障碍距离(m)。Double.MAX_VALUE = 走廊内无障碍 */
    public double getClearanceM() { return lastClearanceM; }

    /**
     * 车身左侧边往外最近障碍(m)，Double.MAX_VALUE = SIDE_RANGE_M 内没看到。
     * ⚠ "没看到"≠"没有"：雷达在车头，车身后段两侧大半被车体自己挡住，这个数只能证明**看得见的那段**是空的。
     *   平移前必须再叠加静态地图校验(ManeuverService)。
     */
    public double getLeftClearanceM()  { return lastLeftClearM; }
    public double getRightClearanceM() { return lastRightClearM; }

    /** 距上次判定的毫秒数；-1 表示从未判定过 */
    long getLastUpdateMs() { return lastUpdateMs; }

    public long getAgeMs() {
        return lastUpdateMs == 0L ? -1L : System.currentTimeMillis() - lastUpdateMs;
    }

    /** 判定参数 + 最近一次结果，供前端配置面板回显 */
    public Map<String, Object> info() {
        Map<String, Object> m = new LinkedHashMap<>();
        double c = lastClearanceM;
        m.put("reverseFrame", isReverseFrame());
        m.put("clearanceM",      c == Double.MAX_VALUE ? null : Math.round(c * 100.0) / 100.0);
        m.put("direction", lastHitDirection);
        m.put("hitPoints",       lastHitPoints);
        m.put("ageMs",           getAgeMs());
        m.put("corridorMarginM", corridorMarginM);
        m.put("parallelWallBins", lastParallelBins);
        m.put("parallelWallSpreadM", parallelWallSpreadM);
        m.put("corridorRangeM",  corridorRangeM);
        m.put("corridorWidthM",  FOOTPRINT_LEFT_M + FOOTPRINT_RIGHT_M + corridorMarginM * 2);
        m.put("steerAngleDeg",   lastSteerAngleDeg);
        m.put("turnRadiusM",     lastTurnRadiusM == Double.MAX_VALUE ? null
                                 : Math.round(lastTurnRadiusM * 100.0) / 100.0);
        m.put("mode",            lastTurnRadiusM == Double.MAX_VALUE ? "直行(矩形走廊)" : "打舵(圆弧扫掠)");
        m.put("wheelbaseM",      wheelbaseM);
        m.put("minPoints",       minPoints);
        m.put("bucketM",         bucketM);
        m.put("heightBandM",     new double[]{groundClearanceM, vehicleHeightM});
        return m;
    }

    private static float readFloat(byte[] data, int offset) {
        return ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getFloat();
    }
}
