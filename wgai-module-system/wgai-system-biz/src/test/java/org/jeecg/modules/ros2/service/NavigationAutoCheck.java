package org.jeecg.modules.ros2.service;

import org.jeecg.modules.ros2.controller.NavigationController;
import java.lang.reflect.Method;
import java.util.function.BooleanSupplier;
import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.*;

/** Simulated AMCL, range frames and action terminals. No PLC or ROS connection. */
public class NavigationAutoCheck {
    static class Bridge extends MapAndLocalizationCheck.Bridge {
        boolean corrected, moving;
        volatile int cancels;
        public boolean isConnected() { return true; }
        public boolean isNavMode() { return true; }
        public double[] getOdomPose(long age) { return new double[]{moving ? sequence : 0,0,0}; }
        public boolean cancelAllNavGoals() { cancels++; return true; }
        public synchronized AmclSample getAmclSample() {
            return new AmclSample(++sequence,System.currentTimeMillis(),
                    new double[]{corrected ? .18 : 1.7,0,0},getOdomPose(500));
        }
    }

    static class Hardware extends NavigationRuntimeCheck.Hardware {
        public boolean isPlcWritable() { return true; }
        public boolean hasFreshFeedback() { return true; }
        public PlcStatus readStatus() {
            PlcStatus status = new PlcStatus();
            status.setSampledAtMs(System.currentTimeMillis());
            return status;
        }
        public void sendVelocity(double x,double w,boolean auto) { check(x==0 && w==0,"only stop"); }
    }

    static void waitFor(BooleanSupplier ready) throws Exception {
        long end=System.nanoTime()+5_000_000_000L;
        while (!ready.getAsBoolean() && System.nanoTime()<end) Thread.sleep(20);
        check(ready.getAsBoolean(),"timeout");
    }

    static void localization(boolean recover,boolean moving) throws Exception {
        NavigationController c=new NavigationController();
        Bridge b=new Bridge();
        b.moving=moving;
        int[] sends={0};
        NavigationService nav=new NavigationService(){
            public void sendInitialPoseChecked(double x,double y,double theta,double xy,double yaw) {
                check(x==0 && y==0 && theta==0 && xy<.5 && yaw<Math.toRadians(15),"original seed");
                sends[0]++;
                b.corrected=recover;
            }
        };
        MapAndLocalizationCheck.Push push=new MapAndLocalizationCheck.Push();
        MapAndLocalizationCheck.set(c,"bridgeService",b);
        MapAndLocalizationCheck.set(c,"mapController",new Map(){ public String navigationMapName(){return "test";} });
        MapAndLocalizationCheck.set(c,"hardwareService",new Hardware());
        MapAndLocalizationCheck.set(c,"maneuverService",new ManeuverService());
        MapAndLocalizationCheck.set(c,"navigationService",nav);
        MapAndLocalizationCheck.set(c,"pushService",push);
        MapAndLocalizationCheck.set(c,"initialRefineMaxRounds",3);
        MapAndLocalizationCheck.set(c,"initialRefineIntervalMs",500L);
        Method refine=NavigationController.class.getDeclaredMethod("refineLocalization",double.class,double.class,double.class,double.class,double.class);
        refine.setAccessible(true);
        refine.invoke(c,0.,0.,0.,.5,15.);
        waitFor(()->push.last!=null && "refined".equals(((java.util.Map<?,?>)push.last).get("status")));
        check(sends[0]==(moving?0:1),"bounded stationary correction");
        check((MapAndLocalizationCheck.get(c,"initialPoseMismatchMessage")==null)==(recover&&!moving),"mismatch gate");
    }

