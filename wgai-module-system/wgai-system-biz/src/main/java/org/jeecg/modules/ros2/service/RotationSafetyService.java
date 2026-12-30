package org.jeecg.modules.ros2.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 原地旋转安全判定。
 *
 * ─── 为什么需要它 ─────────────────────────────────────────────────────────
 * 扒粮机支持原地旋转(VW1002=1, V1001.5=左转 / V1001.6=右转)，但车体是
 * 5.5m × 2.1m 的大家伙，原地转一圈扫出来的是一个**圆**，这个圆比车身本身大得多。
 * 整圈演示用扫转圆。确定方向与角度后，检查车身在剩余转角内扫过的区域，
 * 同时检查整周数据质量与四个角点经过方向的点云覆盖。
 *
 * ─── 扫转半径怎么算 ───────────────────────────────────────────────────────
 * footprint 以雷达安装点(= body 系原点, fast_lio 惯例)为原点:
 *   前端 +0.50m / 后端 -5.00m / 左 +1.20m / 右 -0.90m（与导航规划和车身避障共用）
 * 旋转中心与 Nav2 base_link 共用底盘中心。扫转半径取四角距该中心的最大值。
 *
 * ─── 数据来源与关键约束 ───────────────────────────────────────────────────
 * 用 /cloud_registered(fast_lio 配准点云，坐标在 camera_init 世界系)，配合
 * /Odometry 的当前位姿反变换回车体系。有三点必须注意:
 *
 *  1) **必须用全量点，不能用抽稀后的点**。ROS2WebSocketHandler 里推给前端的点云
 *     是按 MAX_POINTS_TO_PUSH 抽稀过的，一根立柱/一个人完全可能整个落在采样间隔里
 *     被漏掉。安全判定在抽稀之前对全量点跑。
 *
 *  2) **mid360 单帧覆盖不全**。非重复扫描的雷达单帧在 360° 上是稀疏的，要累积若干帧
 *     才铺得满。所以这里维护一个按方位角分扇区(1°/扇区)的滚动窗口，取每个扇区在窗口
 *     期内的最近距离。
 *
 *  3) **车一动，之前累积的扇区数据在车体系下就失效了**，必须清空重新累积。
 *
 * ─── 失效安全(fail-safe) ─────────────────────────────────────────────────
 * 扇区没有数据 = "不知道那边有没有东西"，绝不等于"那边是安全的"。
 * 因此覆盖率不足时一律返回不允许旋转，而不是默认放行。
 */
@Slf4j
@Service
public class RotationSafetyService {

    /** 方位角扇区数，1°/扇区 */
    private static final int BIN_COUNT = 360;

    // ======================== 配置项 ========================

    // 下面这批 @Value 字段全部 volatile：AgvParamService 会在运行时(HTTP 线程)按
    // tab_ros_python.agv_param 的内容反射改写它们，而读取发生在点云回调线程。不加 volatile
    // 就可能出现"页面显示已生效、判定用的还是旧值"。加参数时记得一并加。

    /** 扫转圆外再留的安全余量 */
    @Value("${plc.rotate.safety-margin-m:0.5}")
    private volatile double safetyMarginM;

    /** 雷达安装高度(离地)。用于把点云 z 换算成"离地高度"，判断障碍物是否在车身高度带内 */
    @Value("${plc.rotate.lidar-height-m:2.0}")
    private volatile double lidarHeightM;

    /** 车体总高。高于此高度的点撞不到车，忽略 */
    @Value("${plc.rotate.vehicle-height-m:2.3}")
    private volatile double vehicleHeightM;

    /** 地面滤除高度。低于此离地高度的点视为地面反射，忽略 */
    @Value("${plc.rotate.ground-clearance-m:0.10}")
    private volatile double groundClearanceM;

    /** 扇区数据有效期(滚动窗口)，超期视为无数据 */
    @Value("${plc.rotate.cloud-window-ms:1000}")
    private volatile long cloudWindowMs;

    /** 最低方位角覆盖率，低于此值判定为"数据不足"，禁止旋转 */
    @Value("${plc.rotate.min-coverage:0.80}")
    private volatile double minCoverage;

