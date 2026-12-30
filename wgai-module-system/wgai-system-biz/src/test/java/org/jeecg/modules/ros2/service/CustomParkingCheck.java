package org.jeecg.modules.ros2.service;

import org.jeecg.modules.ros2.controller.MapController;
import org.jeecg.modules.ros2.controller.NavigationController;
import org.jeecg.modules.ros2.model.ParkingBay;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Collection;
import java.util.Map;

import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.check;

/** Uses a temporary occupancy grid. No ROS service or vehicle is contacted. */
public final class CustomParkingCheck {
    private static final class Maps extends MapController {
        final Path directory;
        Maps(Path directory) { this.directory = directory; }
        @Override protected Path customParkingDirectory() { return directory; }
        @Override public double getGlobalFootprintPadding() { return 0.15; }
    }

    private static ParkingBay bay(double x, double y, double yaw, double sx, double sy, double syaw) {
        ParkingBay bay = new ParkingBay();
        bay.mapName = "test";
        bay.parking = new double[]{x, y, yaw};
        bay.staging = new double[]{sx, sy, syaw};
        return bay;
    }

    private static void put(Object target, String name, Object value) throws Exception {
        Field field = MapController.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("custom-parking-check");
        Path yaml = directory.resolve("test.yaml");
        Path pgm = directory.resolve("test.pgm");
        Path savedFile = directory.resolve("test" + ParkingRouteStore.CUSTOM_SUFFIX);
        try {
            Files.write(yaml, ("image: test.pgm\nresolution: 0.05\norigin: [-10, -10, 0]\n"
                    + "negate: 0\noccupied_thresh: 0.65\nfree_thresh: 0.196\n").getBytes(StandardCharsets.UTF_8));
            byte[] header = "P5\n400 400\n255\n".getBytes(StandardCharsets.US_ASCII);
            byte[] pixels = new byte[400 * 400];
            Arrays.fill(pixels, (byte) 255);
            Files.write(pgm, header);
            Files.write(pgm, pixels, StandardOpenOption.APPEND);
            Maps maps = new Maps(directory);
            put(maps, "loadedMapName", "test");
            DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
            double[] reverseLimit={2};
            beans.registerSingleton("maneuver", new ManeuverService() {
                @Override public java.util.List<ParkingPreview.Leg> nav2Preview(ParkingRouteStore.Route route, double[] goal) {
                    return ParkingPreview.combine(route, "Nav2 全局规划", new double[][]{route.entry(),goal},
                            new double[][]{goal,route.entry()});
                }
                @Override public double parkingRotationRadius(double pad) { return 3.5; }
                @Override public double latticeTurnMargin(double pad) { return Math.max(.5,pad); }
                @Override public boolean allowsParkingShift(double distance) { return Math.abs(distance) <= 1; }
                @Override public boolean allowsParkingReverse(double distance) { return distance <= 2.0 + 1e-9; }
                @Override public boolean allowsFixedReverse(double distance) { return distance <= reverseLimit[0] + 1e-9; }
            });
            put(maps, "demoManeuvers", beans.getBeanProvider(ManeuverService.class));

            org.jeecg.modules.ros2.service.ParkingBoxPlanner box=new ParkingBoxPlanner();
            box.mapName="test";box.box=new double[]{-1.4,-3.4,1.8,3.4};
            reject(()->maps.recognizeParking(box),"平行库边");
            for(double deg:new double[]{90,-90,0,26,-151}) {
                double yaw=Math.toRadians(deg), c=Math.cos(yaw),s=Math.sin(yaw);
                double w=1.65*Math.abs(s)+3.35*Math.abs(c),h=1.65*Math.abs(c)+3.35*Math.abs(s);
                box.box=new double[]{.18-w,-h,.18+w,h};
                for(int y=0;y<400;y++) for(int x=0;x<400;x++) {
                    double a=(x+.5)*.05-10,b=(y+.5)*.05-10,u=a*c+b*s,v=b*c-a*s;
                    pixels[(399-y)*400+x]=(byte)((Math.abs(v)<1.65 && Math.abs(u+3.25)<.08
                            || Math.abs(Math.abs(v)-1.55)<.08 && u>=-3.25 && u<2.4)?0:255);
                }
                Files.write(pgm,header);Files.write(pgm,pixels,StandardOpenOption.APPEND);
                reverseLimit[0]=2;
                reject(()->maps.recognizeParking(box),"连续倒车");
                reverseLimit[0]=12;
                Map<String,Object> detection=maps.recognizeParking(box);
                ParkingBay bay=(ParkingBay)detection.get("bay");
                double[] center=NarrowPassages.center(bay.parking);
                check(Math.abs(-s*center[0]+c*center[1])<.08,"wall centring");
                check(Math.abs(NavigationGeometry.wrap(bay.parking[2]-yaw))<.04,"outward heading "+deg);
                check(bay.distanceM()>5 && bay.distanceM()<7 && Boolean.TRUE.equals(detection.get("clear")),"outside access");
                check(!Files.exists(savedFile),"box must never save or drive");
                if(deg==90) {
                    maps.saveCustomParking(bay);
                    ParkingRoundTripCheck.runRecognized(maps.readSavedCustomParkingRoute("test"),directory);
                    Files.delete(savedFile);
                    pixels[(399-320)*400+240]=(byte)205;
                    Files.write(pgm,header);Files.write(pgm,pixels,StandardOpenOption.APPEND);
                    reject(()->maps.recognizeParking(box),"旋转净空");
                }
            }
            System.out.println("PASS box: signed headings, rotated bays, offset centre, long approach, blind reverse limit and unknown cells");
            reverseLimit[0]=2;
            Arrays.fill(pixels,(byte)255);
            Files.write(pgm,header);Files.write(pgm,pixels,StandardOpenOption.APPEND);

            ParkingBay entry = new ParkingBay();
            entry.mapName = "test";
            entry.access = new double[]{0, 0, 0};
            entry.steps = new ParkingBay.Step[]{step("forward", 1), step("left", 0.5), step("reverse", 1)};
            entry.parking = new double[]{100,100,0};
            maps.saveCustomParking(entry);
            ParkingRouteStore.Route saved = maps.readSavedCustomParkingRoute("test");
            check(saved.fixedEntry && saved.segments.length == 3 && saved.parked()[0] == 0 &&
                    saved.parked()[1] == 0.5, "Reconstruct entry from commands, never trust submitted parking pose");
            put(maps, "obstacleGuardService", new ObstacleGuardService());
            put(maps, "turnRadiusFactor", 1.2);
            byte[] before = Files.readAllBytes(savedFile);
            double[] destination = {5, 1, 0};
            Map<String,Object> previewResult = maps.previewParkingDemo("test", destination);
            check(!maps.matchesNav2Preview((String)previewResult.get("revision"), "test", destination),
                    "Static estimates never authorize a real demonstration");
            Map<String,Object> online = maps.previewNav2Demo("test", destination);
            String ticket = (String)online.get("revision");
            check("nav2".equals(online.get("source")) && maps.matchesNav2Preview(ticket, "test",destination)
                    && !maps.matchesNav2Preview(ticket,"test",new double[]{5,1,0.1}), "Ticket bound to Nav2 destination");
            java.util.List<?> legs = (java.util.List<?>)previewResult.get("legs");
            check(legs.size() == 8, "Three exit, two estimated, three inbound legs");
            double[] previous = saved.parked();
            for (Object item : legs) {
                ParkingPreview.Leg leg = (ParkingPreview.Leg)item;
                check(Arrays.equals(previous, leg.points[0]), "Preview legs connect");
                previous = leg.points[leg.points.length - 1];
                if ("前往终点".equals(leg.phase)) check(Arrays.equals(previous,destination), "Exact destination");
                if ("返回接入点".equals(leg.phase)) check(Arrays.equals(previous,saved.entry()), "Exact access");
            }
            check(Arrays.equals(previous,saved.parked()) && Arrays.equals(before,Files.readAllBytes(savedFile)),
                    "Closed loop and no saved route changes");
            check(!previewResult.get("revision").equals(maps.parkingPreviewRevision("test",new double[]{4,1,0})),
                    "Destination change invalidates preview");
            reject(() -> maps.previewParkingDemo("test",new double[]{9.9,0,0}), "终点车身");
            ParkingPreview separated = new ParkingPreview(1.61, pose -> pose[0] < 0.01 && pose[0] > -0.01
                    || pose[0] > 3, distance -> distance <= 2);
            reject(() -> separated.plan(saved, destination), "去程");
            // Repeated straight-line retraces must not bypass the 2 m reversing limit.
            ParkingPreview noReturn = new ParkingPreview(1.61, pose -> pose[0] <= 5.001 && Math.abs(pose[1]) < 0.001,
                    distance -> distance <= 2);
            reject(() -> noReturn.plan(saved, new double[]{5,0,0}), "返程");
            // A cell 2.45 m to the side is inside the old circle, outside a 5° turn, inside a 90° turn.
            double[] chassis=NarrowPassages.center(entry.access);
            int wall=(399-(int)Math.floor((chassis[1]+2.45+10)/.05))*400+(int)Math.floor((chassis[0]+10)/.05);
            pixels[wall]=0;
            Files.write(pgm,header);Files.write(pgm,pixels,StandardOpenOption.APPEND);
            entry.steps = new ParkingBay.Step[]{step("turnLeft",5)};
            check(Boolean.TRUE.equals(maps.checkCustomParking(entry).get("clear")),"small fixed turn beside wall");
            entry.steps = new ParkingBay.Step[]{step("turnLeft",90)};
            check(Boolean.FALSE.equals(maps.checkCustomParking(entry).get("clear")),"large turn crosses wall");
            pixels[wall]=(byte)205;
            Files.write(pgm,header);Files.write(pgm,pixels,StandardOpenOption.APPEND);
            check(Boolean.FALSE.equals(maps.checkCustomParking(entry).get("clear")),"turn crosses unknown cell");
            pixels[wall]=(byte)255;
            Files.write(pgm,header);Files.write(pgm,pixels,StandardOpenOption.APPEND);
            entry.steps = new ParkingBay.Step[]{step("turnLeft", 90), step("turnRight", 90)};
            check(Boolean.TRUE.equals(maps.checkCustomParking(entry).get("clear")), "Rotation sweep clear");
            ParkingRouteStore.Route turning = ParkingRouteStore.customRoute(entry);
            ParkingRouteStore.Segment[] exit = turning.exitSegments();
            check(exit[0].turnDeg == 90 && exit[1].turnDeg == -90, "Inverse angle and segment order");
            for (int i = 0; i < exit.length; i++) {
                double[][] original = turning.segments[exit.length-1-i].points;
                for (int j = 0; j < original.length; j++) {
                    check(Arrays.equals(exit[i].points[j], original[original.length-1-j]), "All exit poses preserve yaw");
                }
            }
            double[] back = entry.aligned().parking;
            check(Math.hypot(back[0], back[1]) < 1e-8 && Math.abs(back[2]) < 1e-8, "Inverse rotation at chassis");
            entry.steps = new ParkingBay.Step[]{step("forward", 1.2), step("forward", 1)};
            Map<String,Object> inboundOnly = maps.checkCustomParking(entry);
            check(Boolean.TRUE.equals(inboundOnly.get("clear")) &&
                    String.valueOf(inboundOnly.get("exitWarning")).contains("累计倒车"), "Warn before saving inbound-only route");
            entry.steps = new ParkingBay.Step[]{step("reverse", 1.2), step("reverse", 1)};
            reject(() -> maps.checkCustomParking(entry), "累计倒车");
            entry.steps = new ParkingBay.Step[]{step("bad", 1)};
            reject(() -> maps.checkCustomParking(entry), "动作无效");
            Files.delete(savedFile);
            ParkingBay draft = bay(0, 0, Math.PI / 2, 0.08, 1.75, Math.PI / 2 + 0.03);
            ParkingBay single = bay(0, 0, Math.PI / 2, 0, 0, 0);
            single.staging = null;
            reverseLimit[0]=20;
            java.util.List<Map<String,Object>> nearby = maps.nearbyParking(single);
            check(!nearby.isEmpty() && single.staging == null && single.parking[0] == 0 && single.parking[1] == 0
                    && !Files.exists(savedFile), "Nearby choices do not change or save the draft");
            for (Map<String,Object> option : nearby) {
                ParkingBay choice = (ParkingBay) option.get("bay");
                check(choice.parking[2] == single.parking[2] && Math.hypot(choice.parking[0], choice.parking[1]) <= .50001
                        && option.get("route") != null && Boolean.TRUE.equals(maps.checkCustomParking(choice).get("clear")),
                        "Only checked straight entries with original heading");
            }
            double autoDistance=(Double)maps.recalculateParking(single).get("distanceM");
            check(autoDistance>2 && autoDistance<3,"nearest open staging instead of ceiling");
            NavigationController controller = new NavigationController();
            put(maps,"stateLatticeEnabled",true);
            int[] attempts={0};
            ManeuverService approach = new ManeuverService(){
                @Override public double[][] previewParkingEntry(Map<String,Object> candidate) throws Exception {
                    if (++attempts[0]==1) throw new java.io.IOException("blocked first approach");
                    ParkingBay selected=(ParkingBay)candidate.get("bay");
                    return new double[][]{selected.accessPose()};
                }
            };
            for (String field:new String[]{"mapController","maneuverService"}) {
                Field dependency=NavigationController.class.getDeclaredField(field);
                dependency.setAccessible(true);
                dependency.set(controller,field.equals("mapController")?maps:approach);
            }
            Object checked=controller.recalculateParking(single).getResult();
            check(checked instanceof Map && attempts[0]==2,"failed entry retries outward");
            ParkingBay selected=(ParkingBay)((Map<?,?>)checked).get("bay");
            check(Math.abs(selected.distanceM()-autoDistance-.5)<1e-6 &&
                    Arrays.equals(selected.parking,single.parking) && !Files.exists(savedFile),
                    "only staging moves, no automatic save");
            int[] configAttempts={0};
            ManeuverService misconfigured = new ManeuverService() {
                @Override public double[][] previewParkingEntry(Map<String,Object> candidate) throws Exception {
                    configAttempts[0]++;
                    throw new ParkingControllerUnavailable(new IllegalStateException("missing controller plugin"));
                }
            };
            Field serviceField=NavigationController.class.getDeclaredField("maneuverService");
            serviceField.setAccessible(true);
            serviceField.set(controller,misconfigured);
            Map<?,?> refused=(Map<?,?>)controller.recalculateParking(single).getResult();
            check(configAttempts[0]==1 && !refused.containsKey("approach")
                    && refused.get("approachWarning").toString().contains("missing controller plugin")
                    && !Files.exists(savedFile),"controller errors must not trigger alternate entrances");
            reverseLimit[0]=2;
            Map<String, Object> preview = maps.recalculateParking(single);
            check(preview.get("route") != null && !Files.exists(savedFile)
                    && Math.abs((Double) preview.get("distanceM") - 2.0) < 1e-8, "Preview from parking pose only");
            Map<String, Object> clear = maps.checkCustomParking(draft);
            ParkingBay aligned = (ParkingBay) clear.get("bay");
            check(Boolean.TRUE.equals(clear.get("clear")) && Math.abs(aligned.staging[0]) < 1e-9,
                    "Free corridor and projection onto the parking centreline");
            check(maps.saveCustomParking(draft).mapMatches, "Save validated route against map revision");
            ParkingRouteStore.Route route = maps.readSavedCustomParkingRoute("test");
            check(ParkingRouteStore.CUSTOM_ROUTE_ID.equals(route.id) && route.segments[1].distanceM <= 2,
                    "Only the scoped saved route feeds the existing live path");
            double[][] reverse = route.segments[1].points;
            check(Math.abs(reverse[0][1] - 1.75) < 1e-9 && Math.abs(reverse[reverse.length - 1][1]) < 1e-9,
                    "Reverse direction from staging to parking");

            check(route.accessSegment == null, "Legacy route retains direct entry");
            draft.accessLeftM = 1.1;
            reject(() -> maps.saveCustomParking(draft), "平移上限");
            draft.accessLeftM = 0.8;
            maps.saveCustomParking(draft);
            ParkingRouteStore.Route legacy = maps.readSavedCustomParkingRoute("test");
            ParkingRouteStore.Segment access = legacy.accessSegment;
            ParkingRouteStore.Segment[] legacyExit = legacy.exitSegments();
            check(legacyExit.length == 2 && "forward".equals(legacyExit[0].mode) && "shift".equals(legacyExit[1].mode)
                    && Arrays.equals(legacyExit[1].points[legacyExit[1].points.length - 1], legacy.entry()),
                    "Legacy exit ignores preview and ends at the original access point");
            check(Math.abs(access.points[0][0] + 0.8) < 1e-8 &&
                    Math.abs(access.points[access.points.length - 1][0]) < 1e-8, "Saved lateral access joins reverse");
            int side = (399 - 220) * 400 + 164;
            pixels[side] = 0;
            Files.write(pgm, header);
            Files.write(pgm, pixels, StandardOpenOption.APPEND);
            reject(() -> maps.saveCustomParking(draft), "压到");
            draft.accessLeftM = 0;
            check(Boolean.TRUE.equals(maps.checkCustomParking(draft).get("clear")), "Side obstacle outside reverse");
            pixels[side] = (byte) 255;
            // Cell centred at (0.025, 1.775) is inside the swept rectangle and is unknown.
            pixels[(399 - 235) * 400 + 200] = (byte) 205;
            Files.write(pgm, header);
            Files.write(pgm, pixels, StandardOpenOption.APPEND);
            Map<String, Object> blocked = maps.checkCustomParking(draft);
            check(Boolean.FALSE.equals(blocked.get("clear")) && !((Collection<?>) blocked.get("blocked")).isEmpty(),
                    "Unknown cells are blocked by the custom route check");
            check(!maps.readCustomParking("test").mapMatches, "Map edit invalidates the saved revision");
            Map<String, Object> shorter = maps.recalculateParking(single);
            check((Double) shorter.get("distanceM") < 1.11 && shorter.get("route") != null,
                    "Shorten the new approach before the unknown cell");
            reject(() -> maps.saveCustomParking(draft), "压到");
            reject(() -> maps.readSavedCustomParkingRoute("test"), "地图已变化");
            maps.saveCustomParking((ParkingBay) shorter.get("bay"));
            check(maps.readSavedCustomParkingRoute("test").segments[1].distanceM < 1.11,
                    "Edited map uses the newly validated route");
            single.parking[1] = 1.75;
            check(maps.recalculateParking(single).get("route") == null, "Blocked parking pose cannot generate a route");
            single.mapName = "other";
            reject(() -> maps.recalculateParking(single), "请先加载");
            reject(() -> maps.checkCustomParking(bay(0, 0, 0, 2.1, 0, 0)), "倒车");
            reject(() -> maps.checkCustomParking(bay(0, 0, 0, 1.4, 0.2, 0)), "中线");
            reject(() -> maps.checkCustomParking(bay(0, 0, 0, 1.4, 0, Math.PI)), "同向");
            check(Boolean.FALSE.equals(maps.checkCustomParking(bay(8.9, 0, 0, 9.8, 0, 0)).get("clear")),
                    "Part of the padded body leaving the map blocks the route");
        } finally {
            Files.deleteIfExists(savedFile);
            Files.deleteIfExists(pgm);
            Files.deleteIfExists(yaml);
            Files.delete(directory);
        }
        System.out.println("PASS custom parking geometry, full map sweep, save/reload, stale map, unknown cells, heading and reverse limit");
    }

    private static ParkingBay.Step step(String mode, double value) {
        ParkingBay.Step step = new ParkingBay.Step();
        step.mode = mode;
        step.value = value;
        return step;
    }

    private interface Operation { void run() throws Exception; }

    private static void reject(Operation operation, String message) throws Exception {
        try {
            operation.run();
            throw new AssertionError("Operation should have been rejected");
        } catch (IllegalArgumentException e) {
            check(e.getMessage().contains(message), e.getMessage());
        }
    }
}