    // Exercise the non-lattice path, including the callback run immediately before each PLC write.
    static void partialTurn(boolean interrupt,boolean overshoot) throws Exception {
        double[] yaw={0};
        int[] steps={0}, restores={0};
        Bridge b=new Bridge() {
            @Override public double[] getOdomPose(long age){return new double[]{0,0,yaw[0]};}
        };
        Hardware hw=new Hardware() {
            @Override public void beginManeuver() {}
            @Override boolean stopAndRestoreManeuver(){restores[0]++;return true;}
            @Override void maneuverDrive(ManeuverKind kind,int dir,int rpm,Runnable guard){
                guard.run();
                check(kind==ManeuverKind.ROTATE && dir==-1,"right rotation only");
                steps[0]++;
                yaw[0]-=Math.toRadians(overshoot?13:5);
            }
        };
        Map map=new Map() {
            @Override public boolean knownFreeSweep(double[][] poly){return !staticMapPolygonHasOccupied(poly);}
            @Override public String staticMapBlockedCircle(double x,double y,double radius){
                throw new AssertionError("partial turn must not require a free full circle");
            }
        };
        map.obstacles.add(new double[]{0,2.45});
        ManeuverService s=service(b,map,hw,new Nav(),new Push());
        try {
            set(s,"yawTolDeg",1d);
            set(s,"timeoutMs",3000L);
            set(s,"guard",new ObstacleGuardService(){
                public long getAgeMs(){return 0;}
                public double getClearanceM(){return 2;}
            });
            set(s,"rotationSafety",new RotationSafetyService(){
                @Override java.util.Map<String,Object> checkTurn(double radians,double pad) {
                    NavigationRuntimeCheck.check(Math.abs(Math.toDegrees(radians)+10-5*steps[0])<1e-6,
                            "each check must use remaining signed angle");
                    return java.util.Collections.singletonMap("canRotate",!interrupt || steps[0]==0);
                }
                @Override public java.util.Map<String,Object> check(){throw new AssertionError("full circle gate");}
            });
            Class<?> type=Class.forName(ManeuverService.class.getName()+"$Mission");
            java.lang.reflect.Constructor<?> constructor=type.getDeclaredConstructor(long.class,double.class,
                    double.class,double.class,double.class,boolean.class);
            constructor.setAccessible(true);
            Object mission=constructor.newInstance(1L,0.,0.,0.,0.,true);
            set(s,"mission",mission);
            Method rotate=ManeuverService.class.getDeclaredMethod("rotate",type,double[].class,double.class,boolean.class);
            rotate.setAccessible(true);
            try {
                rotate.invoke(s,mission,CornerPlannerCheck.radar(0,0,0),Math.toRadians(-10),false);
                check(!interrupt && !overshoot,"must stop on new obstacle or overshoot");
            } catch(java.lang.reflect.InvocationTargetException e) {
                String message=e.getCause().getMessage();
                if (!(interrupt && message.contains("旋转中净空检查失败") ||
                        overshoot && message.contains("旋转超出允许角度"))) throw e;
            }
            check(steps[0]==(interrupt || overshoot?1:2) && restores[0]==1,"drive count and restore mode");
        } finally {s.destroy();}
    }

    static void navigation(boolean abort) throws Exception {
        Bridge b=new Bridge();
        Nav nav=new Nav();
        ManeuverService s=service(b,new Map(),new Hardware(),nav,new Push());
        set(s,"guard",new ObstacleGuardService(){
            public long getAgeMs(){return 0;}
            long getLastUpdateMs(){return System.currentTimeMillis();}
            public double getClearanceM(){return 2;}
        });
        try {
            s.startMission(8,0,0d,0d,false);
            waitFor(()->nav.goals==1);
            Object mission=get(s,"mission");
            Object leg=MapAndLocalizationCheck.get(mission,"tracking");
            if (!abort) {
                int[] samples={0};
                set(s,"rotationSafety",new RotationSafetyService(){
                    @Override java.util.Map<String,Object> checkTurn(double radians,double pad) {
                        NavigationRuntimeCheck.check(Math.abs(radians+.4)<1e-9 && pad==.15,"preview must respect signed requested angle");
                        ++samples[0];
                        java.util.Map<String,Object> frame=new java.util.HashMap<>();
                        frame.put("canRotate",false);
                        frame.put("coverageInsufficient",true);
                        frame.put("message","79%");
                        return frame;
                    }
                });
                Method turn=ManeuverService.class.getDeclaredMethod("rotationAvailable",mission.getClass(),double.class);
                turn.setAccessible(true);
                check(!(Boolean)turn.invoke(s,mission,-.4) && samples[0]>1 && nav.goals==1 && s.isRunning(),
                        "coverage shortage resamples without turning or ending mission");
            }
            Method stall=leg.getClass().getDeclaredMethod("stalled",double[].class,long.class,double.class,
                    double.class, RobotHardwareService.SteeringFeedback.class);
            stall.setAccessible(true);
            double[] point={0,0};
            check(!(Boolean)stall.invoke(leg,point,0L,32.,30.,null),"start clock");
            check(!(Boolean)stall.invoke(leg,point,22_000_000_000L,32.,30.,null),"keep original window");
            check((Boolean)stall.invoke(leg,point,28_000_000_000L,32.,30.,null),"replan without evidence of steering");
            check(!(Boolean)stall.invoke(leg,new double[]{.11,0},29_000_000_000L,32.,30.,null),"reset progress");
            Method terminal=ManeuverService.class.getDeclaredMethod("onNavTerminal",int.class,long.class);
            terminal.setAccessible(true);
            terminal.invoke(s,6,System.currentTimeMillis()*1000000L);
            if(abort){
                s.abort("manual");
                Thread.sleep(1050);
                check(nav.goals==1,"manual cancel");
                return;
            }
            waitFor(()->nav.goals==2);
            Method timeout=ManeuverService.class.getDeclaredMethod("checkPlanTimeout",mission.getClass(),long.class);
            timeout.setAccessible(true);
            timeout.invoke(s,mission,MapAndLocalizationCheck.get(mission,"waitingSinceNs"));
            waitFor(()->b.cancels>0);
            terminal.invoke(s,5,System.currentTimeMillis()*1000000L);
            waitFor(()->nav.goals==3);
            check((int)MapAndLocalizationCheck.get(mission,"firstPlanResends")==1 &&
                    (int)MapAndLocalizationCheck.get(MapAndLocalizationCheck.get(mission,"tracking"),"retry")==1,
                    "missing plan must not consume a motion retry");
            terminal.invoke(s,6,System.currentTimeMillis()*1000000L);
            waitFor(()->nav.goals==4);
            terminal.invoke(s,6,System.currentTimeMillis()*1000000L);
            waitFor(()->!s.isRunning());
            check(nav.goals==4,"motion retry limit");
        } finally { s.destroy(); }
    }

