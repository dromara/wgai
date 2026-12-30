package org.jeecg.modules.ros2.service;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.jeecg.modules.ros2.service.NarrowPassages.*;
import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.*;
import static org.jeecg.modules.ros2.service.NavigationAutoCheck.waitFor;

/** No physical PLC or ROS. Exercises the real mission, file and action boundaries. */
public class NarrowPassageCheck {
    static double[] p(double x) {return new double[]{x+2.45,-.15,0};}
    static double[][] path(int a,int b) {
        double[][] path=new double[Math.abs(b-a)*5+1][];
        for(int i=0;i<path.length;i++) path[i]=p(a+Integer.signum(b-a)*i*.2);
        return path;
    }
    static Request request() {
        Request r=new Request();
        r.mapName="test"; r.name="东弯";r.box=new double[]{1,-1,3,1};r.entry=p(0);r.exit=p(4);
        return r;
    }
    static void checkGate() {
        RobotHardwareService.DirectionGate gate=new RobotHardwareService.DirectionGate();
        check(gate.holdTarget(0,false,30,-25,10,2),"hold original steering");
        for(int i=1;i<=8;i++) check(gate.holdTarget(i*200,false,30,i%2==0?-25:15,30,2),"steering chatter");
        check(gate.holdTarget(1900,false,30,-25,30,2) && !gate.holdTarget(2100,false,30,-25,30,2),"stable steering change");
        check(!gate.holdTarget(2200,false,30,31,30,2),"within steering tolerance");
        for(int i=0;i<=30;i++) check(gate.hold(i*100,true,false),"reverse during steering");
        check(gate.hold(3200,true,true) && gate.hold(3450,true,true),"must debounce");
        check(!gate.hold(3460,false,false),"same direction or stop resets");
        check(gate.hold(3500,true,true) && gate.hold(4100,true,true),"stale requests cannot accumulate");
        check(gate.hold(4400,true,true) && !gate.hold(4600,true,true),"stable reversal permitted only after ready");
    }
    static void expectReject(Runnable r) {
        try { r.run(); throw new AssertionError("unsafe route accepted"); }
        catch(IllegalArgumentException|IllegalStateException expected) {}
    }
    static class Bridge extends NavigationAutoCheck.Bridge {
        volatile double[] pose=p(-2);
        volatile int paths;
        volatile CompletableFuture<Integer> completion;
        volatile boolean cancel,blocked,detour;
        @Override public NavigationGeometry.TrackingPath getTrackingPath(){
            return new NavigationGeometry.TrackingPath(System.nanoTime(),new double[]{-2,0,0,0,2,0,4,0,7,0},new double[5]);
        }
        @Override public double[] getEstimatedMapPose(){return pose.clone();}
        @Override public double[] getOdomPose(long age){return pose.clone();}
        @Override public synchronized AmclSample getAmclSample(){
            return new AmclSample(++sequence,System.currentTimeMillis(),pose.clone(),pose.clone());
        }
        @Override void reservePreview() {}
        @Override double[][] previewReturn(double[] goal){if(detour) return new double[][]{p(-2),new double[]{4.45,6,0},p(7)};return path((int)Math.round(pose[0]-2.45),7);}
        @Override double[][] previewBetween(double[] start,double[] end,String label) {
            return path((int)Math.round(start[0]-2.45),(int)Math.round(end[0]-2.45));
        }
        @Override public CompletableFuture<Integer> followParkingPath(JsonObject args){
            check(args.getAsJsonObject("path").getAsJsonArray("poses").size()==(paths==0?21:16),"fixed path preserved");
            completion=new CompletableFuture<>();paths++;return completion;
        }
        @Override public void cancelParkingPath(){cancel=true;if(completion!=null)completion.complete(5);}
        @Override public JsonObject callService(String name,String type,JsonObject request,long timeout){
            if (request.has("names") && request.getAsJsonArray("names").size() == 1
                    && "goal_checker_plugins".equals(request.getAsJsonArray("names").get(0).getAsString()))
                return new JsonParser().parse("{\"values\":[{\"string_array_value\":[\"general_goal_checker\"]}]}").getAsJsonObject();
            return new JsonParser().parse("{\"values\":[{\"bool_value\":true},{\"bool_value\":true},{\"double_value\":0.3}]}").getAsJsonObject();
        }
    }
    static class Hardware extends NavigationAutoCheck.Hardware {
        volatile Integer direction;
        @Override public double getObstacleStopDistance(){return .35;}
        @Override synchronized void setParkingPathDirection(Integer next){direction=next;}
    }
    static void simulate(Path dir,boolean cancel) throws Exception {
        Bridge b=new Bridge();
        Hardware hw=new Hardware();
        NavigationRuntimeCheck.Map map=new NavigationRuntimeCheck.Map(){
            @Override public String navigationMapName(){return "test";}
            @Override public Path passageDirectory(){return dir;}
            @Override public boolean knownFreeSweep(double[][] p){return true;}
        };
        List<Double> targets=Collections.synchronizedList(new ArrayList<>());
        Nav nav=new Nav(){
            @Override public void sendNavigationGoal(Double x,Double y,Double yaw){targets.add(x);goals++;}
        };
        Push push=new Push();
        ManeuverService s=service(b,map,hw,nav,push);
        set(s,"enabled",true);set(s,"corridorShift",true);set(s,"corridorShiftMaxM",.6);
        set(s,"timeoutMs",10000L);set(s,"rotationSafety",new RotationSafetyService());
        set(s,"guard",new ObstacleGuardService(){
            public long getAgeMs(){return 0;}
            public double getClearanceM(){return b.blocked?.2:2;}
            public String getHitDirection(){return "右前方";}
            long getLastUpdateMs(){return System.currentTimeMillis();}
            public double planningRadiusM(){return 1.61;}
        });
        try {
            if (!cancel) {
                Request r=request();
                Zone z=(Zone)s.passage("plan",r);
                check(nav.goals==0 && b.paths==0 && z.segments.length==1,"preview only");
                r.token=z.token;
                s.passage("save",r);
                check(NarrowPassages.load(dir,"test").size()==1,"saved");
                expectReject(()->{try{s.passage("save",r);}catch(RuntimeException e){throw e;}catch(Exception e){throw new AssertionError(e);}});
            }
            b.detour=cancel;
            if(cancel) set(s,"corridorShift",false);
            s.startMission(p(7)[0],p(7)[1],0d,0d,false);
            waitFor(()->nav.goals>0 || !s.isRunning());
            if(cancel) {
                check(nav.goals==1 && targets.get(0)==p(7)[0],"original path bypasses zone "+push.events);
                java.lang.reflect.Method monitor=ManeuverService.class.getDeclaredMethod("monitorDriving");
                monitor.setAccessible(true);monitor.invoke(s);
                waitFor(()->b.cancels>0 || !s.isRunning());
                java.lang.reflect.Method ack=ManeuverService.class.getDeclaredMethod("onNavTerminal",int.class,long.class);
                ack.setAccessible(true);ack.invoke(s,5,System.currentTimeMillis()*1_000_000L);
                waitFor(()->nav.goals==2 || !s.isRunning());
            }
            check(targets.get(targets.size()-1)==p(0)[0],"navigate to entry "+push.events);
            b.pose=p(0);
            java.lang.reflect.Method terminal=ManeuverService.class.getDeclaredMethod("onNavTerminal",int.class,long.class);
            terminal.setAccessible(true);terminal.invoke(s,4,System.currentTimeMillis()*1_000_000L);
            waitFor(()->b.paths==1 || !s.isRunning());
            check(b.paths==1 && hw.direction==1,"fixed handoff "+push.events);
            set(s,"obstacleWaitS",.45);
            b.pose=p(1); b.blocked=true;
            waitFor(()->b.cancel);
            check(hw.direction==0 && s.isRunning(),"stopped for obstacle");
            if(cancel) {
                s.abort("test");
                check(b.cancel && hw.direction==null && nav.goals==2,"cancel fixed path");
                return;
            }
            Thread.sleep(Long.getLong("agv.blockedTestMs",950L));
            check(s.isRunning() && hw.direction==0 && b.paths==1,"indefinite wait");
            synchronized(push.events) {
                check(push.events.stream().anyMatch(e->"waiting".equals(e.getString("obstacleState"))
                        && e.getString("message").contains("右前方")
                        && e.getString("message").contains("0.200 m")
                        && e.getString("message").contains("障碍停车距离")
                        && e.getString("message").contains("0.350 m")
                        && e.getString("message").contains("0.150 m")),"radar wait details");
            }
            b.blocked=false;Thread.sleep(250);b.blocked=true;Thread.sleep(180);b.blocked=false;
            Thread.sleep(280);
            check(b.paths==1 && hw.direction==0,"clear timer reset");
            synchronized(push.events) {
                check(push.events.stream().filter(e->"waiting".equals(e.getString("obstacleState"))).count()>=2,"waiting after reblock");
                check(push.events.stream().anyMatch(e->e.getDoubleValue("remainingSeconds")>0),"fixed countdown");
            }
            waitFor(()->b.paths==2);
            for(int i=3;i<=8;i++){b.pose=p(.5*i);Thread.sleep(95);}
            b.completion.complete(4);
            waitFor(()->nav.goals==2 || !s.isRunning());
            check(nav.goals==2 && targets.get(1)==p(7)[0] && hw.direction==null,"return to original goal "+push.events);
        } finally {s.destroy();}
    }
    public static void main(String[] args) throws Exception {
        Request req=request();req.maxRpm=60;req.name="";
        List<double[][]> pairs=NarrowPassages.suggest(req,.15,poly->{
            for(double[] xy:poly) if(Math.abs(xy[1])>1.45) return false;
            return true;
        },p(-2));
        check(pairs.size()==2 && NarrowPassages.center(pairs.get(0)[0])[0]<1
                && NarrowPassages.center(pairs.get(0)[1])[0]>3,"corridor, both directions and nearest entry");
        check(NarrowPassages.suggest(req,.15,poly->false,null).isEmpty(),"blocked ports refused");
        check(NarrowPassages.suggest(req,.15,poly->true,null).size()==12,"junction choices");
        checkGate();
        NarrowPassages.distance(p(0),p(1)); // preload service types before timed sampling
        NarrowPassages store=new NarrowPassages();
        Request r=request();
        r.token=store.begin(NarrowPassages.draft(r,"hash","teach"));
        for(double[] pose:path(0,4)) store.sample(pose,1,0,null);
        Zone z=store.end(r,false);
        check(z.feedback.length==21 && z.segments.length==1,"teaching feedback");
        CornerPlanner planner=new CornerPlanner(.15,.4,.6,.3,3.6,poly->true);
        NarrowPassages.validate(z,.15,1.61,poly->true,planner);
        expectReject(()->NarrowPassages.validate(z,.15,1.61,poly->false,planner));
        List<Zone> list=Collections.singletonList(z);
        check(NarrowPassages.match(list,path(-2,7),Collections.emptySet())==z,"crossing");
        check(NarrowPassages.match(list,new double[][]{p(-2),p(7)},Collections.emptySet())==z,"sparse crossing");
        check(NarrowPassages.match(list,path(-2,2),Collections.emptySet())==null,"goal inside");
        check(NarrowPassages.match(list,path(7,-2),Collections.emptySet())==null,"not reversed");
        check(NarrowPassages.match(list,path(-2,7),Collections.singleton(z.id))==null,"no loop");
        r.token=store.begin(NarrowPassages.draft(r,"hash","teach"));
        store.sample(p(0),1,0,null);store.sample(p(3),1,0,null);
        expectReject(()->store.end(r,false));
        Path dir=Files.createTempDirectory("narrow-passages-");
        try {
            Files.write(dir.resolve("test.yaml"),new byte[]{1});
            Files.write(dir.resolve("test.pgm"),new byte[]{2});
            simulate(dir,false); simulate(dir,true);
            Files.write(dir.resolve("test.pgm"),new byte[]{3});
            Zone saved=NarrowPassages.load(dir,"test").get(0);
            check(!saved.valid,"stale grid");
            r.id=saved.id;
            check(store.update(dir,r,true).isEmpty(),"remove");
        } finally {
            for(String f:new String[]{"test.yaml","test.pgm","test_passages.json"})Files.deleteIfExists(dir.resolve(f));
            Files.deleteIfExists(dir);
        }
        System.out.println("PASS hold direction, teaching, sweep, persistence, map change, matching, dynamic diversion, obstacle timer reset, remaining path, cancel during wait, original goal");
    }
}
