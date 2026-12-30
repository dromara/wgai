package org.jeecg.modules.ros2.service;

import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.*;
import static java.lang.Math.*;

/** Simulates planner-only ROS calls and asserts that the intermediate goal precedes any drive. */
public class CornerPlannerCheck {
    static double[] radar(double x,double y,double yaw) {
        double u=ObstacleGuardService.CHASSIS_X, v=ObstacleGuardService.CHASSIS_Y;
        return new double[]{x-u*cos(yaw)+v*sin(yaw), y-u*sin(yaw)-v*cos(yaw),yaw};
    }
    static double[][] bend(int sign) {
        double[][] p=new double[13][];
        for (int i=0;i<p.length;i++) {
            double a=i*PI/24;
            p[i]=radar(3*sin(a),sign*3*(1-cos(a)),sign*a);
        }
        return p;
    }
    static boolean tight(double[][] poly) {
        return poly.length>8 || hypot(poly[0][0]-poly[1][0],poly[0][1]-poly[1][1])<2.85;
    }
    static double[][] shift() {
        return new double[][]{{0,0,0},{1,0,0},{2,0,0},{1.6,0,0},{2.3,.4,0},{3.3,.4,0},{4.3,.4,0}};
    }
    public static void main(String[] args) throws Exception {
        CornerPlanner planner=new CornerPlanner(.15,.4,.6,.3,3.6,CornerPlannerCheck::tight);
        for (int sign:new int[]{-1,1}) {
            double[][] curve=bend(sign);
            CornerPlanner.Plan turn=planner.find(curve);
            check(turn!=null && turn.actions.length==1 && turn.actions[0].rotation()
                    && sign*turn.actions[0].signed()>85,"mirrored rotation");
            check(abs(ManeuverService.parkingOffset(turn.entry,turn.exit,true))<1e-6,"rotation centre");
            check(new CornerPlanner(.15,.4,.6,.3,3.6,p->true).find(curve)==null,"ordinary free bend unchanged");
            check(new CornerPlanner(.15,.4,.6,.3,3.6,p->p.length==8 && tight(p)).find(curve)==null,"blocked sweep");
        }
        CornerPlanner.Plan shift=new CornerPlanner(.15,.4,.6,.3,3.6,p->true).find(shift());
        check(shift!=null && shift.actions[0].lateral() && abs(shift.actions[0].signed()-.4)<1e-6,"shift before reversal");
        check(new CornerPlanner(.15,.4,.25,.3,3.6,p->true).find(shift())==null,"respect shift limit");
        check(new CornerPlanner(.15,.4,.6,.3,3.6,p->false).find(shift())==null,"unknown grid");
        check(planner.find(new double[][]{{0,0,0},{1,0,0},{2,0,0}})==null,"straight unchanged");
        check(planner.direct(radar(0,0,0),radar(3,3,PI/2))!=null,"direct rotation when no curvature path");
        check(planner.direct(radar(0,0,0),radar(3,3,PI))==null,"no speculative U-turn");
        CornerPlanner displaced=new CornerPlanner(.15,.4,.6,.3,3.6,poly->{
            if (poly.length<=8) return true;
            double x=0;
            for(double[] v:poly)x+=v[0];
            return x/poly.length>3.15;
        });
        CornerPlanner.Plan offset=displaced.direct(radar(0,0,0),radar(3,3,PI/2));
        check(offset!=null && offset.actions.length==2 && offset.actions[0].rotation()
                && offset.actions[1].lateral(),"rotate in wider space before lateral exit");
        ManeuverService.ReversalWindow w=new ManeuverService.ReversalWindow();
        double[][] trace={{3.87,1.38},{3.87,1.39},{3.87,1.39},{3.87,1.50}};
        for(int i=0;i<trace.length;i++) check(w.repeated(trace[i],i%2==0?.2:-.2,i*10_000_000_000L)==(i==3),"same-area reversal guard");
        check(!w.repeated(new double[]{4.6,1.5},.2,35_000_000_000L),"reset on real progress");
        simulate(false);
        simulate(true);
        System.out.println("PASS planned shift, rotation, approach and departure, no motion on cancel, unsafe sweeps refused");
    }

    static void simulate(boolean cancel) throws Exception {
        final int[] calls={0};
        final double[] x={-1}, pose={0,0,0};
        final ManeuverService[] service={null};
        NavigationAutoCheck.Bridge b=new NavigationAutoCheck.Bridge() {
            @Override void reservePreview() {}
            @Override double[][] previewReturn(double[] end) { calls[0]++;return shift(); }
            @Override public double[] getEstimatedMapPose() {return pose.clone();}
            @Override public double[] getOdomPose(long age) {return pose.clone();}
            @Override public synchronized AmclSample getAmclSample() {
                return new AmclSample(++sequence,System.currentTimeMillis(),pose.clone(),pose.clone());
            }
            @Override double[][] previewBetween(double[] start,double[] end,String label) {
                calls[0]++;
                if(cancel && calls[0]==2) service[0].abort("cancel during plan");
                return new double[][]{start,end};
            }
        };
        Map map=new Map(){
            public String navigationMapName(){return "test";}
            public boolean knownFreeSweep(double[][] polygon){return true;}
        };
        Nav nav=new Nav(){
            public void sendNavigationGoal(Double gx,Double gy,Double th) {
                check(calls[0]==3,"drive sent before validation");
                x[0]=gx;
                goals++;
            }
        };
        NavigationAutoCheck.Hardware hw=new NavigationAutoCheck.Hardware() {
            @Override public void beginManeuver() {}
            @Override void maneuverDrive(ManeuverKind kind,int dir,int rpm,Runnable guard) {
                guard.run();
                check(kind==ManeuverKind.LATERAL && dir==1 && nav.goals==1,"planned movement only");
                pose[1]+=.1;
            }
            @Override boolean stopAndRestoreManeuver(){return true;}
        };
        Push push=new Push();
        ManeuverService s=service(b,map,hw,nav,push);
        set(s,"guard",new ObstacleGuardService(){
            public long getAgeMs(){return 0;}
            public double getClearanceM(){return 2;}
            public double getLeftClearanceM(){return 2;}
        });
        set(s,"timeoutMs",5000L);set(s,"lateralTolM",.05);set(s,"yawTolDeg",3d);
        set(s,"lateralMarginM",.30);set(s,"lateralRpm",100);
        service[0]=s;
        set(s,"enabled",true);set(s,"corridorShift",true);set(s,"corridorShiftMaxM",.6);
        set(s,"rotationSafety",new RotationSafetyService());
        try {
            s.startMission(4.3,.4,0d,0d,false);
            NavigationAutoCheck.waitFor(()->nav.goals>0 || !s.isRunning());
            check(cancel ? nav.goals==0 && calls[0]==2 : nav.goals==1 && x[0]>0 && x[0]<4.3, "intermediate goal or cancellation");
            if(!cancel) {
                pose[0]=x[0]-.20; // Nav2 can stop short within its 0.30m tolerance.
                java.lang.reflect.Method terminal=ManeuverService.class.getDeclaredMethod("onNavTerminal",int.class,long.class);
                terminal.setAccessible(true);
                terminal.invoke(s,4,System.currentTimeMillis()*1_000_000L);
                NavigationAutoCheck.waitFor(()->nav.goals==2 || !s.isRunning());
                check(nav.goals==2 && x[0]==4.3 && abs(pose[1]-.4)<1e-6,"resume original goal "+push.events);
            }
        } finally {s.destroy();}
    }
}