    static void firstPlanLimit() throws Exception {
        Bridge b=new Bridge();
        Nav nav=new Nav();
        ManeuverService s=service(b,new Map(),new Hardware(),nav,new Push());
        set(s,"guard",new ObstacleGuardService(){
            public long getAgeMs(){return 0;}
            long getLastUpdateMs(){return System.currentTimeMillis();}
            public double getClearanceM(){return 2;}
        });
        try {
            s.startMission(8,0,0d,0d,false);
            waitFor(()->nav.goals==1);
            Object m=get(s,"mission");
            Method timeout=ManeuverService.class.getDeclaredMethod("checkPlanTimeout",m.getClass(),long.class);
            Method terminal=ManeuverService.class.getDeclaredMethod("onNavTerminal",int.class,long.class);
            timeout.setAccessible(true);
            terminal.setAccessible(true);
            for(int n=1;n<=2;n++) {
                final int count=n;
                timeout.invoke(s,m,MapAndLocalizationCheck.get(m,"waitingSinceNs"));
                waitFor(()->b.cancels==count);
                terminal.invoke(s,5,System.currentTimeMillis()*1000000L);
                waitFor(()->nav.goals==count+1);
            }
            timeout.invoke(s,m,MapAndLocalizationCheck.get(m,"waitingSinceNs"));
            waitFor(()->!s.isRunning());
            check(nav.goals==3,"first plan retries are bounded");
        } finally { s.destroy(); }
    }

