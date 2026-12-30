package org.jeecg.modules.ros2.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.check;
import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.set;

/** Exercises the production route state machine with no ROS socket or PLC connection. */
public final class ParkingRoundTripCheck {
    private static final double[] PARKED = {0.85, 1.0, Math.PI / 2};
    private static final double[] STAGING = {0.85, 2.89, Math.PI / 2};

    private static final class Bridge extends ROS2BridgeService {
        volatile double[] pose = PARKED;
        double[][] lattice;
        int plans;
        @Override double[][] previewLattice(double[] from,double[] to,String label) {
            plans++;
            check(NarrowPassages.distance(to,lattice[2])<.001,"goal is the outside staging point");
            return lattice;
        }
        volatile double mapJump;
        volatile CompletableFuture<Integer> pending;
        final List<JsonObject> paths = Collections.synchronizedList(new ArrayList<>());
        int cancelled;

        @Override public boolean isConnected() { return true; }
        @Override public boolean isNavMode() { return true; }
        @Override public double[] getOdomPose(long age) { return pose; }
        @Override public double[] getEstimatedMapPose() { return pose; }
        @Override public AmclSample getAmclSample() { return sample(1); }
        @Override public AmclSample refreshAmclSample(AmclSample sample) { return sample; }
        @Override public List<AmclSample> getAmclSamplesAfter(long sequence) {
            return Arrays.asList(sample(sequence + 1), sample(sequence + 2), sample(sequence + 3));
        }
        @Override public boolean cancelAllNavGoals() { return true; }
        @Override public void cancelParkingPath() { cancelled++; if(pending!=null) pending.complete(5); }
        @Override public boolean hasOutstandingParkingPath() { return pending != null && !pending.isDone(); }
        @Override public CompletableFuture<Integer> followParkingPath(JsonObject args) {
            CompletableFuture<Integer> future = new CompletableFuture<>();
            pending = future;
            paths.add(args);
            return future;
        }
        boolean precisePlugin;
        boolean collisionEnabled = true;
        double preciseTolerance = .08;
        @Override public JsonObject callService(String name, String type, JsonObject request, long timeout) {
            JsonObject response = new JsonObject();
            if ("/controller_server/get_parameters".equals(name)) {
                if (request.getAsJsonArray("names").size() == 1) {
                    JsonObject plugin = new JsonObject();
                    JsonArray names = new JsonArray();
                    names.add("general_goal_checker");
                    if (precisePlugin) names.add("approach_goal_checker");
                    String key = request.getAsJsonArray("names").get(0).getAsString();
                    if ("goal_checker_plugins".equals(key)) plugin.add("string_array_value", names);
                    else {
                        check(precisePlugin && "approach_goal_checker.xy_goal_tolerance".equals(key), "read only loaded plugin");
                        plugin.addProperty("double_value", preciseTolerance);
                    }
                    JsonArray list = new JsonArray();
                    list.add(plugin);
                    response.add("values", list);
                    return response;
                }
                JsonArray values = new JsonArray();
                for (int i = 0; i < 2; i++) {
                    JsonObject enabled = new JsonObject();
                    enabled.addProperty("bool_value", i == 0 || collisionEnabled);
                    values.add(enabled);
                }
                JsonObject tolerance = new JsonObject();
                tolerance.addProperty("double_value", 0.3);
                values.add(tolerance);
                response.add("values", values);
            }
            return response;
        }
        AmclSample sample(long sequence) {
            double[] map = pose.clone();
            map[0] += mapJump;
            return new AmclSample(sequence, System.currentTimeMillis(), map, pose);
        }
    }