    /** 判定车体是否静止的位移阈值，超过则清空已累积扇区 */
    @Value("${plc.rotate.stationary-tolerance-m:0.20}")
    private volatile double stationaryToleranceM;

    /** 判定车体是否静止的转角阈值(rad)，超过则清空已累积扇区 */
    @Value("${plc.rotate.stationary-tolerance-rad:0.10}")
    private volatile double stationaryToleranceRad;

    // ======================== 扇区滚动窗口 ========================

    /** 每个方位角扇区在窗口期内观测到的最近障碍物距离(到旋转中心) */
    private final double[] binMinDist = new double[BIN_COUNT];
    /** 每个扇区最后一次更新时间，用于超期判定 */
    private final long[]   binStamp   = new long[BIN_COUNT];
    // Keep a second polar window in the odometry frame. Body-frame bins from
    // different headings cannot be compared against a partial turn.
    private final double[] worldMin = new double[BIN_COUNT];
    private final long[] worldStamp = new long[BIN_COUNT];
    private double originX,originY,centerDrift;
    private boolean anchored;

    double turnMargin() { return safetyMarginM; }

    private double  lastPoseX;
    private double  lastPoseY;
    private double  lastPoseTheta;
    private boolean hasLastPose = false;

    /** 最近一次收到点云的时间，用于判断数据链路是否还活着 */
    private volatile long lastCloudMs = 0L;

    // ======================== 几何 ========================

    /** 原地旋转扫出的圆半径(车体最远角点到旋转中心的距离) */
    public double getSweptRadiusM() {
        double halfWidth = (ObstacleGuardService.FOOTPRINT_LEFT_M + ObstacleGuardService.FOOTPRINT_RIGHT_M) / 2;
        double front = ObstacleGuardService.FOOTPRINT_FRONT_M - ObstacleGuardService.CHASSIS_X;
        double rear = ObstacleGuardService.CHASSIS_X - ObstacleGuardService.FOOTPRINT_BACK_M;
        return Math.hypot(Math.max(front, rear), halfWidth);
    }

    public double getCenterOffsetM() { return -ObstacleGuardService.CHASSIS_X; }
    public double getCenterLeftM() { return ObstacleGuardService.CHASSIS_Y; }

    public double getRequiredRadiusM() {
        return getSweptRadiusM() + safetyMarginM;
    }

    // ======================== 点云接入 ========================

