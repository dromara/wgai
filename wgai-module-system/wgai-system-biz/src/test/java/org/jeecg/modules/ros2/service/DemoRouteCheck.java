package org.jeecg.modules.ros2.service;

import com.google.gson.JsonObject;
import org.jeecg.modules.ros2.model.DemoRoute;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.*;

/** Hardware-free check for route sequencing, full-turn odometry wrap and blocked rotation. */
public final class DemoRouteCheck {
    private static class PoseBridge extends ROS2BridgeService {
        volatile double[] pose = {0, 0, 0};
        volatile double yaw;
        volatile double mapJump;
        volatile boolean connected = true;
        volatile int cancellations;

        @Override public boolean isConnected() { return connected; }
        @Override public double[] getOdomPose(long age) { return new double[]{pose[0], pose[1], yaw}; }
        @Override public AmclSample getAmclSample() { return sample(1); }
        @Override public List<AmclSample> getAmclSamplesAfter(long sequence) {
            return Arrays.asList(sample(sequence + 1), sample(sequence + 2), sample(sequence + 3));
        }
        @Override public JsonObject callService(String s, String t, JsonObject a, long timeout) { return new JsonObject(); }
        @Override public boolean cancelAllNavGoals() { cancellations++; return true; }

        AmclSample sample(long sequence) {
            return new AmclSample(sequence, System.currentTimeMillis(),
                    new double[]{pose[0] + mapJump, pose[1], yaw}, getOdomPose(0));
        }
    }

    private static class DemoHardware extends Hardware {
        final PoseBridge bridge;
        volatile int turns;
        volatile int shifts;
        volatile int shiftDir;
        volatile boolean rotating;
        DemoHardware(PoseBridge bridge) { this.bridge = bridge; }
        @Override public boolean isPlcWritable() { return true; }
        @Override public double getObstacleStopDistance() { return 0.5; }
        @Override public void beginManeuver() { rotating = true; }
        @Override boolean stopAndRestoreManeuver() { rotating = false; return true; }
        @Override void maneuverDrive(ManeuverKind kind, int dir, int rpm, Runnable guard) {
            guard.run();
            check(rotating, "A maneuver must hold PLC control");
            if (kind == ManeuverKind.LATERAL) {
                shifts++;
                shiftDir = dir;
                double[] p = bridge.pose;
                bridge.pose = new double[]{p[0] - dir * 0.10 * Math.sin(bridge.yaw),
                        p[1] + dir * 0.10 * Math.cos(bridge.yaw), p[2]};
                return;
            }
            check(kind == ManeuverKind.ROTATE && dir == 1, "Only left rotation during full turn");
            turns++;
            bridge.yaw = Math.atan2(Math.sin(bridge.yaw + Math.PI / 12), Math.cos(bridge.yaw + Math.PI / 12));
        }
    }

    private static class DemoMap extends NavigationRuntimeCheck.Map {
        @Override public String navigationMapName() { return "warehouse"; }
        @Override public String staticMapBlockedCircle(double x, double y, double radius) { return null; }
    }

    private static final class Fixture implements AutoCloseable {
        final PoseBridge bridge = new PoseBridge();
        final DemoHardware hardware = new DemoHardware(bridge);
        final Nav navigation = new Nav();
        final Push push = new Push();
        final ManeuverService service = service(bridge, new DemoMap(), hardware, navigation, push);
        final DemoRoute route = new DemoRoute();
        final Method terminal = ManeuverService.class.getDeclaredMethod("onNavTerminal", int.class, long.class);

        Fixture(boolean blockDuringRotation) throws Exception {
            terminal.setAccessible(true);
            route.mapName = "warehouse";
            route.parking = new double[]{0, 0, 0};
            route.exit = new double[]{6, 0, 0};
            route.rotation = new double[]{12, 0, 0};
            route.returnApproach = new double[]{7, 0, 0};
            set(service, "enabled", true);
            set(service, "yawTolDeg", 3d);
            set(service, "lateralTolM", 0.05);
            set(service, "lateralMarginM", 0.3);
            set(service, "timeoutMs", 3000L);
            set(service, "guard", new ObstacleGuardService() {
                @Override public long getAgeMs() { return 0; }
                @Override public double getLeftClearanceM() { return 3; }
                @Override public double getRightClearanceM() { return 3; }
            });
            set(service, "rotationSafety", new RotationSafetyService() {
                @Override public java.util.Map<String, Object> check() {
                    return Collections.singletonMap("canRotate", !blockDuringRotation || hardware.turns < 8);
                }
            });
        }

