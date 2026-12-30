package org.jeecg.modules.ros2.model;

import org.jeecg.modules.ros2.service.NavigationGeometry;
import org.jeecg.modules.ros2.service.ObstacleGuardService;

/** Parking and staging poses in the map frame at the LiDAR origin. */
public final class ParkingBay {
    public String mapName;
    public double[] parking;
    // For user-defined routes only the access pose and commands are authoritative.
    public double[] access;
    public Step[] steps;

    public static final class Step {
        public String mode;
        public double value; // metres or degrees
        public boolean rotation() { return "turnLeft".equals(mode) || "turnRight".equals(mode); }
        public boolean lateral() { return "left".equals(mode) || "right".equals(mode); }
        public double signed() {
            return ("reverse".equals(mode) || "right".equals(mode) || "turnRight".equals(mode)) ? -value : value;
        }

        public double[] at(double[] start, double fraction) {
            double d = signed() * fraction, yaw = start[2], c = Math.cos(yaw), s = Math.sin(yaw);
            if (rotation()) {
                double x = ObstacleGuardService.CHASSIS_X, y = ObstacleGuardService.CHASSIS_Y;
                double next = NavigationGeometry.wrap(yaw + Math.toRadians(d));
                return new double[]{start[0] + x * (c - Math.cos(next)) - y * (s - Math.sin(next)),
                        start[1] + x * (s - Math.sin(next)) + y * (c - Math.cos(next)), next};
            }
            return lateral() ? new double[]{start[0] - d*s, start[1] + d*c, yaw}
                    : new double[]{start[0] + d*c, start[1] + d*s, yaw};
        }

        public double[][] sweep(double[] start, double padding, double turnRadius) {
            if (rotation()) {
                double c = Math.cos(start[2]), s = Math.sin(start[2]);
                double x = start[0] + c * ObstacleGuardService.CHASSIS_X - s * ObstacleGuardService.CHASSIS_Y;
                double y = start[1] + s * ObstacleGuardService.CHASSIS_X + c * ObstacleGuardService.CHASSIS_Y;
                double[][] polygon = new double[48][2];
                double radius = turnRadius / Math.cos(Math.PI / polygon.length);
                for (int i = 0; i < polygon.length; i++) {
                    double a = 2 * Math.PI * i / polygon.length;
                    polygon[i] = new double[]{x + radius * Math.cos(a), y + radius * Math.sin(a)};
                }
                return polygon;
            }
            if (lateral()) return sweptFootprint(start, 0, padding, signed());
            return sweptFootprint(signed() < 0 ? at(start, 1) : start, value, padding);
        }
    }

    private ParkingBay fixedRoute() {
        DemoRoute.validatePose(access);
        if (steps == null || steps.length < 1 || steps.length > 24) {
            throw new IllegalArgumentException("请为接入点配置 1 至 24 段固定动作");
        }
        ParkingBay result = new ParkingBay();
        result.mapName = mapName;
        result.access = access.clone();
        result.steps = steps.clone();
        double[] pose = result.access;
        for (int i = 0; i < steps.length; i++) {
            Step step = steps[i];
            if (step == null || (!step.rotation() && !step.lateral() &&
                    !"forward".equals(step.mode) && !"reverse".equals(step.mode))) {
                throw new IllegalArgumentException("第 " + (i+1) + " 段动作无效");
            }
            double min = step.rotation() ? 5 : step.lateral() ? 0.20 : 0.50;
            double max = step.rotation() ? 180 : 20;
            if (!Double.isFinite(step.value) || step.value < min || step.value > max) {
                throw new IllegalArgumentException("第 " + (i+1) + " 段须在 " + min + " 到 " + max + (step.rotation() ? " 度" : " 米") + "之间");
            }
            pose = step.at(pose, 1);
            DemoRoute.validatePose(pose);
        }
        result.parking = pose;
        return result;
    }

    public double[] staging;
    /** Signed metres to the left of staging. Old saved bays default to zero. */
    public double accessLeftM;

    public double[] accessPose() {
        return new double[]{staging[0] - accessLeftM * Math.sin(staging[2]),
                staging[1] + accessLeftM * Math.cos(staging[2]), staging[2]};
    }

    public double[][] lateralSweep(double pad) {
        return sweptFootprint(staging, 0, pad, accessLeftM);
    }

    public ParkingBay aligned() {
        DemoRoute.validateMapName(mapName);
        if (access != null || steps != null) return fixedRoute();
        DemoRoute.validatePose(parking);
        DemoRoute.validatePose(staging);
        double yaw = parking[2], c = Math.cos(yaw), s = Math.sin(yaw);
        double dx = staging[0] - parking[0], dy = staging[1] - parking[1];
        double distance = dx * c + dy * s;
        if (distance < 0.5 - 1e-9) {
            throw new IllegalArgumentException("库外对准点须在车头方向，且与停车位相距至少 0.50 m");
        }
        if (Math.abs(-s * dx + c * dy) > 0.15
                || Math.abs(NavigationGeometry.wrap(staging[2] - yaw)) > Math.toRadians(3)) {
            throw new IllegalArgumentException("库外点须与停车位同向，并在停车中线左右 0.15 m 内");
        }
        ParkingBay result = new ParkingBay();
        if (!Double.isFinite(accessLeftM) || (accessLeftM != 0 && Math.abs(accessLeftM) < 0.20)) {
            throw new IllegalArgumentException("接入点偏移须为零或至少 0.20 m");
        }
        result.accessLeftM = accessLeftM;
        result.mapName = mapName;
        result.parking = parking.clone();
        result.staging = new double[]{parking[0] + distance * c, parking[1] + distance * s, yaw};
        return result;
    }

    public double distanceM() {
        return Math.hypot(staging[0] - parking[0], staging[1] - parking[1]);
    }

    public static double[][] sweptFootprint(double[] parking, double distanceM, double paddingM) {
        return sweptFootprint(parking, distanceM, paddingM, 0);
    }

    public static double[][] sweptFootprint(double[] parking, double distanceM, double paddingM, double shift) {
        double front = ObstacleGuardService.FOOTPRINT_FRONT_M + paddingM + distanceM;
        double back = ObstacleGuardService.FOOTPRINT_BACK_M - paddingM;
        double left = ObstacleGuardService.FOOTPRINT_LEFT_M + paddingM + Math.max(0, shift);
        double right = -ObstacleGuardService.FOOTPRINT_RIGHT_M - paddingM + Math.min(0, shift);
        double c = Math.cos(parking[2]), s = Math.sin(parking[2]);
        // 两个平行矩形沿轴平移的并集。后退从终点向前扫，宽底盘的后沿必须覆盖整个行程。
        // distanceM 为负仅用于已核验的贴墙直退，裁去正在远离的前端余量，不移动台阶。
        double shoulder = ObstacleGuardService.SHOULDER_X - paddingM;
        double inset = ObstacleGuardService.CHASSIS_HALF_M - ObstacleGuardService.TAIL_HALF_M;
        double[][] points = {{front,right}, {front,left}, {shoulder,left}, {shoulder,left-inset},
                {back,left-inset}, {back,right+inset}, {shoulder,right+inset}, {shoulder,right}};
        for (double[] point : points) {
            double x = point[0], y = point[1];
            point[0] = parking[0] + c * x - s * y;
            point[1] = parking[1] + s * x + c * y;
        }
        return points;
    }
}
