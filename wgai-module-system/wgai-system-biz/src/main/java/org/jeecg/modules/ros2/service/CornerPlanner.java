package org.jeecg.modules.ros2.service;

import org.jeecg.modules.ros2.model.ParkingBay;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import static java.lang.Math.*;
import static org.jeecg.modules.ros2.service.ManeuverService.parkingOffset;
import static org.jeecg.modules.ros2.service.NavigationGeometry.wrap;

/** Local connectors between two Nav2 poses. All public poses are at the LiDAR origin. */
final class CornerPlanner {
    static final class Plan {
        final double[] entry, exit;
        final ParkingBay.Step[] actions;
        final double cost;
        Plan(double[] entry, double[] exit, List<ParkingBay.Step> actions, double cost) {
            this.entry = entry;
            this.exit = exit;
            this.actions = actions.toArray(new ParkingBay.Step[0]);
            this.cost = cost;
        }

        String description() {
            List<String> labels = new ArrayList<>();
            for (ParkingBay.Step step : actions) {
                labels.add(step.rotation() ? String.format("原地%s旋 %.1f°", step.signed()>0?"左":"右", step.value)
                        : String.format("向%s横移 %.2f m", step.signed()>0?"左":"右", step.value));
            }
            return String.join(" → ", labels);
        }

        double[][] join(double[][] approach, double[][] departure) {
            List<double[]> result = new ArrayList<>();
            java.util.Collections.addAll(result, approach);
            double[] pose = entry;
            result.add(pose);
            for (ParkingBay.Step step : actions) {
                int count = (int)ceil(step.value / (step.rotation() ? 3 : 0.05));
                for (int i=1; i<=count; i++) result.add(step.at(pose, (double)i/count));
                pose = result.get(result.size()-1);
            }
            java.util.Collections.addAll(result, departure);
            return result.toArray(new double[0][]);
        }
    }

    private final double pad, tight, maxShift, margin, radius;
    private final Predicate<double[][]> free;
    private final double turnMargin;

    CornerPlanner(double pad, double tight, double maxShift, double margin, double radius, Predicate<double[][]> free) {
        this(pad,tight,maxShift,margin,radius,free,-1);
    }

    CornerPlanner(double pad,double tight,double maxShift,double margin,double radius,Predicate<double[][]> free,double turnMargin) {
        this.turnMargin=turnMargin;
        this.pad = pad;
        this.tight = tight;
        this.maxShift = maxShift;
        this.margin = margin;
        this.radius = radius;
        this.free = free;
    }

    private static ParkingBay.Step step(String positive, String negative, double value) {
        ParkingBay.Step s = new ParkingBay.Step();
        s.mode = value > 0 ? positive : negative;
        s.value = abs(value);
        return s;
    }

    private static double[] advance(double[] p, double length) {
        return step("forward","reverse",length).at(p,1);
    }

    // Search around a direction reversal or a bend whose expanded body envelope touches a wall.
    Plan find(double[][] path) {
        if (path == null || path.length < 3 || !(radius > 0) || !(maxShift > 0)) return null;
        List<double[]> samples = new ArrayList<>();
        int previous = 0, focus = -1;
        double length = 0;
        for (int i=0; i<path.length; i++) {
            if (!NavigationGeometry.finitePose(path[i])) return null;
            boolean reversal = false;
            if (i>0) {
                double along = parkingOffset(path[i-1],path[i],false);
                double ds = hypot(along,parkingOffset(path[i-1],path[i],true));
                if (ds > 1.5 || abs(wrap(path[i][2]-path[i-1][2])) > PI/4) return null;
                length += ds;
                int dir = abs(along) < 0.001 ? 0 : along>0 ? 1 : -1;
                if (dir != 0) {
                    reversal = previous == -dir;
                    previous = dir;
                }
            }
            if (i>0 && length<0.35 && !reversal && i<path.length-1) continue;
            length = 0;
            int k = samples.size();
            samples.add(path[i]);
            if (focus<0 && (reversal || (k>=2 && abs(wrap(path[i][2]-samples.get(k-2)[2]))>toRadians(7)
                    && !free.test(ParkingBay.sweptFootprint(path[i],0,max(pad,tight)))))) focus=k;
        }
        if (focus<0) return null;
        Plan best = null;
        for (int i=max(0,focus-12); i<focus; i++) {
            for (int j=min(samples.size()-1,focus+12); j>=focus; j--) {
                best=connect(best,samples.get(i),samples.get(j),j-i);
            }
        }
        return best;
    }