        void arrive(int goalCount, double[] pose) throws Exception {
            waitFor(() -> navigation.goals == goalCount);
            bridge.pose = pose;
            bridge.yaw = pose[2];
            terminal.invoke(service, 4, System.currentTimeMillis() * 1_000_000L);
        }

        boolean ended(String phase) {
            synchronized (push.events) {
                return push.events.stream().anyMatch(event -> phase.equals(event.getString("phase")));
            }
        }

        @Override public void close() { service.destroy(); }
    }

    private static void waitFor(BooleanSupplier ready) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() < until) Thread.sleep(10);
        check(ready.getAsBoolean(), "Timed out waiting for demo stage");
    }

    public static void main(String[] args) throws Exception {
        try (Fixture test = new Fixture(false)) {
            test.service.startDemo(test.route);
            waitFor(() -> test.navigation.goals == 1);
            // A replay from an earlier goal must not advance the route.
            test.terminal.invoke(test.service, 4, 1L);
            test.arrive(1, test.route.exit);
            test.arrive(2, test.route.rotation);
            test.arrive(3, test.route.returnApproach);
            check(test.hardware.turns == 24 && !test.hardware.rotating, "Full 360 degrees across wrapped odometry");
            test.arrive(4, test.route.parking);
            waitFor(() -> test.ended("done"));
            check(!test.service.isDemoRunning(), "Demo released at parking");
        }
        try (Fixture test = new Fixture(true)) {
            test.service.startDemo(test.route);
            test.arrive(1, test.route.exit);
            test.arrive(2, test.route.rotation);
            waitFor(() -> test.ended("failed") && test.bridge.cancellations == 1);
            check(test.hardware.stopped == 1 && test.navigation.goals == 2 && !test.hardware.rotating,
                    "Blocked rotation must stop PLC and must not dispatch return");
        }
        try (Fixture test = new Fixture(false)) {
            test.service.startDemo(test.route);
            waitFor(() -> test.navigation.goals == 1);
            test.service.abort("operator");
            test.terminal.invoke(test.service, 4, System.currentTimeMillis() * 1_000_000L);
            check(test.ended("canceled") && test.hardware.stopped == 1 && test.navigation.goals == 1,
                    "Cancel must block later route legs");
        }
        try (Fixture test = new Fixture(false)) {
            test.service.startDemo(test.route);
            waitFor(() -> test.navigation.goals == 1);
            test.bridge.mapJump = 2;
            Method monitor = ManeuverService.class.getDeclaredMethod("monitorLocalization");
            monitor.setAccessible(true);
            monitor.invoke(test.service);
            check(test.ended("failed") && test.hardware.stopped == 1
                            && test.bridge.cancellations == 1 && test.navigation.goals == 1,
                    "AMCL jump must stop the demo and cancel Nav2");
        }
        try (Fixture test = new Fixture(false)) {
            double[] captured = test.service.captureDemoParking("warehouse");
            check(Arrays.equals(captured, test.route.parking), "Record parked pose without dispatching a goal");
            test.route.returnApproach = new double[]{0, -0.7, 0};
            test.service.startDemo(test.route);
            test.arrive(1, test.route.exit);
            test.arrive(2, test.route.rotation);
            test.arrive(3, test.route.returnApproach);
            waitFor(() -> test.ended("done"));
            check(test.navigation.goals == 3 && test.hardware.shifts == 7 && test.hardware.shiftDir == 1,
                    "A side-on parking pose must use lateral drive instead of a new Nav2 goal");
        }
        try (Fixture test = new Fixture(false)) {
            test.service.startDemo(test.route);
            test.arrive(1, test.route.exit);
            test.arrive(2, test.route.rotation);
            test.arrive(3, new double[]{7, 0.2, 0});
            waitFor(() -> test.navigation.goals == 4);
            check(test.hardware.shifts == 2 && test.hardware.shiftDir == -1,
                    "Correct the centerline outside a straight-in bay before dispatching the parking goal");
            test.arrive(4, test.route.parking);
            waitFor(() -> test.ended("done"));
        }
        System.out.println("PASS: demo route, full turn, obstacle/AMCL stop, capture, side parking and centerline correction");
    }
}
