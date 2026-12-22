package org.jeecg.modules.ros2.service;

import com.google.gson.Gson;
import org.jeecg.modules.ros2.model.DemoRoute;
import org.jeecg.modules.ros2.model.ParkingBay;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Persists the selection of a versioned offline path for the map it was checked against. */
public final class ParkingRouteStore {
    public static final String SUFFIX = "_parking_route.json";
    public static final String LIVE_ROUTE_ID = "map-2026-10-13-shallow-out-back-v1";
    public static final String CUSTOM_SUFFIX = "_custom_parking.json";
    public static final String CUSTOM_ROUTE_ID = "custom-parking";
    private static final String[] RESOURCES = {"/ros2/parking-demo-out-back.json", "/ros2/parking-shallow-13.json"};
    private static final Gson GSON = new Gson();

    private ParkingRouteStore() {}

    public static final class Route {
        public String id;
        public String name;
        public String mapName;
        private String yamlSha256;
        private String pgmSha256;
        public Segment[] segments;
        public Segment accessSegment;
        public boolean fixedEntry;

        public double[] entry() {
            return fixedEntry ? segments[0].points[0] :
                    accessSegment != null ? accessSegment.points[0] : segments[1].points[0];
        }

        /** Only reverse the inbound legs. Legacy routes also store an outbound preview. */
        Segment[] exitSegments() {
            Segment[] inbound = fixedEntry ? segments : accessSegment == null
                    ? new Segment[]{segments[1]} : new Segment[]{accessSegment, segments[1]};
            Segment[] exit = new Segment[inbound.length];
            for (int i = 0; i < inbound.length; i++) {
                exit[i] = inbound[inbound.length - 1 - i].inverse();
            }
            return exit;
        }

        public double[] parked() {
            if (!fixedEntry) return segments[0].points[0];
            double[][] last = segments[segments.length - 1].points;
            return last[last.length - 1];
        }
    }

    public static final class Segment {
        public String action;
        public String mode;
        public double distanceM;
        public double turnDeg;
        public Double radiusM;
        public double extraClearanceM;
        public double[][] points;

        private Segment inverse() {
            Segment out = new Segment();
            out.distanceM = distanceM;
            out.turnDeg = -turnDeg;
            out.points = new double[points.length][];
            // Reverse travel, preserving the vehicle heading at each waypoint.
            for (int i = 0; i < points.length; i++) out.points[i] = points[points.length - 1 - i].clone();
            switch (mode) {
                case "forward":
                    out.mode = "reverse";
                    out.action = "倒车";
                    break;
                case "reverse":
                    out.mode = "forward";
                    out.action = "前进";
                    break;
                case "lateral":
                case "shift":
                    out.mode = "shift";
                    double[] from = out.points[0], to = out.points[out.points.length - 1];
                    double left = (to[1]-from[1])*Math.cos(from[2]) - (to[0]-from[0])*Math.sin(from[2]);
                    out.action = left > 0 ? "左移" : "右移";
                    break;
                case "rotate":
                    out.mode = "rotate";
                    out.action = out.turnDeg > 0 ? "左旋" : "右旋";
                    break;
                default: throw new IllegalArgumentException("不支持反向出库的动作：" + mode);
            }
            out.action += "rotate".equals(out.mode) ? " " + Math.abs(out.turnDeg) + "°" : " " + distanceM + " m";
            return out;
        }
    }

    private static final class Selection {
        String routeId;

        Selection(String routeId) {
            this.routeId = routeId;
        }
    }

    public static final class SavedBay {
        public ParkingBay bay;
        public boolean mapMatches;
        private String yamlSha256;
        private String pgmSha256;
    }