    private static final class Hardware extends NavigationRuntimeCheck.Hardware {
        Bridge bridge;
        int shifts;
        volatile int autoStops;
        @Override public void sendVelocity(double linear, double angular, boolean auto) {
            if (auto && linear == 0 && angular == 0) autoStops++;
            super.sendVelocity(linear, angular, auto);
        }
        @Override public void beginManeuver() {}
        @Override boolean stopAndRestoreManeuver() { return true; }
        @Override void maneuverDrive(ManeuverKind kind, int dir, int rpm, Runnable beforeDrive) {
            beforeDrive.run();
            if (bridge.lattice!=null) {
                check(direction==0 && dir==1,"no drive or reversal while aligning");
                if(kind==ManeuverKind.LATERAL) {
                    shifts++;
                    bridge.pose=bridge.lattice[1];
                } else {
                    check(shifts==1 && bridge.paths.isEmpty(),"shift -> rotate -> reverse");
                    if(Math.abs(bridge.pose[2])<.001) obstructed=true;
                    double[] center=NarrowPassages.center(bridge.pose);
                    bridge.pose=CornerPlannerCheck.radar(center[0],center[1],
                            Math.min(Math.PI/2,bridge.pose[2]+Math.PI/12));
                }
                return;
            }
            check(kind == ManeuverKind.LATERAL && direction == 0, "Exclusive lateral movement");
            shifts++;
            bridge.pose = dir == 1 ? new double[]{0.25, 2.89, Math.PI / 2} : STAGING;
        }
        @Override public boolean hasFreshFeedback(){return true;}
        @Override public PlcStatus readStatus(){PlcStatus p=new PlcStatus();p.setSampledAtMs(System.currentTimeMillis());return p;}
        volatile boolean obstructed;
        volatile boolean reverseAllowed = true;
        double reverseLimit = 2;
        volatile FixedReverse issued;
        @Override boolean allowsFixedReverse(double d){ return reverseAllowed && d<=10; }
        @Override synchronized void startFixedReverse(FixedReverse budget) throws Exception {
            super.startFixedReverse(budget);
            issued=budget;
        }
        volatile Integer direction;
        @Override public boolean isPlcWritable() { return true; }
        @Override public double getObstacleStopDistance() { return 0.5; }
        @Override public boolean isObstacleOverride() { return obstructed; }
        @Override boolean allowsParkingReverse(double distance) { return reverseAllowed && distance <= reverseLimit; }
        @Override synchronized void setParkingPathDirection(Integer next) { direction = next; }
    }

    private static final class Fixture implements AutoCloseable {
        final Bridge bridge = new Bridge();
        final Hardware hardware = new Hardware();
        final List<double[]> goals = new ArrayList<>();
        final NavigationRuntimeCheck.Nav nav = new NavigationRuntimeCheck.Nav() {
            @Override public void sendNavigationGoal(Double x, Double y, Double theta) {
                Fixture.this.goals.add(new double[]{x, y, theta});
                super.sendNavigationGoal(x, y, theta);
            }
        };
        final NavigationRuntimeCheck.Push push = new NavigationRuntimeCheck.Push();
        final ManeuverService service;
        final ParkingRouteStore.Route route = new ParkingRouteStore.Route();

        Fixture() throws Exception {
            NavigationRuntimeCheck.Map map = new NavigationRuntimeCheck.Map() {
                @Override public String navigationMapName() { return "warehouse"; }
            };
            service = NavigationRuntimeCheck.service(bridge, map, hardware, nav, push);
            hardware.bridge = bridge;
            set(service, "lateralMaxM", 1.0);
            set(service, "lateralTolM", 0.05);
            set(service, "enabled", true);
            set(service, "timeoutMs", 5000L);
            set(service, "localizationCheckTimeoutMs", 1000L);
            // This fixture does not start the ROS listener. Simulate a new cloud
            // in the direction requested by the current fixed segment.
            Method reverse=ManeuverService.class.getDeclaredMethod("reverseMotion");
            reverse.setAccessible(true);
            set(service, "guard", new ObstacleGuardService() {
                @Override boolean isReverseFrame() {
                    try { return (Boolean)reverse.invoke(service); }
                    catch(ReflectiveOperationException e) { throw new AssertionError(e); }
                }
                @Override public double getLeftClearanceM() { return 3; }
                @Override public double getRightClearanceM() { return 3; }
                @Override public long getAgeMs() { return 0; }
                @Override public long getLastUpdateMs(){return System.currentTimeMillis();}
            });
            route.mapName = "warehouse";
            route.segments = new ParkingRouteStore.Segment[]{segment(PARKED, STAGING), segment(STAGING, PARKED)};
            route.segments[0].mode = "forward";
            route.segments[1].mode = "reverse";
        }

        private static ParkingRouteStore.Segment segment(double[] start, double[] end) {
            ParkingRouteStore.Segment segment = new ParkingRouteStore.Segment();
            segment.distanceM = Math.hypot(end[0]-start[0], end[1]-start[1]);
            segment.points = new double[][]{start, end};
            return segment;
        }

        boolean phase(String expected) {
            synchronized (push.events) {
                return push.events.stream().anyMatch(event -> expected.equals(event.getString("phase")));
            }
        }

        void notifyArrival() throws Exception {
            Method handler = ManeuverService.class.getDeclaredMethod("onNavTerminal", int.class, long.class);
            handler.setAccessible(true);
            handler.invoke(service, 4, System.currentTimeMillis() * 1_000_000L);
        }

        @Override public void close() { service.destroy(); }
    }