    // If the curvature-only planner reported no route, test one geometric connector.
    // The two driving legs still need independent, successful live planner replies.
    Plan direct(double[] start, double[] goal) {
        if (!NavigationGeometry.finitePose(start) || !NavigationGeometry.finitePose(goal)) return null;
        return connect(null,start,goal,3);
    }

    private Plan connect(Plan best, double[] a, double[] b, int span) {
        double angle=wrap(b[2]-a[2]);
        double x=parkingOffset(a,b,false), y=parkingOffset(a,b,true);
        if (abs(angle)<toRadians(2) && abs(y)>=0.15 && abs(y)<=maxShift && x>=0) {
            for (double fraction : new double[]{0.5,0,1}) {
                best = consider(best,a,b,x*fraction,x*(1-fraction),y,0,span,0);
            }
        } else if (abs(angle)>=toRadians(25) && abs(angle)<=toRadians(120)) {
            // In the incoming frame: (x,y) = (in,shift) + out*(cos(angle),sin(angle)).
            // Try the centreline, then offset the pivot to either side.
            for (double shift : new double[]{0, maxShift/2,-maxShift/2,maxShift,-maxShift}) {
                if (shift!=0 && abs(shift)<0.15) continue;
                // Search for a safe pivot on either side of the exit centreline.
                // The outgoing lateral move is expressed in the rotated chassis frame.
                for (double after:new double[]{0,maxShift/2,-maxShift/2,maxShift,-maxShift}) {
                    if (after!=0 && abs(after)<0.15) continue;
                    double out=(y-shift-after*cos(angle))/sin(angle);
                    best=consider(best,a,b,x-out*cos(angle)+after*sin(angle),out,shift,angle,span,after);
                }
            }
        }
        return best;
    }

    private Plan consider(Plan best, double[] a, double[] b, double in, double out, double shift, double angle, int span, double after) {
        if (in < 0 || out < 0 || in+out > 10 || span<3) return best;
        double cost = (after!=0?1+abs(after):0) + (shift!=0?1+abs(shift):0) + (angle!=0?1+abs(angle):0) - 0.20*span;
        if (best!=null && cost>=best.cost) return best;
        double[] entry=advance(a,in), p=entry;
        List<ParkingBay.Step> actions=new ArrayList<>();
        if (shift!=0) actions.add(step("left","right",shift));
        if (angle!=0) actions.add(step("turnLeft","turnRight",toDegrees(angle)));
        if (after!=0) actions.add(step("left","right",after));
        for (ParkingBay.Step action : actions) p=action.at(p,1);
        double[] end=advance(p,out);
        if (hypot(end[0]-b[0],end[1]-b[1])>0.10) return best;
        if (!free.test(ParkingBay.sweptFootprint(a,in,pad)) || !free.test(ParkingBay.sweptFootprint(p,out,pad))) return best;
        double[] current=entry;
        for (ParkingBay.Step action : actions) {
            if (!safe(current,action)) return best;
            current=action.at(current,1);
        }
        return new Plan(entry,p,actions,cost);
    }

    boolean safe(double[] pose, ParkingBay.Step step) {
        return blockedSweep(pose,step)==null;
    }

    boolean angleLimited() { return turnMargin>=0; }

    double[][] blockedSweep(double[] pose, ParkingBay.Step step) {
        if (step.rotation() && angleLimited())
            return LatticeSweep.blocked(pose,toRadians(step.signed()),turnMargin,free);
        double[][] area=step.rotation()?step.sweep(pose,pad,radius):
                ParkingBay.sweptFootprint(pose,0,pad,step.signed()+copySign(margin,step.signed()));
        return free.test(area)?null:area;
    }
}