    static void obstacleRecovery(boolean clears) throws Exception {
        java.util.concurrent.atomic.AtomicBoolean delayed=new java.util.concurrent.atomic.AtomicBoolean(false);
        Bridge bridge = new Bridge(){
            public double[] getOdomPose(long age) {
                return delayed.get() && age<=500 ? null : super.getOdomPose(age);
            }
        };
        Nav nav = new Nav();
        java.util.concurrent.atomic.AtomicBoolean rolling = new java.util.concurrent.atomic.AtomicBoolean(clears);
        Hardware hw = new Hardware() {
            @Override public PlcStatus readStatus() {
                PlcStatus feedback = super.readStatus();
                feedback.setWalking(rolling.get());
                feedback.setFeedbackMotorRpm(rolling.get() ? 50 : 0);
                return feedback;
            }
        };
        Push notices=new Push();
        ManeuverService service = service(bridge, new Map(), hw, nav, notices);
        java.util.concurrent.atomic.AtomicBoolean clear = new java.util.concurrent.atomic.AtomicBoolean();
        set(service, "obstacleWaitS", 1.5);
        set(service, "guard", new ObstacleGuardService() {
            public long getAgeMs() { return 0; }
            long getLastUpdateMs() { return System.currentTimeMillis(); }
            public double getClearanceM() { return clear.get() ? 2 : 0.2; }
        });
        try {
            service.startMission(8, 0, 0d, 0d, false);
            waitFor(() -> nav.goals == 1);
            Object mission = get(service, "mission");
            Object leg = MapAndLocalizationCheck.get(mission, "tracking");
            Method pause = ManeuverService.class.getDeclaredMethod("pauseForReplan", mission.getClass(),
                    leg.getClass(), String.class, boolean.class);
            pause.setAccessible(true);
            pause.invoke(service, mission, leg, "雷达净空不足", true);
            waitFor(() -> bridge.cancels > 0);
            check(nav.goals == 1, "must wait for old action cancellation");
            Method terminal = ManeuverService.class.getDeclaredMethod("onNavTerminal", int.class, long.class);
            terminal.setAccessible(true);
            terminal.invoke(service, 5, System.currentTimeMillis() * 1_000_000L);
            if (!clears) {
                Thread.sleep(Long.getLong("agv.blockedTestMs",2600L));
                check(notices.events.stream().filter(e->"waiting".equals(e.getString("obstacleState"))).count()==1,"show waiting once");
                check(nav.goals == 1 && service.isRunning(), "blocked route must stay stopped");
                service.abort("manual");
                clear.set(true);
                Thread.sleep(1700);
                check(nav.goals == 1, "manual cancellation prevents restart");
            } else {
                Thread.sleep(3250);
                check(service.isRunning() && nav.goals == 1 && hw.stopped == 0, "allow slow braking beyond 3s");
                rolling.set(false);
                delayed.set(true);
                Thread.sleep(180);
                check(service.isRunning() && hw.stopped==0,"delayed odometry during stop does not force an emergency");
                delayed.set(false);
                clear.set(true);
                Thread.sleep(1100);
                clear.set(false);
                Thread.sleep(200);
                check("waiting".equals(notices.events.get(notices.events.size()-1).getString("obstacleState")),"reset countdown on reblock");
                check(notices.events.stream().anyMatch(e->"countdown".equals(e.getString("obstacleState"))),"publish countdown");
                long clearSince = System.nanoTime();
                clear.set(true);
                waitFor(() -> nav.goals == 2);
                check(System.nanoTime() - clearSince >= 1_490_000_000L, "require sustained clearance");
            }
        } finally {
            service.destroy();
        }
    }

    static void departure(boolean reverse) throws Exception {
        Map map = new Map() {
            @Override public java.util.List<double[]> staticMapOccupiedPoints(double[][] poly,int max) {
                if (poly.length==8 && Math.abs(poly[0][0])<2) return new java.util.ArrayList<>(obstacles);
                return super.staticMapOccupiedPoints(poly,max);
            }
            @Override public double predictedWallDistance(double[] pose, double k, double distance, boolean tapered) {
                check(tapered && distance > 0 && k == 0, "directional sweep");
                return staticMapPolygonHasOccupied(NavigationGeometry.forwardHull(pose,distance,0))
                        ? 0 : Double.POSITIVE_INFINITY;
            }
        };
        // 模拟保守的旧矩形地图接口，保留原来的前进例外回归。新版真实凹口单独测试。
        map.obstacles.add(new double[]{-4.68,1.05});
        Nav nav = new Nav();
        int[] moves = {0};
        Hardware hw = new Hardware() {
            @Override public void sendVelocity(double x, double w, boolean auto) {
                if (x == 0) super.sendVelocity(x,w,auto);
                else {
                    check(auto && x > 0 && w == 0, "forward departure only");
                    moves[0]++;
                }
            }
        };
        Bridge bridge = new Bridge();
        bridge.corrected = true;
        ManeuverService s = service(bridge,map,hw,nav,new Push());
        ObstacleGuardService guard = new ObstacleGuardService() {
            public long getAgeMs(){return 0;}
            public double getClearanceM(){return 2;}
        };
        set(s,"guard",guard);
        set(s,"forwardTailOverlayEnabled",true);
        try {
            if (reverse) {
                try {
                    s.startMission(-10,0,0d,0d,false);
                    throw new AssertionError("reverse start");
                } catch (IllegalArgumentException expected) {
                    check(expected.getMessage().contains("禁止向后起步") && nav.goals==0,"blocked reverse");
                }
                return;
            }
            java.util.Map<String,Object> response=s.startMission(8,0,0d,0d,false);
            check(Boolean.TRUE.equals(((java.util.Map<?,?>)response.get("diagnostic")).get("forwardStart")),"corner only");
            waitFor(()->nav.goals==1);
            Object m=get(s,"mission"), leg=MapAndLocalizationCheck.get(m,"tracking");
            MapAndLocalizationCheck.set(leg,"received",true);
            Method cmd=ManeuverService.class.getDeclaredMethod("interceptVelocity",double.class,double.class);
            cmd.setAccessible(true);
            Method direction=ManeuverService.class.getDeclaredMethod("forwardMotion");
            direction.setAccessible(true);
            cmd.invoke(s,.2,0.);
            check((Boolean)direction.invoke(s),"fresh forward");
            Method drive=ManeuverService.class.getDeclaredMethod("checkDriveRequest",m.getClass(),leg.getClass(),double[].class);
            drive.setAccessible(true);
            drive.invoke(s,m,leg,new double[]{.18,0,0});
            check(moves[0]==1 && s.isRunning(),"forward start from occupied rectangle corner");
            cmd.invoke(s,-.2,0.);
            check(!(Boolean)direction.invoke(s),"no reverse exemption");
            drive.invoke(s,m,leg,new double[]{.18,0,0});
            check(!s.isRunning() && moves[0]==1,"unexpected reverse route stopped");
        } finally { s.destroy(); }
    }

