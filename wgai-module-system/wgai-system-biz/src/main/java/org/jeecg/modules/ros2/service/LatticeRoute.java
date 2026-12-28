package org.jeecg.modules.ros2.service;

import org.jeecg.modules.ros2.model.ParkingBay;
import org.jeecg.modules.ros2.service.ParkingRouteStore.Segment;
import java.util.*;
import static java.lang.Math.*;
import static org.jeecg.modules.ros2.service.ManeuverService.parkingOffset;
import static org.jeecg.modules.ros2.service.NavigationGeometry.wrap;

/** Decode the unsmoothed Smac path at the chassis centre, not the offset LiDAR. */
final class LatticeRoute {
    private static final int DRIVE=1, SHIFT=2, SPIN=3;
    private static int classify(double[] a,double[] b) {
        double x=parkingOffset(a,b,false), y=parkingOffset(a,b,true), yaw=wrap(b[2]-a[2]);
        double length=hypot(x,y);
        if (length<.0001) return abs(yaw)<.0001?0:(yaw>0?SPIN:-SPIN);
        if (length>1.5 || abs(yaw)>PI/4) throw new IllegalArgumentException("State Lattice 轨迹不连续");
        if (abs(yaw)<.0001 && abs(x)<.0001) return y>0?SHIFT:-SHIFT;
        if (abs(x)<.98*length) throw new IllegalArgumentException(String.format(Locale.ROOT,
                "规划含底盘不能执行的斜移（纵向 %.3f m，横向 %.3f m，转角 %.1f°）",x,y,Math.toDegrees(yaw)));
        return x>0?DRIVE:-DRIVE;
    }

    static Segment[] split(double[][] path,double maxShift) {
        if (path==null || path.length<2 || path.length>5000)
            throw new IllegalArgumentException("State Lattice 路径点数无效");
        List<Segment> result=new ArrayList<>();
        int first=0,kind=0;
        double amount=0;
        for(int i=1;i<=path.length;i++) {
            int next=i==path.length?0:classify(path[i-1],path[i]);
            if (i<path.length && next==0) continue;
            if (kind!=0 && next!=kind) {
                double[] start=path[first], end=path[i-1];
                if (abs(kind)==DRIVE) {
                    Segment leg=new Segment();
                    leg.mode=kind>0?"previewForward":"previewReverse";
                    leg.action=kind>0?"前进":"倒车";
                    leg.points=Arrays.copyOfRange(path,first,i);
                    leg.distanceM=amount;
                    result.add(leg);
                } else {
                    boolean turn=abs(kind)==SPIN;
                    double limit=turn?90:maxShift;
                    if (!(limit>0)) throw new IllegalArgumentException("当前底盘未启用所需的横移");
                    int n=(int)ceil(amount/limit-1e-6);
                    if (n<1 || n>128) throw new IllegalArgumentException("State Lattice 动作超出分段上限");
                    ParkingBay.Step step=new ParkingBay.Step();
                    step.value=amount/n;
                    step.mode=turn?(kind>0?"turnLeft":"turnRight"):(kind>0?"left":"right");
                    double[] pose=start;
                    for(int part=0;part<n;part++) {
                        result.add(NarrowPassages.action(step,pose));
                        pose=step.at(pose,1);
                    }
                    if (NarrowPassages.distance(pose,end)>.005 || abs(wrap(pose[2]-end[2]))>.001)
                        throw new IllegalArgumentException("旋转中心或横移终点与规划不一致");
                }
                if (result.size()>128) throw new IllegalArgumentException("State Lattice 轨迹动作过多");
                first=i-1;
                amount=0;
            }
            if (i<path.length) amount+=abs(next)==SPIN?abs(toDegrees(wrap(path[i][2]-path[i-1][2])))
                    :NarrowPassages.distance(path[i-1],path[i]);
            kind=next;
        }
        if(result.isEmpty()) throw new IllegalArgumentException("State Lattice 未生成有效运动");
        return result.toArray(new Segment[0]);
    }
}