    /**
     * 用一帧原始点云更新扇区窗口。必须传**全量**点(抽稀前)。
     *
     * @param raw         PointCloud2 原始字节
     * @param pointStep   每点字节数
     * @param totalPoints 点数
     * @param xOff        x 字段字节偏移
     * @param yOff        y 字段字节偏移
     * @param zOff        z 字段字节偏移
     * @param poseX       车体在 camera_init 系的 x
     * @param poseY       车体在 camera_init 系的 y
     * @param poseTheta   车体在 camera_init 系的偏航角
     */
    public void updateFromCloud(byte[] raw, int pointStep, int totalPoints,
                                int xOff, int yOff, int zOff,
                                double poseX, double poseY, double poseTheta) {
        long now = System.currentTimeMillis();

        // 点云 z 在 camera_init 系，原点是雷达开机位置。假定地面平整(车体无明显俯仰/侧倾)，
        // 则 z 就是相对雷达安装高度的高度差，离地高度 = z + lidarHeightM。
        double zMin = -lidarHeightM + groundClearanceM;   // 地面以上一点点
        double zMax = -lidarHeightM + vehicleHeightM;     // 车顶

        double cos = Math.cos(poseTheta);
        double sin = Math.sin(poseTheta);

        synchronized (binMinDist) {
            // 车动过 → 之前在车体系下累积的扇区全部作废
            if (hasLastPose
                    && (Math.hypot(poseX - lastPoseX, poseY - lastPoseY) > stationaryToleranceM
                     || Math.abs(normalizeAngle(poseTheta - lastPoseTheta)) > stationaryToleranceRad)) {
                clearBins();
            }
            lastPoseX = poseX;
            lastPoseY = poseY;
            lastPoseTheta = poseTheta;
            hasLastPose = true;
            double cx=poseX-cos*getCenterOffsetM()-sin*getCenterLeftM();
            double cy=poseY-sin*getCenterOffsetM()+cos*getCenterLeftM();
            centerDrift=Math.hypot(cx-originX,cy-originY);
            if (!anchored || centerDrift>.05) {
                java.util.Arrays.fill(worldStamp,0L);
                originX=cx; originY=cy; centerDrift=0; anchored=true;
            }

            for (int i = 0; i < totalPoints; i++) {
                int base = i * pointStep;
                if (base + zOff + 4 > raw.length || base + xOff + 4 > raw.length
                        || base + yOff + 4 > raw.length) {
                    break;
                }

                // 先看高度，band 外的点直接跳过，省掉两次 float 解析
                float pz = readFloat(raw, base + zOff);
                if (Float.isNaN(pz) || Float.isInfinite(pz)) continue;
                if (pz < zMin || pz > zMax) continue;

                float px = readFloat(raw, base + xOff);
                float py = readFloat(raw, base + yOff);
                if (Float.isNaN(px) || Float.isInfinite(px)
                        || Float.isNaN(py) || Float.isInfinite(py)) {
                    continue;
                }
                double wx=px-originX,wy=py-originY;
                int sector=((int)Math.floor(Math.toDegrees(Math.atan2(wy,wx)))+360)%360;
                double range=Math.sqrt(wx*wx+wy*wy);
                if (now-worldStamp[sector]>cloudWindowMs || range<worldMin[sector]) worldMin[sector]=range;
                worldStamp[sector]=now;

                // camera_init 世界系 → 车体系(逆旋转)
                double dx = px - poseX;
                double dy = py - poseY;
                double bx =  dx * cos + dy * sin;
                double by = -dx * sin + dy * cos;

                // 车体系 → 以旋转中心为原点(旋转中心在雷达后方 centerOffsetM 处)
                double rx = bx + getCenterOffsetM();
                double ry = by - getCenterLeftM();
                double dist = Math.sqrt(rx * rx + ry * ry);

                int bin = (int) Math.floor(Math.toDegrees(Math.atan2(ry, rx)));
                bin = ((bin % BIN_COUNT) + BIN_COUNT) % BIN_COUNT;

                if (now - binStamp[bin] > cloudWindowMs) {
                    // 该扇区上一次数据已超期，直接用本点重置
                    binMinDist[bin] = dist;
                } else if (dist < binMinDist[bin]) {
                    binMinDist[bin] = dist;
                }
                binStamp[bin] = now;
            }
        }

        lastCloudMs = now;
    }

    // The global ratio alone could hide a contiguous blind sector at a moving corner.
    // Include its safety margin in the angular span, with wraparound at 0 degrees.
    private double cornerCoverage(double x,double y,double radians,double margin,long now) {
        double start=lastPoseTheta+Math.atan2(y,x);
        double spread=Math.asin(Math.min(1,margin/Math.hypot(x,y)));
        int first=(int)Math.floor(Math.toDegrees(start+Math.min(0,radians)-spread));
        int last=(int)Math.floor(Math.toDegrees(start+Math.max(0,radians)+spread));
        int count=Math.min(BIN_COUNT,last-first+1);
        int fresh=0;
        for (int k=0;k<count;k++) {
            long stamp=worldStamp[Math.floorMod(first+k,BIN_COUNT)];
            if (stamp>0 && now>=stamp && now-stamp<=cloudWindowMs) fresh++;
        }
        return count>0 ? fresh/(double)count : 0;
    }

