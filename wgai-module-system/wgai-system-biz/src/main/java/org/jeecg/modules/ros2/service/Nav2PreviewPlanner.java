package org.jeecg.modules.ros2.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Only the planner_server action. Never publish goals, velocities or controller paths here. */
final class Nav2PreviewPlanner {

    static final String ACTION = "/compute_path_to_pose";
    static final String GUIDE = "GridBased 普通导航引导";
    private static final double X = ObstacleGuardService.CHASSIS_X, Y = ObstacleGuardService.CHASSIS_Y;
    private volatile Request pending;
    private LocalizationTrace trace;
    void setTrace(LocalizationTrace trace) { this.trace = trace; }
    private volatile String lastPlanStamp, previousPlanStamp, thirdPlanStamp;

    private static final class Request {
        volatile String warnings = "";
        final String id = "preview_" + UUID.randomUUID();
        final CompletableFuture<JsonObject> reply = new CompletableFuture<>();
    }

    void onPlannerLog(String line) {
        Request r = pending;
        if (r != null && r.warnings.length() < 450) {
            r.warnings += " · " + line.substring(0, Math.min(line.length(), 240));
        }
    }

    private static String centerLabel(JsonObject args, String key, double yaw) {
        JsonObject p = args.getAsJsonObject(key).getAsJsonObject("pose").getAsJsonObject("position");
        return String.format(java.util.Locale.ROOT, "%.2f, %.2f, %.1f°",
                p.get("x").getAsDouble(), p.get("y").getAsDouble(), Math.toDegrees(yaw));
    }

    private static String failure(JsonObject response, Request request, String leg, String start, String goal) {
        String detail = "status=" + response.get("status");
        com.google.gson.JsonElement values = response.get("values");
        if (values != null && values.isJsonPrimitive()) detail += " " + values.getAsString();
        if (values != null && values.isJsonObject()) {
            JsonObject result = values.getAsJsonObject();
            if (result.has("error_code")) {
                int code = result.get("error_code").getAsInt();
                String[] reasons = {"未知错误","规划器名称无效","坐标变换失败","起点越界","终点越界",
                        "起点被占用","终点被占用","规划超时","未找到可行路径"};
                detail += " code=" + code + (code >= 200 && code <= 208 ? " " + reasons[code-200] : "");
            }
            if (result.has("error_msg")) detail += " " + result.get("error_msg");
        }
        return leg + " Nav2 规划失败（底盘中心 " + start + " → " + goal + "）"
                + detail.substring(0, Math.min(400, detail.length())) + request.warnings;
    }

    private static String stamp(JsonObject path) {
        JsonObject header = path.getAsJsonObject("header");
        JsonObject t = header == null ? null : header.getAsJsonObject("stamp");
        if (t == null || !t.has("sec") || !t.has("nanosec")) return "";
        return t.get("sec").getAsString() + ":" + t.get("nanosec").getAsString();
    }

    boolean isPreviewPlan(JsonObject path) {
        String key = stamp(path);
        return !key.isEmpty() && !"0:0".equals(key) && (key.equals(lastPlanStamp) || key.equals(previousPlanStamp) || key.equals(thirdPlanStamp));
    }

    boolean accept(JsonObject frame) {
        if (!frame.has("action") || !ACTION.equals(frame.get("action").getAsString())) return false;
        Request r = pending;
        if (r != null && frame.has("id") && r.id.equals(frame.get("id").getAsString())) r.reply.complete(frame);
        return true;
    }

    private static JsonObject pose(double[] radar) {
        double yaw = radar[2], c = Math.cos(yaw), s = Math.sin(yaw);
        JsonObject stamped = new JsonObject(), header = new JsonObject(), p = new JsonObject();
        JsonObject position = new JsonObject(), q = new JsonObject();
        header.addProperty("frame_id", "map");
        position.addProperty("x", radar[0] + c*X - s*Y);
        position.addProperty("y", radar[1] + s*X + c*Y);
        position.addProperty("z", 0.0);
        q.addProperty("x", 0.0);
        q.addProperty("y", 0.0);
        q.addProperty("z", Math.sin(yaw/2));
        q.addProperty("w", Math.cos(yaw/2));
        p.add("position", position);
        p.add("orientation", q);
        stamped.add("header", header);
        stamped.add("pose", p);
        return stamped;
    }

    private static JsonObject envelope(Request r, String op) {
        JsonObject frame = new JsonObject();
        frame.addProperty("op", op);
        frame.addProperty("id", r.id);
        frame.addProperty("action", ACTION);
        return frame;
    }

