package org.jeecg.modules.ros2.service;

import org.jeecg.modules.ros2.model.ParkingBay;
import java.util.function.Predicate;
import static java.lang.Math.*;
import static org.jeecg.modules.ros2.service.ObstacleGuardService.*;

/** Signed base_link turn, radians. Each midpoint polygon contains the complete
 * arc of its interval: a corner at R moves at most 2 R sin(interval/4). */
public final class LatticeSweep {
    private final double[] start;
    private final ParkingBay.Step step;
    private final int count;
    private final double padding;

    public LatticeSweep(double[] radar,double angle,double margin) {
        count=intervals(angle);
        padding=inflation(margin,angle/count);
        start=radar.clone();
        step=new ParkingBay.Step();
        step.mode=angle<0?"turnRight":"turnLeft";
        step.value=abs(toDegrees(angle));
    }

    public int size() { return count; }

    public double[][] footprint(int index) {
        if(index<0 || index>=count) throw new IndexOutOfBoundsException();
        return ParkingBay.sweptFootprint(step.at(start,(index+.5)/count),0,padding);
    }
    static final double FRONT=FOOTPRINT_FRONT_M-CHASSIS_X;
    static final double BACK=CHASSIS_X-FOOTPRINT_BACK_M;
    static final double HALF=(FOOTPRINT_LEFT_M+FOOTPRINT_RIGHT_M)/2;
    static int intervals(double angle) {
        if (!Double.isFinite(angle) || abs(angle)>2*PI) throw new IllegalArgumentException("旋转角度异常");
        return max(1,(int)ceil(abs(toDegrees(angle))));
    }
    static double inflation(double margin,double interval) {
        if (!Double.isFinite(margin) || margin<0) throw new IllegalArgumentException("旋转余量异常");
        return margin+2*hypot(max(FRONT,BACK)+margin,HALF+margin)*sin(abs(interval)/4);
    }
    static double[][] blocked(double[] radar,double angle,double margin,Predicate<double[][]> free) {
        LatticeSweep turn=new LatticeSweep(radar,angle,margin);
        for(int i=0;i<turn.size();i++) {
            double[][] box=turn.footprint(i);
            if (!free.test(box)) return box;
        }
        return null;
    }
}