    static void steeringProgress() throws Exception {
        Class<?> type = Class.forName(ManeuverService.class.getName() + "$TrackingLeg");
        java.lang.reflect.Constructor<?> make = type.getDeclaredConstructor(double[].class, int.class);
        make.setAccessible(true);
        Method stalled = type.getDeclaredMethod("stalled", double[].class, long.class, double.class,
                double.class, RobotHardwareService.SteeringFeedback.class);
        stalled.setAccessible(true);
        Object turn = make.newInstance(new double[]{5, 0}, 0);
        Object frozen = make.newInstance(new double[]{5, 0}, 0);
        Object noisy = make.newInstance(new double[]{5, 0}, 0);
        Object oscillating = make.newInstance(new double[]{5, 0}, 0);
        RobotHardwareService.SteeringFeedback repeated = new RobotHardwareService.SteeringFeedback(35, 0);
        for (int sec = 0; sec <= 59; sec++) {
            long now = sec * 1_000_000_000L;
            double[] position = {sec >= 22 ? .08 : 0, 0};
            double angle = Math.max(-45, 35 - 4 * Math.max(0, sec - 22));
            if (sec <= 44) {
                check(!(Boolean) stalled.invoke(turn, position, now, 32., 30.,
                        new RobotHardwareService.SteeringFeedback(angle, now)), "retain route through 35 to -45 degree turn");
            }
            if (sec == 50) {
                check((Boolean) stalled.invoke(turn, position, now, 32., 30.,
                        new RobotHardwareService.SteeringFeedback(-45, now)), "count time again after steering settles");
            }
            check((Boolean) stalled.invoke(frozen, position, now, 32., 30., repeated) == (sec >= 28),
                    "frozen samples cannot pause");
            check((Boolean) stalled.invoke(noisy, position, now, 32., 30.,
                    new RobotHardwareService.SteeringFeedback(35 + .1 * (sec % 2), now)) == (sec >= 28),
                    "feedback jitter cannot pause");
            check((Boolean) stalled.invoke(oscillating, position, now, 32., 30.,
                    new RobotHardwareService.SteeringFeedback(sec % 2 == 0 ? 35 : 34, now)) == (sec >= 58),
                    "continuous steering cannot pause indefinitely");
        }
    }