    private static void await(BooleanSupplier ready) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
        check(ready.getAsBoolean(), "Timed out waiting for parking route");
    }

    private static double pathY(JsonObject goal, int position) {
        return goal.getAsJsonObject("path").getAsJsonArray("poses").get(position).getAsJsonObject()
                .getAsJsonObject("pose").getAsJsonObject("position").get("y").getAsDouble();
    }

    static void runRecognized(ParkingRouteStore.Route route,java.nio.file.Path dir)throws Exception {
        try(Fixture f=new Fixture()) {
            NavigationRuntimeCheck.Map map=new NavigationRuntimeCheck.Map(){
                public boolean stateLatticeEnabled(){return true;}
                public String navigationMapName(){return route.mapName;}
                public java.nio.file.Path passageDirectory(){return dir;}
                public boolean knownFreeSweep(double[][] p){return true;}
                public String staticMapBlockedCircle(double x,double y,double r){return null;}
            };
            set(f.service,"mapController",map);
            set(f.service,"corridorShift",true);
            set(f.service,"corridorShiftMaxM",.6);
            set(f.service,"yawTolDeg",2d);
            set(f.service,"obstacleWaitS",.2);
            // Simulate fresh unobstructed returns while the hardware double injects a stop.
            RotationSafetyService turns=new RotationSafetyService(){
                int frames;
                @Override java.util.Map<String,Object> checkTurn(double radians,double pad) {
                    if (++frames<=2) return Collections.singletonMap("coverageInsufficient",true);
                    double[] pose=f.bridge.pose,xy=NarrowPassages.center(pose);
                    java.nio.ByteBuffer cloud=java.nio.ByteBuffer.allocate(360*12).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    for(int i=0;i<360;i++) {
                        double a=Math.toRadians(i+.5);
                        cloud.putFloat((float)(xy[0]+8*Math.cos(a))).putFloat((float)(xy[1]+8*Math.sin(a))).putFloat(1);
                    }
                    updateFromCloud(cloud.array(),12,360,0,4,8,pose[0],pose[1],pose[2]);
                    return super.checkTurn(radians,pad);
                }
            };
            for(Object[] value:new Object[][]{{"safetyMarginM",.5},{"vehicleHeightM",2.3},
                    {"cloudWindowMs",1000L},{"minCoverage",.8}}) {
                java.lang.reflect.Field field=RotationSafetyService.class.getDeclaredField((String)value[0]);
                field.setAccessible(true);
                field.set(turns,value[1]);
            }
            set(f.service,"rotationSafety",turns);
            double[] c=NarrowPassages.center(route.entry());
            f.bridge.pose=CornerPlannerCheck.radar(c[0],c[1]-.4,0);
            f.bridge.lattice=new double[][]{f.bridge.pose,CornerPlannerCheck.radar(c[0],c[1],0),route.entry()};
            f.service.startParkingRoute(route,true);
            await(()->f.hardware.obstructed || !f.service.isRunning());
            await(()->{
                synchronized(f.push.events) {
                    return f.push.events.stream().anyMatch(e->"waiting".equals(e.getString("obstacleState"))) || !f.service.isRunning();
                }
            });
            check(f.bridge.paths.isEmpty() && f.service.isRunning() && f.hardware.direction==0,
                    "rotation must hold before reversing "+f.push.events);
            synchronized(f.push.events) {
                check(f.push.events.stream().anyMatch(e->e.getString("message").contains("等待新点云")),
                        "hold on insufficient coverage before fixed rotation");
            }
            f.hardware.obstructed=false;
            await(()->!f.bridge.paths.isEmpty() || !f.service.isRunning());
            check(f.bridge.paths.size()==1 && f.hardware.shifts==1 && f.hardware.direction==-1
                    && Math.abs(f.bridge.pose[2]-Math.PI/2)<.01 && f.hardware.issued.length>5,
                    "must align before long reverse "+f.push.events);
            f.bridge.pose=route.segments[1].points[60];
            f.hardware.obstructed=true;
            await(()->f.bridge.cancelled>0);
            f.hardware.obstructed=false;
            await(()->f.bridge.paths.size()==2 || !f.service.isRunning());
            check(f.bridge.paths.size()==2 && f.bridge.plans==1 && f.nav.goals==0,"resume without new plan "+f.push.events);
            f.bridge.pose=route.parked();
            f.bridge.pending.complete(4);
            await(()->!f.service.isRunning());
            check(f.phase("done") && f.hardware.direction==null,"final stop "+f.push.events);
            System.out.println("PASS recognized saved bay -> lattice shift -> paused rotation -> resume -> stop -> long reverse -> obstacle -> resume -> parked");
        }
    }

    private static void verifyActionTransport() throws Exception {
        List<JsonObject> frames = new java.util.concurrent.CopyOnWriteArrayList<>();
        org.springframework.web.socket.WebSocketSession socket =
                (org.springframework.web.socket.WebSocketSession) Proxy.newProxyInstance(
                        ParkingRoundTripCheck.class.getClassLoader(),
                        new Class<?>[]{org.springframework.web.socket.WebSocketSession.class},
                        (proxy, method, args) -> {
                            if ("isOpen".equals(method.getName())) return true;
                            if ("sendMessage".equals(method.getName())) {
                                frames.add(new com.google.gson.JsonParser().parse(
                                        ((org.springframework.web.socket.TextMessage) args[0]).getPayload()).getAsJsonObject());
                                return null;
                            }
                            throw new AssertionError(method.getName());
                        });
        ROS2BridgeService bridge = new ROS2BridgeService();
        Field session = ROS2BridgeService.class.getDeclaredField("session");
        session.setAccessible(true);
        session.set(bridge, socket);
        CompletableFuture<Integer> future = bridge.followParkingPath(
                ManeuverService.buildParkingPathGoal(new double[][]{PARKED, STAGING}, -2.45, 0.15));
        check(frames.size() == 1 && "send_action_goal".equals(frames.get(0).get("op").getAsString()), "Use action protocol");
        String id = frames.get(0).get("id").getAsString();
        bridge.cancelParkingPath();
        check("cancel_action_goal".equals(frames.get(1).get("op").getAsString())
                && id.equals(frames.get(1).get("id").getAsString()), "Cancel the same action ID");
        JsonObject response = new JsonObject();
        response.addProperty("op", "action_result");
        response.addProperty("action", "/follow_path");
        response.addProperty("result", true);
        response.addProperty("status", 4);
        response.addProperty("id", "stale");
        bridge.onServiceResponse(response);
        check(!future.isDone() && bridge.hasOutstandingParkingPath(), "Ignore a stale terminal action result");
        response.addProperty("id", id);
        bridge.onServiceResponse(response);
        check(future.get(1, TimeUnit.SECONDS) == 4 && !bridge.hasOutstandingParkingPath(), "Match the active action result");

        // Lost rosbridge result: correlate the ROS status with the running goal, then wait for new zero feedback.
        RobotHardwareService.PlcStatus fb=new RobotHardwareService.PlcStatus();
        MapAndLocalizationCheck.set(bridge,"hardwareService",new RobotHardwareService(){
            @Override public boolean hasFreshFeedback(){return true;}
            @Override public PlcStatus readStatus(){return fb;}
        });
        CompletableFuture<Integer> old=bridge.followParkingPath(new JsonObject());
        long now=System.currentTimeMillis();
        JsonObject msg=new com.google.gson.JsonParser().parse("{'status_list':[{'status':2,'goal_info':{'stamp':{'sec':"
                +now/1000+",'nanosec':"+now%1000*1000000+"},'goal_id':{'uuid':[1,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0]}}}]}").getAsJsonObject();
        bridge.onFollowPathStatus(msg);
        bridge.cancelParkingPath();
        JsonObject state=msg.getAsJsonArray("status_list").get(0).getAsJsonObject();
        state.addProperty("status",3);
        bridge.onFollowPathStatus(msg);
        bridge.recheckParkingStop();
        check(!old.isDone(),"CANCELING is not a terminal status");
        await(()->frames.stream().anyMatch(m -> m.has("service") &&
                "/follow_path/_action/cancel_goal".equals(m.get("service").getAsString())));
        JsonObject cancel=frames.stream().filter(m->m.has("service")).findFirst().get();
        JsonObject info=cancel.getAsJsonObject("args").getAsJsonObject("goal_info");
        check(info.get("goal_id").equals(state.getAsJsonObject("goal_info").get("goal_id"))
                && info.getAsJsonObject("stamp").get("sec").getAsInt()==0
                && !old.isDone(),"target only the current UUID and wait for terminal status");
        state.addProperty("status",5);
        bridge.onFollowPathStatus(msg);
        bridge.recheckParkingStop();
        check(!old.isDone(),"old zero feedback must not unlock");
        Thread.sleep(5);
        fb.setSampledAtMs(System.currentTimeMillis());
        fb.setWalking(true);
        bridge.recheckParkingStop();
        check(!old.isDone(),"walking must not unlock");
        fb.setWalking(false);
        bridge.recheckParkingStop();
        check(old.get(1,TimeUnit.SECONDS)==5 && !bridge.hasOutstandingParkingPath(),"terminal plus fresh stop unlocks");
        CompletableFuture<Integer> next=bridge.followParkingPath(new JsonObject());
        bridge.onFollowPathStatus(msg);
        bridge.onServiceResponse(response);
        check(!next.isDone(),"late old result cannot release next action");
        JsonObject goalInfo=state.getAsJsonObject("goal_info");
        JsonObject stamp=goalInfo.getAsJsonObject("stamp");
        now=System.currentTimeMillis();
        stamp.addProperty("sec",now/1000);
        stamp.addProperty("nanosec",now%1000*1000000);
        goalInfo.add("goal_id",new com.google.gson.JsonParser().parse(
                "{'uuid':[2,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0]}"));
        state.addProperty("status",2);
        bridge.onFollowPathStatus(msg);
        bridge.cancelParkingPath();
        state.addProperty("status",6);
        stamp.addProperty("nanosec",now%1000*1000000+1);
        bridge.onFollowPathStatus(msg);
        Thread.sleep(5);
        fb.setSampledAtMs(System.currentTimeMillis());
        bridge.recheckParkingStop();
        check(!next.isDone(),"different acceptance stamp must not unlock");
        stamp.addProperty("nanosec",now%1000*1000000);
        bridge.onFollowPathStatus(msg);
        Thread.sleep(5);
        fb.setSampledAtMs(System.currentTimeMillis());
        bridge.recheckParkingStop();
        check(next.get(1,TimeUnit.SECONDS)==6,"controller abort must not resume as a normal pause");
    }

    private static void preciseAction() throws Exception {
        NavigationService nav=new NavigationService();
        List<JsonObject> sent=new ArrayList<>();
        ROS2BridgeService link=new ROS2BridgeService(){
            @Override void sendGoalFrame(JsonObject goal){sent.add(goal);}
        };
        MapAndLocalizationCheck.set(nav,"advertised",true);
        MapAndLocalizationCheck.set(nav,"obstacleGuardService",new ObstacleGuardService());
        MapAndLocalizationCheck.set(nav,"ros2Bridge",link);
        nav.sendNavigationGoal(2.45,-.15,0.,true);
        JsonObject action=sent.get(0), args=action.getAsJsonObject("args");
        JsonObject pos=args.getAsJsonObject("pose").getAsJsonObject("pose").getAsJsonObject("position");
        check(sent.size()==1 && "/navigate_to_pose".equals(action.get("action").getAsString())
                && args.get("behavior_tree").getAsString().endsWith("/navigate_to_pose_precise.xml")
                && Math.hypot(pos.get("x").getAsDouble(),pos.get("y").getAsDouble())<1e-6,
                "precise action uses chassis center exactly once");
    }

    public static void main(String[] args) throws Exception {
        preciseAction();
        verifyActionTransport();
        try (Fixture f = new Fixture()) {
            Class<?> type = Class.forName(ManeuverService.class.getName() + "$Mission");
            java.lang.reflect.Constructor<?> ctor = type.getDeclaredConstructor(long.class, double.class,
                    double.class, double.class, double.class, boolean.class);
            ctor.setAccessible(true);
            Object mission = ctor.newInstance(1L, 0., 0., 0., 0., true);
            java.lang.reflect.Method verify = ManeuverService.class.getDeclaredMethod("checkParkingController", type);
            verify.setAccessible(true);
            java.lang.reflect.Field flag = type.getDeclaredField("approachChecker");
            flag.setAccessible(true);
            set(f.service,"mapController",new NavigationRuntimeCheck.Map() {
                @Override public boolean stateLatticeEnabled(){return true;}
            });
            Method preview = ManeuverService.class.getDeclaredMethod("checkPreviewController");
            preview.setAccessible(true);
            preview.invoke(f.service);
            verify.invoke(f.service, mission);
            check(!flag.getBoolean(mission), "general checker only");
            Method precision=ManeuverService.class.getDeclaredMethod("requirePreciseController",type);
            precision.setAccessible(true);
            for(double value:new double[]{0,.09,.08}) {
                f.bridge.precisePlugin=value>0;
                f.bridge.preciseTolerance=value;
                try {
                    precision.invoke(f.service,mission);
                    check(value==.08,"missing or loose checker accepted");
                } catch(java.lang.reflect.InvocationTargetException rejected) {
                    check(value!=.08 && rejected.getCause().getMessage().contains("approach_goal_checker"),"precision preflight");
                }
            }
            f.bridge.precisePlugin = true;
            preview.invoke(f.service);
            verify.invoke(f.service, mission);
            check(flag.getBoolean(mission), "loaded precise checker");
            for (String key : new String[]{"approach_goal_checker", "use_collision_detection"}) {
                f.bridge.preciseTolerance = .15;
                f.bridge.collisionEnabled = !key.equals("use_collision_detection");
                try {
                    preview.invoke(f.service);
                    throw new AssertionError("unsafe preview accepted");
                } catch (java.lang.reflect.InvocationTargetException e) {
                    check(e.getCause() instanceof ManeuverService.ParkingControllerUnavailable &&
                            e.getCause().getMessage().contains(key) && f.bridge.paths.isEmpty() && f.nav.goals==0,
                            "preview detects controller fault without driving");
                }
                try {
                    verify.invoke(f.service, mission);
                    throw new AssertionError("unsafe controller accepted");
                } catch (java.lang.reflect.InvocationTargetException refused) {
                    check(refused.getCause().getMessage().contains(key), "precise rejection: " + key);
                }
            }
        }
        double[][] curve = new double[4][];
        for (int i=0; i<4; i++) {
            double a = i*0.15;
            curve[i] = new double[]{4*Math.sin(a)+2.45*Math.cos(a)+0.15*Math.sin(a),
                    4*(1-Math.cos(a))+2.45*Math.sin(a)-0.15*Math.cos(a),a};
        }
        check(ManeuverService.checkCurve(curve, curve[3], 1) == 2, "Follow bend at chassis point");
        try (Fixture f = new Fixture()) {
            org.jeecg.modules.ros2.model.ParkingBay bay=new org.jeecg.modules.ros2.model.ParkingBay();
            bay.mapName="warehouse";bay.parking=PARKED;bay.staging=new double[]{.85,7,Math.PI/2};
            f.bridge.pose=bay.staging;
            set(f.service,"obstacleWaitS",.45);
            f.service.startParkingRoute(ParkingRouteStore.customRoute(bay),true);
            await(()->f.bridge.paths.size()==1);
            RobotHardwareService.FixedReverse token=f.hardware.issued;
            check(token!=null && Math.abs(token.length-6)<1e-8 && !f.hardware.allowsParkingReverse(6),
                    "only the checked inbound path may exceed two metres");
            // The first blockage occurs beyond the 1.6 m curve search window.
            f.bridge.pose=new double[]{.85,3.87,Math.PI/2};
            f.hardware.obstructed=true;
            await(()->f.bridge.cancelled>0);
            Thread.sleep(1100);
            check(f.bridge.paths.size()==1 && f.service.isRunning(),"blocked hold");
            f.hardware.obstructed=false;
            await(()->{
                synchronized(f.push.events) {
                    return f.push.events.stream().anyMatch(e->"countdown".equals(e.getString("obstacleState")));
                }
            });
            f.hardware.obstructed=true;
            Thread.sleep(600);
            check(f.bridge.paths.size()==1 && f.service.isRunning(),"reblock must reset countdown");
            f.hardware.obstructed=false;
            long clearNs=System.nanoTime();
            await(()->f.bridge.paths.size()==2 || !f.service.isRunning());
            check(f.bridge.paths.size()==2,"must resume after 3.13m: "+f.push.events);
            check(System.nanoTime()-clearNs>=440000000L,"fresh countdown after second blockage");
            JsonObject remaining=f.bridge.paths.get(1);
            int last=remaining.getAsJsonObject("path").getAsJsonArray("poses").size()-1;
            check(Math.abs(pathY(remaining,0)-(3.87-2.45))<.001 && Math.abs(pathY(remaining,last)-(1-2.45))<.001,
                    "resume projects to actual progress and retains the parking endpoint");
            check(f.hardware.issued==token,"no new distance allowance after obstacle");
            f.bridge.pose=PARKED;
            f.bridge.pending.complete(4);
            await(()->f.phase("done"));
        }
        double[] stop = {0.85,4,Math.PI/2};
        double[][][] preview = {{STAGING,stop},{stop,STAGING}};
        try (Fixture f = new Fixture()) {
            try {
                f.service.startParkingDemo(f.route, stop, preview);
                throw new AssertionError("Combined return and entry reverse limit");
            } catch (IllegalArgumentException expected) {
                check(expected.getMessage().contains("累计倒车") && f.bridge.paths.isEmpty(), "Blocked before exit");
            }
        }
        try (Fixture f = new Fixture()) {
            f.hardware.reverseLimit = 3.1;
            f.service.startParkingDemo(f.route, stop, preview);
            int n = 0;
            for (double[] point : new double[][]{STAGING,stop,STAGING,PARKED}) {
                final int count = ++n;
                await(() -> f.bridge.paths.size() == count);
                check(f.hardware.direction == (count <= 2 ? 1 : -1), "Confirmed direction");
                f.bridge.pose = point;
                f.bridge.pending.complete(4);
            }
            await(() -> f.phase("done"));
            check(f.nav.goals == 0 && f.hardware.direction == null, "No replanning or residual drive");
        }
        try (Fixture f = new Fixture()) {
            f.hardware.reverseLimit = 3.1;
            f.service.startParkingDemo(f.route, stop, preview);
            await(() -> f.bridge.paths.size() == 1);
            f.bridge.pose = STAGING;
            f.bridge.pending.complete(4);
            await(() -> f.bridge.paths.size() == 2);
            f.bridge.pose = new double[]{1.4,3.2,Math.PI/2};
            await(() -> f.phase("failed"));
            check(f.nav.goals == 0 && f.bridge.paths.size() == 2, "Deviation stops without fallback");
        }
        try (Fixture f = new Fixture()) {
            f.service.startParkingRoute(f.route, false);
            await(() -> f.bridge.paths.size() == 1);
            check(f.hardware.direction == 1 && f.nav.goals == 0, "Direct fixed forward path");
            check(Math.abs(pathY(f.bridge.paths.get(0), 0) - (PARKED[1] - 2.45)) < 1e-9, "LiDAR to base_link conversion");
            f.bridge.pose = STAGING;
            f.bridge.pending.complete(4);
            await(() -> f.phase("align"));
            check(f.hardware.direction == 0 && f.bridge.paths.size() == 1, "Stop before reversing");
            await(() -> f.bridge.paths.size() == 2);
            check(f.hardware.direction == -1 && pathY(f.bridge.paths.get(1), 1) < pathY(f.bridge.paths.get(1), 0),
                    "Reverse path keeps sample order and vehicle heading");
            f.bridge.pose = PARKED;
            f.bridge.pending.complete(4);
            await(() -> f.phase("done"));
            check(f.hardware.direction == null && !f.service.isDemoRunning(), "Release drive after verified stop");
        }
        try (Fixture f = new Fixture()) {
            double[] destination = {-3, 4, 0};
            double[] access = {0.25, 2.89, Math.PI / 2};
            f.route.fixedEntry = true;
            f.route.segments[0] = Fixture.segment(access, STAGING);
            f.route.segments[0].mode = "shift";
            f.route.segments[1].mode = "reverse";
            f.service.startParkingDemo(f.route, destination);
            await(() -> f.bridge.paths.size() == 1);
            check(f.hardware.direction == 1 && f.nav.goals == 0, "Forward exit must precede navigation");
            f.bridge.pose = STAGING;
            f.bridge.pending.complete(4);
            await(() -> f.nav.goals == 1);
            check(f.hardware.shifts == 1 && f.hardware.direction == null && Arrays.equals(f.bridge.pose, access),
                    "Opposite shift and stop at access before releasing control");
            check(Arrays.equals(f.goals.get(0), destination), "First goal must be the demonstration destination");
            f.bridge.pose = destination;
            f.notifyArrival();
            await(() -> f.nav.goals == 2);
            check(Arrays.equals(f.goals.get(1), access) && f.bridge.paths.size() == 1, "Return via saved entry");
            f.bridge.pose = access;
            f.notifyArrival();
            await(() -> f.bridge.paths.size() == 2);
            check(f.hardware.shifts == 2 && f.hardware.direction == -1, "Ordered fixed entry actions");
            f.bridge.pose = PARKED;
            f.bridge.pending.complete(4);
            await(() -> f.phase("done"));
            check(f.nav.goals == 2 && f.hardware.direction == null, "Release after complete demonstration");
        }
        try (Fixture f = new Fixture()) {
            f.route.fixedEntry = true;
            f.route.segments[1].mode = "forward";
            try {
                f.service.startParkingDemo(f.route, new double[]{-3,4,0});
                throw new AssertionError("Cumulative reverse exit should be refused");
            } catch (IllegalArgumentException expected) {
                check(expected.getMessage().contains("累计倒车") && f.nav.goals == 0 && f.bridge.paths.isEmpty(),
                        "Reject entire exit before movement");
            }
        }
        try (Fixture f = new Fixture()) {
            f.service.startParkingDemo(f.route, new double[]{-3,4,0});
            await(() -> f.bridge.paths.size() == 1);
            f.service.abort("cancel exit");
            f.bridge.pending.complete(4);
            await(() -> f.phase("canceled"));
            check(f.nav.goals == 0 && f.bridge.cancelled == 1, "Cancellation during exit suppresses navigation");
        }
        try (Fixture f = new Fixture()) {
            f.bridge.pose = STAGING;
            f.service.startParkingDemo(f.route, new double[]{-3, 4, 0});
            await(() -> f.phase("failed"));
            check(f.nav.goals == 0, "Wrong start must not initiate a demonstration");
        }
        try (Fixture f = new Fixture()) {
            double[] access = {0.25, 2.89, Math.PI / 2};
            f.route.accessSegment = Fixture.segment(access, STAGING);
            f.bridge.pose = new double[]{-8, 1.3, 0};
            f.service.startParkingRoute(f.route, true);
            await(() -> f.nav.goals == 1);
            f.bridge.pose = access;
            f.notifyArrival();
            await(() -> f.bridge.paths.size() == 1);
            check(f.hardware.shifts == 1 && f.hardware.direction == -1, "Access, shift, then reverse");
            f.bridge.pose = PARKED;
            f.bridge.pending.complete(4);
            await(() -> f.phase("done"));
        }
        try (Fixture f = new Fixture()) {
            f.bridge.pose = new double[]{-8, 1.3, 0};
            f.service.startParkingRoute(f.route, true);
            await(() -> f.nav.goals == 1);
            check(f.bridge.paths.isEmpty(), "Return must use regular navigation outside the parking corridor");
            f.bridge.pose = STAGING;
            f.notifyArrival();
            await(() -> f.bridge.paths.size() == 1);
            check(f.hardware.direction == -1, "Arrival at staging dispatches only the reverse segment");
            f.service.abort("test");
            await(() -> f.phase("canceled"));
            check(f.hardware.stopped == 1 && f.bridge.cancelled == 1, "Cancel stops owned path");
        }
        try (Fixture f = new Fixture()) {
            f.bridge.pose = new double[]{-8, 1.3, 0};
            f.service.startParkingRoute(f.route, true);
            await(() -> f.nav.goals == 1);
            f.bridge.pose = new double[]{STAGING[0], STAGING[1], 0};
            f.notifyArrival();
            await(() -> f.phase("failed"));
            check(f.bridge.paths.isEmpty(), "Do not reverse without verified heading");
        }
        try (Fixture f = new Fixture()) {
            f.service.startParkingRoute(f.route, false);
            await(() -> f.bridge.paths.size() == 1);
            set(f.service,"obstacleWaitS",.2);
            f.hardware.obstructed = true;
            await(() -> f.bridge.cancelled>0);
            check(f.hardware.stopped == 0 && f.hardware.direction==0 && !f.phase("failed"), "Obstacle holds route");
            f.hardware.obstructed=false;
            await(()->f.bridge.paths.size()==2);
            check(f.hardware.direction==1 && f.nav.goals==0,"Resume fixed parking");
            f.service.abort("done");
        }
        try (Fixture f = new Fixture()) {
            f.service.startParkingRoute(f.route, false);
            await(() -> f.bridge.paths.size() == 1);
            f.bridge.mapJump = 1;
            Method monitor = ManeuverService.class.getDeclaredMethod("monitorLocalization");
            monitor.setAccessible(true);
            monitor.invoke(f.service);
            check(f.phase("failed") && f.hardware.stopped == 1 && f.bridge.cancelled == 1,
                    "Existing AMCL jump protection cancels the fixed route");
        }
        try (Fixture f = new Fixture()) {
            f.hardware.reverseAllowed = false;
            try {
                f.service.startParkingRoute(f.route, false);
                throw new AssertionError("Reverse limit was ignored");
            } catch (IllegalStateException expected) {
                check(f.nav.goals == 0 && f.bridge.paths.isEmpty(), "Insufficient reverse limit rejects before motion");
            }
        }
        try (Fixture f = new Fixture()) {
            f.bridge.pose = new double[]{-6.07,1.33,-0.03};
            set(f.service,"planTimeoutMs",350L);
            f.service.startParkingRoute(f.route,true);
            await(() -> f.nav.goals == 1);
            await(() -> f.phase("failed"));
            check(f.push.events.stream().anyMatch(e -> "return".equals(e.getString("parkingTask"))
                    && e.getString("message").contains("一键回车位") && !e.getString("message").contains("演示")),
                    "Return failures must identify the return task");
            check(f.bridge.paths.isEmpty() && f.nav.goals == 1 && f.hardware.autoStops > 0
                    && f.hardware.stopped == 0, "No approach plan must command normal stop without retry or entry");
        }
        ManeuverService.LegDiagnostics d = new ManeuverService.LegDiagnostics();
        d.warning("GridBased: failed to create plan, no valid path found.");
        d.warning("Failed to make progress");
        d.warning("RegulatedPurePursuitController detected collision ahead!");
        check(d.noPath==1 && d.stalled==1 && d.collision==1 && d.summary().contains("未找到可行路径"),"Classify field warnings");
        System.out.println("PASS round trip, stop before reverse, return from another pose, heading rejection, cancellation, obstacle and AMCL stop, reverse limit");
    }
}
