package org.jeecg.modules.ros2.service;

import java.util.*;
import java.util.function.DoublePredicate;
import java.util.function.Predicate;
import static java.lang.Math.*;

/** Read-only static-map estimate, never sent to FollowPath or a navigation goal. */
public final class ParkingPreview {
    private final Predicate<double[]> free;
    private final DoublePredicate reverseAllowed;
    private final double radius;
    private static final double CX = ObstacleGuardService.CHASSIS_X, CY = ObstacleGuardService.CHASSIS_Y;
    private static final double STEP = 0.6;
    private static final int MAX_SAMPLES = 600000;
    private int samples;

    public ParkingPreview(double radius, Predicate<double[]> free, DoublePredicate reverseAllowed) {
        if (!Double.isFinite(radius) || radius <= 0) throw new IllegalArgumentException("无效的规划转弯半径");
        this.radius = radius;
        this.free = free;
        this.reverseAllowed = reverseAllowed;
    }

    public static final class Leg {
        public final String phase, action;
        public final double[][] points;
        Leg(String phase, String action, double[][] points) {
            this.phase = phase;
            this.action = action;
            this.points = points;
        }
    }

    public List<Leg> plan(ParkingRouteStore.Route route, double[] destination) {
        if (!free.test(destination)) throw new IllegalArgumentException("终点车身覆盖障碍、未知区域或地图外，请重选位置或朝向");
        return combine(route, "离线估算", path(route.entry(), destination, "去程"),
                path(destination, route.entry(), "返程"));
    }

    static List<Leg> combine(ParkingRouteStore.Route route, String source, double[][] outbound, double[][] inbound) {
        List<Leg> legs = new ArrayList<>();
        for (ParkingRouteStore.Segment s : route.exitSegments()) legs.add(new Leg("固定出库", s.action, s.points));
        legs.add(new Leg("前往终点", source, outbound));
        legs.add(new Leg("返回接入点", source, inbound));
        if (route.fixedEntry) {
            for (ParkingRouteStore.Segment s : route.segments) legs.add(new Leg("固定入库", s.action, s.points));
        } else {
            if (route.accessSegment != null) legs.add(new Leg("固定入库", route.accessSegment.action, route.accessSegment.points));
            legs.add(new Leg("固定入库", route.segments[1].action, route.segments[1].points));
        }
        return legs;
    }

    // Search at base_link. Map/UI waypoints use the LiDAR origin.
    private static double[] offset(double[] p, int sign) {
        double c = cos(p[2]), s = sin(p[2]);
        return new double[]{p[0]+sign*(c*CX-s*CY), p[1]+sign*(s*CX+c*CY), p[2]};
    }

    private static final class Node {
        Node parent;
        double[] pose;
        List<double[]> trace = new ArrayList<>();
        double cost, score, reverse;
        int direction, steering;

        boolean retraces(int dir, int turn) {
            return direction == -dir && steering == turn;
        }
        Node(Node parent, double[] pose) { this.parent = parent; this.pose = pose; }
    }

    private boolean advance(Node n, double distance, int turn) {
        return advance(n, distance, turn, false);
    }

    private boolean advance(Node n, double distance, int turn, boolean probe) {
        if (abs(distance) < 1e-8) return true;
        if (!Double.isFinite(distance) || abs(distance) > 500) return false;
        int count = (int)ceil(abs(distance) / (probe ? 0.5 : turn == 0 ? 0.08 : 0.035));
        double ds = distance / count;
        for (int i = 0; i < count; i++) {
            if (++samples > MAX_SAMPLES) return false;
            double[] p = n.pose;
            double a = p[2], b = a + ds*turn/radius;
            double dx = turn == 0 ? ds*cos(a) : turn*radius*(sin(b)-sin(a));
            double dy = turn == 0 ? ds*sin(a) : turn*radius*(cos(a)-cos(b));
            n.pose = new double[]{p[0]+dx, p[1]+dy, NavigationGeometry.wrap(b)};
            double[] lidar = offset(n.pose, -1);
            if (!free.test(lidar)) return false;
            if (!probe) n.trace.add(lidar);
        }
        return true;
    }

    private static double positive(double angle) {
        double a = NavigationGeometry.wrap(angle);
        return abs(a) < 1e-8 ? 0 : a < 0 ? a + 2*PI : a;
    }

