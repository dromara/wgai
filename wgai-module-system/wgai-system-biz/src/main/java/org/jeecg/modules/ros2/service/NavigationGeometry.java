package org.jeecg.modules.ros2.service;

/** Geometry shared by localization validation and map-cell collision diagnostics. */
public final class NavigationGeometry {
    private NavigationGeometry() {}

    /** 扒粮机前进时的车尾轮廓，与 RPP forward_tail.hpp 一致。输入位姿原点为雷达。
     * 尾端半宽 0.40 m 加 0.15 m 余量。沿 +X 平移时扫掠只延长车头。
     * 弧线采样用四周扩展的包围多边形，斜边也要覆盖前后、左右各 pad 的位移。
     */
    public static double[][] forwardHull(double[] pose, double distance, double pad) {
        if (!finitePose(pose) || !Double.isFinite(distance) || distance < 0 || !Double.isFinite(pad) || pad < 0)
            throw new IllegalArgumentException("前进扫掠参数无效");
        double front = ObstacleGuardService.FOOTPRINT_FRONT_M + distance + pad;
        double rear = ObstacleGuardService.FOOTPRINT_BACK_M - pad;
        double shoulder = ObstacleGuardService.CHASSIS_X - 1.05 - pad;
        double left = ObstacleGuardService.FOOTPRINT_LEFT_M + pad;
        double right = -ObstacleGuardService.FOOTPRINT_RIGHT_M - pad;
        double[][] hull = {{front,right}, {front,left}, {shoulder,left},
                {rear,ObstacleGuardService.CHASSIS_Y + 0.55 + pad},
                {rear,ObstacleGuardService.CHASSIS_Y - 0.55 - pad}, {shoulder,right}};
        double c = Math.cos(pose[2]), s = Math.sin(pose[2]);
        for (double[] q : hull) {
            double x = q[0], y = q[1];
            q[0] = pose[0] + c*x - s*y;
            q[1] = pose[1] + s*x + c*y;
        }
        return hull;
    }

    /** Full map-frame base_link polyline, independent of the downsampled UI trace. */
    public static final class TrackingPath {
        public final long receivedNs;
        private final double[] xy;
        private final double[] yaw;

        public TrackingPath(long receivedNs, double[] points) {
            this(receivedNs,points,null);
        }

        public TrackingPath(long receivedNs, double[] points, double[] headings) {
            yaw = headings == null ? null : headings.clone();
            if (points.length < 2 || points.length % 2 != 0) throw new IllegalArgumentException("路径坐标不完整");
            for (double v : points) if (!Double.isFinite(v)) throw new IllegalArgumentException("路径坐标无效");
            this.receivedNs = receivedNs;
            this.xy = points.clone();
        }

        // /plan uses base_link. Match only the remaining path in the same lidar frame as previews.
        double[][] remaining(double[] center) {
            if (yaw==null || yaw.length!=xy.length/2) return new double[0][];
            double best=Double.POSITIVE_INFINITY;
            int first=0;
            for (int i=0;i<yaw.length;i++) {
                if (!Double.isFinite(yaw[i])) return new double[0][];
                double d=Math.hypot(center[0]-xy[2*i],center[1]-xy[2*i+1]);
                if (d<best) { best=d; first=i; }
            }
            double[][] poses=new double[yaw.length-first][];
            for (int i=first;i<yaw.length;i++) {
                double c=Math.cos(yaw[i]),s=Math.sin(yaw[i]);
                double x=ObstacleGuardService.CHASSIS_X,y=ObstacleGuardService.CHASSIS_Y;
                poses[i-first]=new double[]{xy[2*i]-c*x+s*y,xy[2*i+1]-s*x-c*y,yaw[i]};
            }
            return poses;
        }

        public double endpointDistance(double x, double y) {
            return Math.hypot(x - xy[xy.length - 2], y - xy[xy.length - 1]);
        }