    public static SavedBay readCustom(Path directory, String mapName) throws IOException {
        DemoRoute.validateMapName(mapName);
        Path file = directory.resolve(mapName + CUSTOM_SUFFIX);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 4096) {
            throw new IOException("自定义车位文件无效");
        }
        SavedBay saved = GSON.fromJson(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), SavedBay.class);
        if (saved == null || saved.bay == null || !mapName.equals(saved.bay.mapName)) {
            throw new IOException("自定义车位与地图不匹配");
        }
        saved.bay = saved.bay.aligned();
        saved.mapMatches = matches(directory.resolve(mapName + ".yaml"), saved.yamlSha256)
                && matches(directory.resolve(mapName + ".pgm"), saved.pgmSha256);
        return saved;
    }

    public static SavedBay saveCustom(Path directory, ParkingBay bay) throws IOException {
        ParkingBay aligned = bay.aligned();
        SavedBay saved = new SavedBay();
        saved.bay = aligned;
        saved.yamlSha256 = hash(directory.resolve(aligned.mapName + ".yaml"));
        saved.pgmSha256 = hash(directory.resolve(aligned.mapName + ".pgm"));
        saved.mapMatches = true;
        writeAtomically(directory, directory.resolve(aligned.mapName + CUSTOM_SUFFIX),
                GSON.toJson(saved).getBytes(StandardCharsets.UTF_8));
        return saved;
    }

    public static Route customRoute(ParkingBay bay) {
        ParkingBay aligned = bay.aligned();
        Route route = new Route();
        route.id = CUSTOM_ROUTE_ID;
        route.mapName = aligned.mapName;
        route.name = "自定义回车位";
        if (aligned.steps != null) {
            route.fixedEntry = true;
            route.segments = new Segment[aligned.steps.length];
            double[] pose = aligned.access;
            for (int i = 0; i < aligned.steps.length; i++) {
                ParkingBay.Step step = aligned.steps[i];
                Segment segment = new Segment();
                segment.mode = step.rotation() ? "rotate" : step.lateral() ? "shift" : step.mode;
                segment.action = step.rotation() ? (step.signed() > 0 ? "左旋" : "右旋") :
                        step.lateral() ? (step.signed() > 0 ? "左移" : "右移") : step.signed() > 0 ? "前进" : "倒车";
                segment.action += " " + step.value + (step.rotation() ? "°" : " m");
                segment.distanceM = step.rotation() ? 0 : step.value;
                segment.turnDeg = step.rotation() ? step.signed() : 0;
                int count = (int) Math.ceil(step.value / (step.rotation() ? 2 : 0.05));
                segment.points = new double[count + 1][];
                for (int j = 0; j <= count; j++) segment.points[j] = step.at(pose, (double) j / count);
                pose = segment.points[count];
                route.segments[i] = segment;
            }
            return route;
        }
        Segment out = straightSegment(aligned.parking, aligned.staging, "直行出库", "forward");
        Segment back = straightSegment(aligned.staging, aligned.parking, "直线回车位", "reverse");
        if (aligned.accessLeftM != 0) {
            route.accessSegment = straightSegment(aligned.accessPose(), aligned.staging, "接入点横移对准", "lateral");
        }
        route.segments = new Segment[]{out, back};
        return route;
    }

    private static Segment straightSegment(double[] from, double[] to, String action, String mode) {
        Segment segment = new Segment();
        segment.action = action;
        segment.mode = mode;
        segment.distanceM = Math.hypot(to[0] - from[0], to[1] - from[1]);
        int last = Math.max(1, Math.min(1000, (int) Math.ceil(segment.distanceM / 0.05)));
        segment.points = new double[last + 1][];
        for (int i = 0; i <= last; i++) {
            double ratio = (double) i / last;
            segment.points[i] = new double[]{from[0] + (to[0] - from[0]) * ratio,
                    from[1] + (to[1] - from[1]) * ratio, from[2]};
        }
        return segment;
    }

    public static Map<String, Object> read(Path directory, String mapName) throws IOException {
        return state(directory, mapName, null);
    }

    public static Map<String, Object> save(Path directory, String mapName, String routeId) throws IOException {
        if (routeId == null || routeId.isEmpty()) throw new IllegalArgumentException("请选择回库路线");
        return state(directory, mapName, routeId);
    }

    public static Route readSavedRoundTrip(Path directory, String mapName) throws IOException {
        Map<String, Object> state = read(directory, mapName);
        if (state == null || !LIVE_ROUTE_ID.equals(state.get("savedRouteId"))) {
            throw new IllegalArgumentException("请先保存浅停演示往返路线");
        }
        if (!Boolean.TRUE.equals(state.get("mapMatches"))) {
            throw new IllegalArgumentException("地图内容与离线验算版本不一致");
        }
        for (Route route : (Route[]) state.get("routes")) {
            if (LIVE_ROUTE_ID.equals(route.id)) return route;
        }
        throw new IOException("缺少往返路线");
    }

    private static Map<String, Object> state(Path directory, String mapName, String requestedId) throws IOException {
        DemoRoute.validateMapName(mapName);
        Route[] routes = new Route[RESOURCES.length];
        for (int i = 0; i < routes.length; i++) {
            try (InputStream input = ParkingRouteStore.class.getResourceAsStream(RESOURCES[i])) {
                if (input == null) throw new IOException("回库路线资源缺失");
                routes[i] = GSON.fromJson(new InputStreamReader(input, StandardCharsets.UTF_8), Route.class);
            }
        }
        Route route = routes[0];
        if (!route.mapName.equals(mapName)) {
            if (requestedId != null) throw new IllegalArgumentException("回库路线与所选地图不匹配");
            return null;
        }

        Path selectionFile = directory.resolve(mapName + SUFFIX);
        boolean mapMatches = matches(directory.resolve(mapName + ".yaml"), route.yamlSha256)
                && matches(directory.resolve(mapName + ".pgm"), route.pgmSha256);
        String savedRouteId = null;
        if (requestedId != null) {
            boolean available = false;
            for (Route preset : routes) if (preset.id.equals(requestedId)) available = true;
            if (!available) throw new IllegalArgumentException("回库路线版本已变化，请重新打开");
            if (!mapMatches) throw new IllegalArgumentException("地图内容与离线验算版本不一致");
            writeAtomically(directory, selectionFile, selectionBytes(requestedId));
            savedRouteId = requestedId;
        } else if (Files.isRegularFile(selectionFile, LinkOption.NOFOLLOW_LINKS) && Files.size(selectionFile) < 256) {
            byte[] saved = Files.readAllBytes(selectionFile);
            for (Route preset : routes) if (MessageDigest.isEqual(saved, selectionBytes(preset.id))) savedRouteId = preset.id;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("routes", routes);
        result.put("mapMatches", mapMatches);
        result.put("savedRouteId", savedRouteId);
        return result;
    }

    private static byte[] selectionBytes(String routeId) {
        return (GSON.toJson(new Selection(routeId)) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static boolean matches(Path file, String expected) throws IOException {
        return expected != null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && expected.equals(hash(file));
    }

    static void writeAtomically(Path directory, Path destination, byte[] data) throws IOException {
        Path temp = Files.createTempFile(directory, ".parking-route-", ".tmp");
        try {
            Files.write(temp, data);
            Files.move(temp, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public static String savedRevision(Path directory, String mapName) throws IOException {
        DemoRoute.validateMapName(mapName);
        return hash(directory.resolve(mapName + CUSTOM_SUFFIX));
    }

    static String hash(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            StringBuilder actual = new StringBuilder(64);
            for (byte value : digest.digest()) {
                actual.append(Character.forDigit((value & 0xff) >>> 4, 16));
                actual.append(Character.forDigit(value & 0xf, 16));
            }
            return actual.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
