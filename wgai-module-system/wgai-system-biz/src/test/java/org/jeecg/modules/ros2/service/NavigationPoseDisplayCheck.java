package org.jeecg.modules.ros2.service;

import com.google.gson.JsonObject;
import org.jeecg.modules.ros2.config.ROS2WebSocketHandler;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.check;

/** No websocket, ROS processes or PLC required. */
public final class NavigationPoseDisplayCheck {
    private static final class Bridge extends ROS2BridgeService {
        final OdomPoseHistory history = new OdomPoseHistory();
        AmclSample anchor;

        @Override public AmclSample getAmclSample() { return anchor; }
        @Override protected OdomPoseHistory.Sample getLatestDisplayOdometry() { return history.latest(); }
    }

    private static double number(Map<String, Object> pose, String key) {
        return ((Number) pose.get(key)).doubleValue();
    }

    private static JsonObject odometry(double x) {
        JsonObject position = new JsonObject();
        position.addProperty("x", x);
        position.addProperty("y", 0);
        JsonObject orientation = new JsonObject();
        orientation.addProperty("x", 0);
        orientation.addProperty("y", 0);
        orientation.addProperty("z", 0);
        orientation.addProperty("w", 1);
        JsonObject pose = new JsonObject();
        pose.add("position", position);
        pose.add("orientation", orientation);
        JsonObject wrapped = new JsonObject();
        wrapped.add("pose", pose);
        JsonObject msg = new JsonObject();
        msg.add("pose", wrapped);
        return msg;
    }

    public static void main(String[] args) throws Exception {
        long now = System.currentTimeMillis();
        long stamp = 20_000_000_000L;
        Bridge bridge = new Bridge();
        bridge.anchor = new ROS2BridgeService.AmclSample(1, now - 500, stamp,
                new double[]{10, 20, Math.PI / 2}, new double[]{100, 200, 0});
        bridge.history.add(stamp + 50_000_000L, new double[]{101, 200, Math.PI / 2});
        Map<String, Object> pose = bridge.getNavigationDisplayPose();
        check(Math.abs(number(pose, "x") - 10) < 1e-9 && Math.abs(number(pose, "y") - 21) < 1e-9,
                "Forward odometry is rotated into the map frame");
        check(Math.abs(number(pose, "theta") - Math.PI) < 1e-9, "Heading follows the measured turn");
        bridge.anchor = new ROS2BridgeService.AmclSample(2, now, stamp + 100_000_000L,
                new double[]{10, 20.5, 2}, null);
        pose = bridge.getNavigationDisplayPose();
        check(number(pose, "y") == 21 && "地图位姿待同步".equals(pose.get("source")),
                "Unpaired AMCL must not pull the marker back to an older position");
        bridge.anchor = new ROS2BridgeService.AmclSample(2, now, stamp + 100_000_000L,
                new double[]{10, 20.5, 2}, new double[]{100.5, 200, 0.5});
        bridge.history.add(stamp + 150_000_000L, new double[]{101.2, 200.3, 0.9});
        pose = bridge.getNavigationDisplayPose();
        check("AMCL + FAST-LIO".equals(pose.get("source")) && Math.abs(number(pose,"theta") - 2.4) < 1e-9,
                "Consume AMCL correction only after time alignment");

        List<Object> messages = new ArrayList<>();
        WebSocketPushService push = new WebSocketPushService() {
            @Override public void pushToAll(String type, Object data) {
                if ("robot_pose".equals(type)) messages.add(data);
            }
        };
        ROS2WebSocketHandler handler = new ROS2WebSocketHandler(null, push, null, null, null,
                null, null, null, null, message -> true);
        Method handleOdom = ROS2WebSocketHandler.class.getDeclaredMethod("handleOdometry", JsonObject.class);
        handleOdom.setAccessible(true);
        handler.setNavigationDisplayPose(bridge::getNavigationDisplayPose);
        handler.setNavMode(true);
        handleOdom.invoke(handler, odometry(200));
        @SuppressWarnings("unchecked") Map<String, Object> published = (Map<String, Object>) messages.get(0);
        check("map".equals(published.get("frame")) && published.get("x").equals(pose.get("x")),
                "Live navigation uses the same map pose as the snapshot, never raw local odometry");
        handler.setNavMode(false);
        handleOdom.invoke(handler, odometry(200));
        @SuppressWarnings("unchecked") Map<String, Object> mapping = (Map<String, Object>) messages.get(1);
        check("camera_init".equals(mapping.get("frame")) && number(mapping, "x") == 200,
                "Mapping continues to render raw local odometry");
        bridge.resetNavigationDisplayPose();
        bridge.anchor = new ROS2BridgeService.AmclSample(0, now, stamp,
                new double[]{5, 6, 0}, new double[]{100, 200, 0});
        check(bridge.getNavigationDisplayPose() == null, "A reset must not reuse the prior map anchor");
        System.out.println("PASS time-aligned forward turn, unpaired AMCL hold, shared map display and local mapping stream");
    }
}