    /** Each ray uses its closest return. Expand by the half-bin uncertainty
     * and centre drift so a farther return on the same ray cannot be missed. */
    Map<String,Object> checkTurn(double radians,double pad) {
        int n=LatticeSweep.intervals(radians);
        synchronized (binMinDist) {
            Map<String,Object> result=check();
            if (!Boolean.TRUE.equals(result.get("canRotate")) && !Boolean.TRUE.equals(result.get("obstructed")))
                return result;
            double configured=Math.max(pad,safetyMarginM);
            double margin=LatticeSweep.inflation(configured,radians/n)+centerDrift;
            double radius=Math.hypot(Math.max(LatticeSweep.FRONT,LatticeSweep.BACK)+margin,LatticeSweep.HALF+margin);
            margin+=2*radius*Math.sin(Math.toRadians(.25));
            long now=System.currentTimeMillis();
            int fresh=0,hit=-1;
            double[] cos=new double[n],sin=new double[n];
            for(int j=0;j<n;j++) {
                double a=lastPoseTheta+radians*((j+.5)/n);
                cos[j]=Math.cos(a); sin[j]=Math.sin(a);
            }
            for(int i=0;i<BIN_COUNT;i++) {
                if (worldStamp[i]==0 || now<worldStamp[i] || now-worldStamp[i]>cloudWindowMs) continue;
                fresh++;
                if (worldMin[i]>radius || hit>=0) continue;
                double a=Math.toRadians(i+.5), x=worldMin[i]*Math.cos(a), y=worldMin[i]*Math.sin(a);
                for(int j=0;j<n;j++) {
                    double u=x*cos[j]+y*sin[j],v=y*cos[j]-x*sin[j];
                    if (u>=-LatticeSweep.BACK-margin && u<=LatticeSweep.FRONT+margin &&
                            Math.abs(v)<=LatticeSweep.HALF+margin &&
                            (u>=-ObstacleGuardService.CHASSIS_HALF_M-margin ||
                             Math.abs(v)<=ObstacleGuardService.TAIL_HALF_M+margin)) { hit=i; break; }
                }
            }
            boolean current=anchored && lastCloudMs>0 && now>=lastCloudMs && now-lastCloudMs<=cloudWindowMs
                    && Double.isFinite(margin) && Double.isFinite(lastPoseTheta);
            double front=LatticeSweep.FRONT, rear=-LatticeSweep.BACK, half=LatticeSweep.HALF;
            double fl=cornerCoverage(front,half,radians,configured,now);
            double fr=cornerCoverage(front,-half,radians,configured,now);
            // 车尾窄段和底盘后角都需要有效覆盖。每条射线从底盘中心向外仅穿出一次。
            double tail=ObstacleGuardService.TAIL_HALF_M;
            double rl=Math.min(cornerCoverage(rear,tail,radians,configured,now),
                    cornerCoverage(-half,half,radians,configured,now));
            double rr=Math.min(cornerCoverage(rear,-tail,radians,configured,now),
                    cornerCoverage(-half,-half,radians,configured,now));
            double worst=Math.min(Math.min(fl,fr),Math.min(rl,rr));
            boolean covered=fresh>0 && fresh>=BIN_COUNT*minCoverage && worst>0 && worst>=minCoverage;
            result.put("frontLeftCoverage",round2(fl));
            result.put("frontRightCoverage",round2(fr));
            result.put("rearLeftCoverage",round2(rl));
            result.put("rearRightCoverage",round2(rr));
            result.put("worldCoverage",round2(fresh/(double)BIN_COUNT));
            result.put("coverageInsufficient",current && !covered);
            result.put("canRotate",current && covered && hit<0);
            result.put("obstructed",current && covered && hit>=0);
            if (hit>=0) result.put("hitOdomBinDeg",hit);
            String corner=worst==fl?"左前":worst==fr?"右前":worst==rl?"左后":"右后";
            result.put("message",!current?"转角检查点云过期或位姿无效":
                    !covered ? (fresh<BIN_COUNT*minCoverage?"转角检查点云整体覆盖不足":
                            String.format("%s角扫掠方向点云覆盖 %.1f%%，需 ≥%.1f%%",corner,100*worst,100*minCoverage)) :
                    hit>=0?"剩余旋转扫掠区内有障碍":"剩余旋转扫掠区通过");
            return result;
        }
    }