    static void behaviorTrees() throws Exception {
        java.nio.file.Path directory = java.nio.file.Files.createTempDirectory("navigation-behavior-trees");
        java.nio.file.Path precise = directory.resolve("navigate_to_pose_precise.xml");
        java.nio.file.Path single = directory.resolve("navigate_to_pose_no_spin.xml");
        java.nio.file.Path multi = directory.resolve("navigate_through_poses_no_spin.xml");
        try {
            Method write = org.jeecg.modules.ros2.controller.MapController.class
                    .getDeclaredMethod("writeBtXmlFiles", java.nio.file.Path.class);
            write.setAccessible(true);
            write.invoke(new org.jeecg.modules.ros2.controller.MapController(), directory);
            javax.xml.parsers.DocumentBuilder parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder();
            org.w3c.dom.Document one = parser.parse(single.toFile());
            org.w3c.dom.Document tight = parser.parse(precise.toFile());
            check("approach_goal_checker".equals(((org.w3c.dom.Element)tight.getElementsByTagName("FollowPath").item(0)).getAttribute("goal_checker_id"))
                    && "general_goal_checker".equals(((org.w3c.dom.Element)one.getElementsByTagName("FollowPath").item(0)).getAttribute("goal_checker_id")),
                    "precision must not change the ordinary goal checker");
            org.w3c.dom.Document many = parser.parse(multi.toFile());
            check(one.getElementsByTagName("DistanceController").getLength() == 0
                    && one.getElementsByTagName("RateController").getLength() == 0
                    && "Sequence".equals(one.getElementsByTagName("FollowPath").item(0).getParentNode().getNodeName()),
                    "single-goal tracking keeps one path through steering");
            check(one.getElementsByTagName("RecoveryNode").getLength() == 1
                    && many.getElementsByTagName("DistanceController").getLength() == 1,
                    "recovery and existing multi-waypoint scheduling");
        } finally {
            java.nio.file.Files.deleteIfExists(precise);
            java.nio.file.Files.deleteIfExists(single);
            java.nio.file.Files.deleteIfExists(multi);
            java.nio.file.Files.deleteIfExists(directory);
        }
    }

    public static void main(String[] args) throws Exception {
        NavigationGeometry.TrackingPath bend = new NavigationGeometry.TrackingPath(1, new double[]{0,0,1,0,2,1});
        check(Math.abs(bend.turnCorrection(0,0,0)-Math.atan2(1,2))<1e-8, "local bend direction");
        check(Double.isNaN(bend.turnCorrection(0,1,0)), "off path");
        check(Double.isNaN(new NavigationGeometry.TrackingPath(1,new double[]{0,0,.5,0,-2,0})
                .turnCorrection(0,0,0)), "no turn at reversing cusp");
        check(Math.abs(new NavigationGeometry.TrackingPath(1,new double[]{0,0,-2,0})
                .turnCorrection(0,0,0))<1e-8, "reverse is not a U-turn");
        double[] center={0,0,0};
        check(ManeuverService.alignedCenter(center,new double[]{.07,.04,0},.05,3),"within tolerance");
        check(!ManeuverService.alignedCenter(center,new double[]{.30,0,0},.05,3),"longitudinal error");
        check(!ManeuverService.alignedCenter(center,new double[]{0,.06,0},.05,3),"lateral error");
        check(!ManeuverService.alignedCenter(center,new double[]{0,0,Math.toRadians(11)},.05,3),"yaw error");
        check(!ManeuverService.alignedCenter(center,new double[]{0,0,Math.toRadians(2)},.05,3),"lidar on target but chassis displaced");
        steeringProgress();
        behaviorTrees();
        for (double[] hit : new double[][]{{-4.84,.15},{-4.84,.71},{-3.45,1.1},{.48,.15}}) {
            Map map = new Map();
            map.obstacles.add(hit);
            check(!map.canDepartForward(new double[3]),"rear, shoulder or front contact");
        }
        departure(false);
        departure(true);
        partialTurn(false,false);
        partialTurn(true,false);
        partialTurn(false,true);
        navigation(false);
        navigation(true);
        firstPlanLimit();
        ManeuverService.PathWait pathWait=new ManeuverService.PathWait();
        for (int i=0;i<16;i++) pathWait.velocity(i*250_000_000L);
        check(!pathWait.missing(4_000_000_000L),"brief commands cannot trigger early cancellation");
        pathWait.velocity(4_000_000_000L);
        check(pathWait.missing(4_100_000_000L),"sustained commands without path");
        check(!pathWait.missing(5_000_000_000L),"stale commands cannot trigger cancellation");
        pathWait.velocity(5_000_000_000L);
        check(!pathWait.missing(5_010_000_000L),"gap starts a new observation window");
        obstacleRecovery(true);
        obstacleRecovery(false);
        localization(true,false);
        localization(false,false);
        localization(true,true);
        System.out.println("PASS automatic correction, mismatch gate, motion exclusion, stalls, timeout, retry limit and cancellation");
    }
}