    double[][] compute(WebSocketSession socket, double[] start, double[] goal, String leg, long timeoutMs)
            throws IOException {
        return compute(socket,start,goal,leg,timeoutMs,"GridBased");
    }

    double[][] compute(WebSocketSession socket,double[] start,double[] goal,String leg,long timeoutMs,String plannerId)
            throws IOException {
        try {
            return attempt(socket, start, goal, leg, timeoutMs,plannerId);
        } catch (PlannerAborted first) {
            if (!socket.isOpen()) throw first;
            // Humble may exhaust the time budget and report NO_VALID_PATH without an error code.
            // Repeating an identical search hides the first failure and doubles the wait.
            if (LatticePrimitives.ID.equals(plannerId) || GUIDE.equals(leg)) {
                if (first.code==208 || (first.code==207 && GUIDE.equals(leg))) throw new NoRoute(first.getMessage());
                throw first;
            }
            // Only repeat a finished planner action. Never shift a goal or send a drive action.
            try {
                return attempt(socket, start, goal, leg + "重试", timeoutMs,plannerId);
            } catch (IOException second) {
                String message = first.getMessage() + "；" + second.getMessage();
                if (second instanceof PlannerAborted && ((PlannerAborted)second).code == 208)
                    throw new NoRoute(message);
                throw new IOException(message, second);
            }
        }
    }

    static final class BlockedPose extends IOException {
        final double[] radar;
        final boolean start;
        final boolean grid;
        BlockedPose(String message, double[] radar, boolean start) {
            this(message,radar,start,false);
        }
        BlockedPose(String message,double[] radar,boolean start,boolean grid) {
            super(message);
            this.grid=grid;
            this.radar = radar.clone();
            this.start = start;
        }
    }

    static final class GuideUnavailable extends IOException {
        GuideUnavailable(String message) { super(message); }
    }

    static final class NoRoute extends IOException {
        NoRoute(String message) { super(message); }
    }

    private static final class PlannerAborted extends IOException {
        final int code;
        PlannerAborted(String message, int code) { super(message); this.code=code; }
    }