    // Common tangent of two turning circles, with a bounded-curvature arc at each end.
    private Node connect(Node n, double[] goal, int direction) {
        double[] p = n.pose;
        double a = p[2] + (direction < 0 ? PI : 0), b = goal[2] + (direction < 0 ? PI : 0);
        List<double[]> options = new ArrayList<>();
        for (int i : new int[]{1,-1}) for (int j : new int[]{1,-1}) {
            double x = goal[0]-p[0] + radius*(i*sin(a)-j*sin(b));
            double y = goal[1]-p[1] + radius*(j*cos(b)-i*cos(a));
            double d = hypot(x,y), normal = radius*(j-i);
            if (d < abs(normal)) continue;
            double heading = d < 1e-8 ? b : atan2(y,x)-asin(normal/d);
            double first = radius*positive(i*(heading-a)), last = radius*positive(j*(b-heading));
            double straight = sqrt(max(0,d*d-normal*normal));
            options.add(new double[]{first+straight+last,first,straight,last,i,j});
        }
        options.sort(Comparator.comparingDouble(o -> o[0]));
        for (double[] o : options) {
            if (direction < 0 && !reverseAllowed.test(n.reverse+o[0])) continue;
            int initialTurn = o[1] > 1e-8 ? direction*(int)o[4] : o[2] > 1e-8 ? 0 : direction*(int)o[5];
            if (o[0] > 1e-8 && n.retraces(direction, initialTurn)) continue;
            if (o[0] > hypot(goal[0]-p[0],goal[1]-p[1])+2*PI*radius+1) continue;
            // Reject obstructed connectors cheaply, then sample every accepted arc at full resolution.
            Node probe = new Node(n,p);
            if (!advance(probe, direction*o[1], direction*(int)o[4], true)
                    || !advance(probe, direction*o[2], 0, true)
                    || !advance(probe, direction*o[3], direction*(int)o[5], true)) continue;
            Node end = new Node(n,p);
            if (advance(end, direction*o[1], direction*(int)o[4]) && advance(end,direction*o[2],0)
                    && advance(end,direction*o[3],direction*(int)o[5])
                    && hypot(end.pose[0]-goal[0],end.pose[1]-goal[1]) < 1e-5
                    && abs(NavigationGeometry.wrap(end.pose[2]-goal[2])) < 1e-5) return end;
        }
        return null;
    }

    private double[][] path(double[] from, double[] to, String label) {
        samples = 0;
        double[] goal = offset(to,1);
        PriorityQueue<Node> queue = new PriorityQueue<>(Comparator.comparingDouble(n -> n.score));
        Set<String> visited = new HashSet<>();
        queue.add(new Node(null,offset(from,1)));
        while (!queue.isEmpty() && visited.size() < 9000 && samples < MAX_SAMPLES) {
            Node n = queue.poll();
            double[] p = n.pose;
            String key = round(p[0]*4)+":"+round(p[1]*4)+":"+round(p[2]*8)+":"+round(n.reverse/STEP);
            if (!visited.add(key)) continue;
            double gap = hypot(p[0]-goal[0],p[1]-goal[1]);
            Node finish = reverseAllowed.test(n.reverse + gap) ? connect(n,goal,-1) : null;
            if (finish == null && (n.parent == null || visited.size()%4 == 0 || gap < 2.5)) {
                finish = connect(n,goal,1);
            }
            if (finish != null) {
                Deque<Node> chain = new ArrayDeque<>();
                for (Node k = finish; k != null; k = k.parent) chain.push(k);
                List<double[]> result = new ArrayList<>();
                result.add(from);
                for (Node k : chain) result.addAll(k.trace);
                if (result.size() == 1) result.add(to);
                else result.set(result.size()-1,to);
                return result.toArray(new double[0][]);
            }
            for (int dir : new int[]{1,-1}) for (int turn : new int[]{0,1,-1}) {
                // Do not reset the reverse budget with an immediate retrace of the same arc.
                if (n.retraces(dir, turn)) continue;
                Node next = new Node(n,p);
                next.direction = dir;
                next.steering = turn;
                next.reverse = dir < 0 ? n.reverse+STEP : 0;
                if (dir < 0 && !reverseAllowed.test(next.reverse)) continue;
                if (!advance(next,dir*STEP,turn)) continue;
                next.cost = n.cost + STEP*(dir < 0 ? 2.5 : 1) + (turn == 0 ? 0 : 0.08);
                double[] q = next.pose;
                next.score = next.cost + 1.3*hypot(q[0]-goal[0],q[1]-goal[1])
                        + radius*abs(NavigationGeometry.wrap(q[2]-goal[2]));
                queue.add(next);
            }
        }
        throw new IllegalArgumentException(label+"离线估算未找到净空足够的路径，请调整接入点或终点位置和朝向");
    }
}
