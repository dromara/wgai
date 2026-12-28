package org.jeecg.modules.ros2.service;

import java.util.Locale;
import static java.lang.Math.*;
import static org.jeecg.modules.ros2.service.NavigationGeometry.wrap;

/** Extra veto for candidate paths. Never publishes synthetic scans to live safety logic. */
final class RouteRadar {
    private final ObstacleGuardService guard;
    private final LatticeCollisionSnapshot map;
    private final double stop;
    private byte[] cloud;
    private double x,y;
    private boolean forward,reverse,verifiedDeparture;
    private final boolean fixedParking;
    String rejection;
    private final java.util.Map<String,Boolean> shiftCache=new java.util.HashMap<>();
    private final java.util.Map<Double,Boolean> reverseCache=new java.util.HashMap<>();


    void requireCurrent(ObstacleGuardService live,double limit) {
        if(stop!=limit || guard.corridorMargin()!=live.corridorMargin())
            throw new IllegalArgumentException("试算期间雷达停车距离或走廊左右余量变化，请重新规划");
    }
    int rejected;

    RouteRadar(ObstacleGuardService live,LatticeCollisionSnapshot map,double stop) {
        this(live,map,stop,false);
    }

    RouteRadar(ObstacleGuardService live,LatticeCollisionSnapshot map,double stop,boolean fixedParking) {
        this.fixedParking=fixedParking;
        this.map=map;
        this.guard=live.predictionGuard();
        this.stop=stop;
        guard.setForwardMotion(()->forward && !fixedParking);
        guard.setReverseMotion(()->reverse);
        if(!(guard.predictionBucket()>0 && stop>0 && Double.isFinite(stop) && guard.corridorMargin()>=0 && guard.predictionRange()>0))
            throw new IllegalArgumentException("雷达预测参数不可用");
    }

    private boolean sample(double[] p,double steer,int leg) {
        double[] center=NarrowPassages.center(p);
        if(cloud==null || abs(center[0]-x)>2 || abs(center[1]-y)>2) {
            x=center[0]; y=center[1];
            // Include the body, both side strips and all cells reachable within the stop bins.
            cloud=map.cloud(x,y,2+max(5.2,3.2+guard.corridorMargin()+stop+guard.predictionBucket()));
        }
        double d=guard.updateFromCloud(cloud,12,cloud.length/12,0,4,8,p[0],p[1],p[2],steer,null,verifiedDeparture);
        if(d>=stop) return true;
        double[] c=center;
        rejected++;
        String left=sideDistance(guard.getLeftClearanceM()),right=sideDistance(guard.getRightClearanceM());
        rejection=String.format(Locale.ROOT,"雷达地图预测%s，底盘中心 (%.2f, %.2f)，%s命中，沿预测轨迹可行驶 %.2f m，停车距离 %.2f m，左右各留 %.2f m；地图侧向净空左 %s、右 %s",
                leg<0?"引导点 "+(-leg):leg==0?"横移检查":"第"+leg+"段",c[0],c[1],guard.getHitDirection(),d,stop,guard.corridorMargin(),left,right);
        return false;
    }

    // Only called at the single departure pose for this search.
    private static String sideDistance(double d) {
        return d==Double.MAX_VALUE?"范围内无命中":String.format(Locale.ROOT,"%.2f m",d);
    }

    boolean reverseStart(double[] pose,double curvature) {
        forward=false; reverse=true;
        return reverseCache.computeIfAbsent(curvature,k->sample(pose,guard.predictionAngle(k),1));
    }

    boolean shiftStart(double[] p) {
        forward=false; reverse=false;
        String key=p[0]+","+p[1]+","+p[2];
        return shiftCache.computeIfAbsent(key,k->sample(p,0,0));
    }

    // GridBased is a continuous guide. Its samples need not be executable fixed segments.
    int blockedGuide(double[][] path) {
        for(int i=1;i<path.length;i++) {
            double along=ManeuverService.parkingOffset(path[i-1],path[i],false);
            if(!edge(path[i-1],path[i],signum(along),-i)) return i;
        }
        return -1;
    }

    boolean clearDeparture(double[] start,double[] back,boolean wall) {
        verifiedDeparture=wall;
        try { return blockedGuide(new double[][]{start,back})<0; }
        finally { verifiedDeparture=false; }
    }

    boolean clear(ParkingRouteStore.Segment[] legs) {
        return clear(legs,0);
    }

    boolean clear(ParkingRouteStore.Segment[] legs,double lateralMargin) {
        int index=0;
        for(ParkingRouteStore.Segment leg:legs) {
            index++;
            if((fixedParking || lateralMargin>0) && "shift".equals(leg.mode)) {
                double[] end=leg.points[leg.points.length-1];
                for(double[] p:leg.points) {
                    forward=false; reverse=false;
                    if(!sample(p,0,index)) return false;
                    double w=ManeuverService.parkingOffset(p,end,true);
                    if(abs(w)<1e-6) continue;
                    double side=w>0?guard.getLeftClearanceM():guard.getRightClearanceM();
                    if(!(side>=abs(w)+lateralMargin)) {
                        rejection=String.format(Locale.ROOT,"第%d段横移%s侧净空 %.2f m，需 %.2f m",index,
                                w>0?"左":"右",side,abs(w)+lateralMargin);
                        return false;
                    }
                }
            }
            boolean ahead="previewForward".equals(leg.mode);
            boolean drive=ahead || "previewReverse".equals(leg.mode);
            for(int i=1;i<leg.points.length;i++) {
                if(!edge(leg.points[i-1],leg.points[i],drive?(ahead?1:-1):0,index)) return false;
            }
        }
        return true;
    }

    private boolean edge(double[] a,double[] b,double direction,int index) {
        forward=direction>0; reverse=direction<0;
        double[] ca=NarrowPassages.center(a),cb=NarrowPassages.center(b);
        double length=hypot(cb[0]-ca[0],cb[1]-ca[1]),delta=wrap(b[2]-a[2]);
        double steer=direction!=0 && length>1e-6?guard.predictionAngle(delta/(forward?length:-length)):0;
        int n=max(1,(int)ceil(max(length/.05,abs(delta)/toRadians(1))));
        for(int k=0;k<=n;k++) {
            double t=(double)k/n,h=a[2]+t*delta;
            double dx=ObstacleGuardService.CHASSIS_X,dy=ObstacleGuardService.CHASSIS_Y;
            double[] p={ca[0]+t*(cb[0]-ca[0])-dx*cos(h)+dy*sin(h),
                    ca[1]+t*(cb[1]-ca[1])-dx*sin(h)-dy*cos(h),wrap(h)};
            if(!sample(p,steer,index)) return false;
        }
        return true;
    }
}