    private double[][] attempt(WebSocketSession socket, double[] start, double[] goal, String leg, long timeoutMs,String plannerId)
            throws IOException {
        Request request = new Request();
        JsonObject frame = envelope(request, "send_action_goal");
        frame.addProperty("action_type", "nav2_msgs/action/ComputePathToPose");
        JsonObject args = new JsonObject();
        args.addProperty("planner_id", plannerId);
        args.addProperty("use_start", true);
        args.add("start", pose(start));
        args.add("goal", pose(goal));
        frame.add("args", args);
        long sentNs = System.nanoTime();
        pending = request;
        try {
            socket.sendMessage(new TextMessage(frame.toString()));
            JsonObject response = request.reply.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (trace != null) {
                java.util.Map<String,Object> data = new java.util.LinkedHashMap<>();
                data.put("planner",plannerId);
                data.put("leg",leg);
                data.put("startCenter",centerLabel(args,"start",start[2]));
                data.put("goalCenter",centerLabel(args,"goal",goal[2]));
                data.put("durationMs",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-sentNs));
                data.put("status",String.valueOf(response.get("status")));
                data.put("warnings",request.warnings);
                trace.event("nav2-plan-result",data);
            }
            if (!response.has("status") || response.get("status").getAsInt() != 4 ||
                    !response.has("result") || !response.get("result").getAsBoolean()) {
                String from = centerLabel(args, "start", start[2]), to = centerLabel(args, "goal", goal[2]);
                String detail = failure(response, request, leg, from, to);
                if (LatticePrimitives.ID.equals(plannerId))
                    detail += "（规划响应耗时 " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-sentNs) + " ms）";
                // Some planner versions report collisions only on /rosout, with no action error_code.
                String reason = detail.toLowerCase(java.util.Locale.ROOT);
                boolean startBlocked = reason.contains("starting point in lethal space") || reason.contains("起点被占用");
                boolean goalBlocked = reason.contains("goal point in lethal space") || reason.contains("终点被占用");
                if (startBlocked || goalBlocked) {
                    if (GUIDE.equals(leg) || (LatticePrimitives.ID.equals(plannerId) && leg.startsWith("ManeuverLattice "))) {
                        throw new BlockedPose(leg + (startBlocked ? "起点被占用" : "终点被占用")
                                + "（底盘中心 " + (startBlocked ? from : to) + "）。" + detail,
                                startBlocked ? start : goal, startBlocked,GUIDE.equals(leg));
                    }
                    boolean current = leg.startsWith("回库接入") && startBlocked;
                    boolean entry = leg.startsWith("去程") == startBlocked;
                    throw new IOException(String.format(java.util.Locale.ROOT,
                            "%s%s被占用（%s，底盘中心 %s）。请核对全局代价地图中的整车轮廓和朝向，%s。%s",
                            leg, startBlocked ? "起点" : "终点", current ? "当前位置" : entry ? "接入点" : "演示终点",
                            startBlocked ? from : to,
                            current ? "请检查当前定位和周边障碍" : entry ? "如需调整接入点，请重新检查入库净空并保存" : "必要时重选演示终点", detail));
                }
                if (response.has("status") && response.get("status").getAsInt() == 6 &&
                        response.has("result") && response.get("result").getAsBoolean() &&
                        response.has("values") && response.get("values").isJsonObject()) {
                    JsonObject values = response.getAsJsonObject("values");
                    int code = values.has("error_code") ? values.get("error_code").getAsInt() : 0;
                    // Humble may report NO_VALID_PATH only on the active planner's rosout.
                    if (code == 0 && (LatticePrimitives.ID.equals(plannerId) || GUIDE.equals(leg)) &&
                            (request.warnings.contains(plannerId + ": failed to create plan, no valid path found") ||
                             request.warnings.contains(plannerId + ": failed to create plan, exceeded maximum iterations")))
                        code = 208;
                    if (code == 0 || code == 207 || code == 208) throw new PlannerAborted(detail,code);
                }
                if (GUIDE.equals(leg) && response.has("status") && response.get("status").getAsInt()==0
                        && response.has("values") && response.get("values").isJsonPrimitive()
                        && response.get("values").getAsString().contains("No action server available"))
                    throw new GuideUnavailable(detail);
                throw new IOException(detail);
            }
            JsonObject path = response.getAsJsonObject("values").getAsJsonObject("path");
            thirdPlanStamp = previousPlanStamp;
            previousPlanStamp = lastPlanStamp;
            lastPlanStamp = stamp(path);
            return decode(path, start, goal, leg);
        } catch (TimeoutException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            if (socket.isOpen()) socket.sendMessage(new TextMessage(envelope(request,"cancel_action_goal").toString()));
            throw new IOException(leg + "规划超时或中止，请检查 Nav2 规划器和 rosbridge Action 支持" + request.warnings, e);
        } catch (java.util.concurrent.ExecutionException | RuntimeException e) {
            throw new IOException(leg + " Nav2 路径响应格式无效", e);
        } finally {
            pending = null;
        }
    }

    private static double[][] decode(JsonObject path, double[] start, double[] goal, String leg) throws IOException {
        JsonArray poses = path.getAsJsonArray("poses");
        if (!"map".equals(path.getAsJsonObject("header").get("frame_id").getAsString())
                || poses == null || poses.size() == 0) throw new IOException(leg + "未返回 map 坐标系的有效路径");
        double[][] points = new double[poses.size()][];
        for (int i=0; i<points.length; i++) {
            JsonObject stamped = poses.get(i).getAsJsonObject();
            JsonObject header = stamped.getAsJsonObject("header");
            if (header != null && header.has("frame_id")) {
                String frame = header.get("frame_id").getAsString();
                if (!frame.isEmpty() && !"map".equals(frame)) throw new IOException(leg + "路径坐标系不一致");
            }
            JsonObject p = stamped.getAsJsonObject("pose"), pos = p.getAsJsonObject("position");
            JsonObject q = p.getAsJsonObject("orientation");
            double x = q.get("x").getAsDouble(), y = q.get("y").getAsDouble();
            double z = q.get("z").getAsDouble(), w = q.get("w").getAsDouble();
            if (!(Math.abs(x*x+y*y+z*z+w*w-1) < 0.01)) throw new IOException(leg + "路径朝向无效");
            double yaw = Math.atan2(2*(w*z+x*y), 1-2*(y*y+z*z));
            double c = Math.cos(yaw), s = Math.sin(yaw);
            points[i] = new double[]{pos.get("x").getAsDouble()-c*X+s*Y, pos.get("y").getAsDouble()-s*X-c*Y, yaw};
            if (!NavigationGeometry.finitePose(points[i])) throw new IOException(leg + "路径含无效坐标");
        }
        double[] first = points[0], last = points[points.length-1];
        if (Math.hypot(first[0]-start[0],first[1]-start[1]) > 0.35 ||
                Math.hypot(last[0]-goal[0],last[1]-goal[1]) > 0.35) {
            throw new IOException(leg + "规划起终点偏差过大，无法衔接固定路线");
        }
        return points;
    }
}