        // 从最近的路径点向前看约 1.5m。换向尖点不能用一条弦替代，也不能把倒车当成掉头。
        double turnCorrection(double x, double y, double yaw) {
            int nearest = 0;
            double best = Double.POSITIVE_INFINITY;
            for (int i = 0; i < xy.length; i += 2) {
                double d = Math.hypot(xy[i]-x, xy[i+1]-y);
                if (d < best) { best = d; nearest = i; }
            }
            if (best > 0.35) return Double.NaN;
            double dx = 0, dy = 0;
            for (int i = nearest + 2; i < xy.length; i += 2) {
                double sx = xy[i]-xy[i-2], sy = xy[i+1]-xy[i-1];
                if (sx*dx + sy*dy < 0) return Double.NaN;
                dx += sx;
                dy += sy;
                if (Math.hypot(dx, dy) >= 1.5) {
                    double angle = wrap(Math.atan2(dy, dx) - yaw);
                    return Math.abs(angle) > Math.PI / 2 ? wrap(angle + Math.PI) : angle;
                }
            }
            return Double.NaN;
        }

        public double distance(double x, double y) {
            double best = Double.POSITIVE_INFINITY;
            if (xy.length == 2) return endpointDistance(x, y);
            for (int i = 2; i < xy.length; i += 2) {
                double dx = xy[i] - xy[i-2], dy = xy[i+1] - xy[i-1];
                double px = x - xy[i-2], py = y - xy[i-1];
                double len2 = dx * dx + dy * dy;
                double t = len2 > 0 ? Math.max(0, Math.min(1, (px * dx + py * dy) / len2)) : 0;
                double ex = px - t * dx, ey = py - t * dy;
                best = Math.min(best, ex * ex + ey * ey);
            }
            return Math.sqrt(best);
        }
    }

    public static boolean finitePose(double[] p) {
        return p != null && p.length >= 3 && Double.isFinite(p[0]) && Double.isFinite(p[1]) && Double.isFinite(p[2]);
    }

    public static double wrap(double angle) { return Math.atan2(Math.sin(angle), Math.cos(angle)); }

    public static double[] predict(double[] map, double[] odomReference, double[] odomNow) {
        if (!finitePose(map) || !finitePose(odomReference) || !finitePose(odomNow)) return null;
        double dx = odomNow[0] - odomReference[0], dy = odomNow[1] - odomReference[1];
        double c = Math.cos(odomReference[2]), s = Math.sin(odomReference[2]);
        double lx = c * dx + s * dy, ly = -s * dx + c * dy;
        c = Math.cos(map[2]); s = Math.sin(map[2]);
        return new double[]{map[0] + c * lx - s * ly, map[1] + s * lx + c * ly,
                wrap(map[2] + wrap(odomNow[2] - odomReference[2]))};
    }

    /** AMCL correction after subtracting actual motion reported by odometry: metres, radians. */
    public static double[] correction(double[] previousMap, double[] previousOdom, double[] currentMap, double[] currentOdom) {
        double[] expected = predict(previousMap, previousOdom, currentOdom);
        if (expected == null || !finitePose(currentMap)) return null;
        return new double[]{Math.hypot(currentMap[0] - expected[0], currentMap[1] - expected[1]),
                Math.abs(wrap(currentMap[2] - expected[2]))};
    }

    /** A cell touches the polygon if an edge crosses its closed square or its centre lies inside.
     * Testing the convex hull would fill both recesses beside the conveyor. */
    public static boolean cellIntersects(double[][] poly, double cx, double cy, double resolution) {
        double half = resolution * 0.5 + 1e-9;
        boolean inside = false;
        for (int i = 0, j = poly.length - 1; i < poly.length; j = i++) {
            double x = poly[j][0] - cx, y = poly[j][1] - cy;
            double u = poly[i][0] - cx, v = poly[i][1] - cy;
            // Separating axes of a line segment and a square: X, Y and the segment normal.
            if (Math.min(x,u) <= half && Math.max(x,u) >= -half &&
                    Math.min(y,v) <= half && Math.max(y,v) >= -half &&
                    Math.abs(x*v - y*u) <= half * (Math.abs(u-x) + Math.abs(v-y))) return true;
            if ((y > 0) != (v > 0) && x - y * (u-x) / (v-y) > 0) inside = !inside;
        }
        return inside;
    }
}