    private void clearBins() {
        anchored=false;
        for (int i = 0; i < BIN_COUNT; i++) {
            binMinDist[i] = 0.0;
            binStamp[i]   = 0L;
        }
    }

    // ======================== 判定 ========================

    /**
     * 判定当前是否满足原地旋转条件。
     *
     * 返回字段:
     *   canRotate            是否允许旋转
     *   sweptRadiusM         扫转圆半径
     *   requiredRadiusM      所需净空半径(= 扫转半径 + 安全余量)
     *   minClearanceM        窗口期内观测到的最近障碍物距离(到旋转中心)
     *   nearestAngleDeg      最近障碍物方位角(车体系, 0°=正前, 逆时针为正)
     *   coverage             方位角覆盖率(有新鲜数据的扇区占比)
     *   cloudAgeMs           距最近一帧点云的时间
     */
    public Map<String, Object> check() {
        long now = System.currentTimeMillis();

        int    freshBins = 0;
        double minDist   = Double.MAX_VALUE;
        int    minBin    = -1;

        synchronized (binMinDist) {
            for (int i = 0; i < BIN_COUNT; i++) {
                if (binStamp[i] == 0L || now - binStamp[i] > cloudWindowMs) continue;
                freshBins++;
                if (binMinDist[i] < minDist) {
                    minDist = binMinDist[i];
                    minBin  = i;
                }
            }
        }

        double coverage  = freshBins / (double) BIN_COUNT;
        double required  = getRequiredRadiusM();
        long   cloudAge  = lastCloudMs == 0L ? -1L : now - lastCloudMs;

        boolean dataOk    = freshBins > 0 && coverage >= minCoverage;
        boolean clearance = dataOk && minDist > required;

        String message;
        if (lastCloudMs == 0L) {
            message = "从未收到点云，无法判定。请确认 rosbridge 已连接且 /cloud_registered 正在发布。";
        } else if (cloudAge > cloudWindowMs * 3) {
            message = "点云已中断 " + cloudAge + "ms，无法判定。";
        } else if (!dataOk) {
            message = String.format(
                    "点云方位覆盖率仅 %.0f%%(需 ≥%.0f%%)，数据不足，禁止旋转。"
                            + "扇区无数据不代表安全，可能是遮挡或雷达盲区。",
                    coverage * 100, minCoverage * 100);
        } else if (!clearance) {
            message = String.format(
                    "净空不足: 最近障碍物 %.2fm(方位 %d°)，需要 ≥%.2fm(扫转半径 %.2fm + 余量 %.2fm)，禁止旋转。",
                    minDist, minBin, required, getSweptRadiusM(), safetyMarginM);
        } else {
            message = String.format(
                    "满足旋转条件: 最近障碍物 %.2fm(方位 %d°) > 所需 %.2fm，覆盖率 %.0f%%。",
                    minDist, minBin, required, coverage * 100);
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("obstructed", dataOk && cloudAge>=0 && cloudAge<=cloudWindowMs*3 && !clearance);
        r.put("coverageInsufficient", !dataOk && cloudAge >= 0 && cloudAge <= cloudWindowMs * 3);
        r.put("canRotate",       clearance);
        r.put("sweptRadiusM",    round2(getSweptRadiusM()));
        r.put("requiredRadiusM", round2(required));
        r.put("minClearanceM",   minDist == Double.MAX_VALUE ? null : round2(minDist));
        r.put("nearestAngleDeg", minBin);
        r.put("coverage",        round2(coverage));
        r.put("freshBins",       freshBins);
        r.put("cloudAgeMs",      cloudAge);
        r.put("centerOffsetM",   getCenterOffsetM());
        r.put("centerLeftM",     getCenterLeftM());
        r.put("safetyMarginM",   safetyMarginM);
        r.put("message",         message);
        return r;
    }

    // ======================== 工具 ========================

    private static float readFloat(byte[] data, int offset) {
        return ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getFloat();
    }

    private static double normalizeAngle(double a) {
        while (a >  Math.PI) a -= 2 * Math.PI;
        while (a < -Math.PI) a += 2 * Math.PI;
        return a;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
