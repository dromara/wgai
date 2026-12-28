package org.jeecg.modules.ros2.service;

import java.util.*;
import java.util.function.*;
import static java.lang.Math.*;
import static org.jeecg.modules.ros2.service.NavigationGeometry.wrap;
import static org.jeecg.modules.ros2.service.ObstacleGuardService.*;

/** Join two manoeuvre trees at a common aisle heading. Edges are always checked
 * in execution order, including the tree grown backwards from the bay entry. */
final class BayTurn {
    private final double radius,shift;
    private final Predicate<double[][]> clear;
    private final BooleanSupplier cancelled;
    private final long deadline;
    int expanded,joined;
    BayTurn(double radius,double shift,Predicate<double[][]> clear,BooleanSupplier cancelled,long deadline) {
        this.radius=radius;this.shift=shift;this.clear=clear;this.cancelled=cancelled;this.deadline=deadline;
    }

    static final class Pose {
        final double x,y,a;
        Pose(double x,double y,double a){this.x=x;this.y=y;this.a=wrap(a);}
        static Pose of(double[] radar) {
            double[] c=NarrowPassages.center(radar);
            return new Pose(c[0],c[1],radar[2]);
        }
        double[] radar() {
            return new double[]{x-cos(a)*CHASSIS_X+sin(a)*CHASSIS_Y,y-sin(a)*CHASSIS_X-cos(a)*CHASSIS_Y,a};
        }
        Pose move(double d,double side,double turn) {
            if(turn!=0) return new Pose(x+d/turn*(sin(a+turn)-sin(a)),y+d/turn*(cos(a)-cos(a+turn)),a+turn);
            return new Pose(x+d*cos(a)-side*sin(a),y+d*sin(a)+side*cos(a),a);
        }
        double distance(Pose p){return hypot(x-p.x,y-p.y);}
    }
    static final class Node {
        Node parent;
        Pose p;
        double d,w,da,cost,rank;
        int depth,gear,changes;
        String key() {
            return round(p.x/.09)+":"+round(p.y/.09)+":"+round(p.a*18/PI)+":"+gear;
        }
        List<double[]> edge(boolean inverse) {
            List<double[]> result=new ArrayList<>();
            int n=max(1,(int)ceil(max(abs(d)/.12,abs(da)/toRadians(3))));
            for(int i=0;i<=n;i++) {
                double t=(inverse?n-i:i)/(double)n;
                result.add(parent.p.move(d*t,w*t,da*t).radar());
            }
            return result;
        }
        void append(List<double[]> path,boolean inverse) {
            if(parent==null) return;
            if(!inverse) parent.append(path,false);
            List<double[]> e=edge(inverse);
            path.addAll(e.subList(1,e.size()));
            if(inverse) parent.append(path,true);
        }
    }
    boolean expired(){return System.nanoTime()>=deadline || cancelled.getAsBoolean() || Thread.currentThread().isInterrupted();}
    private final class Tree {
        final PriorityQueue<Node> open=new PriorityQueue<>(Comparator.comparingDouble(n->n.rank));
        final Set<String> seen=new HashSet<>();
        final List<Node> staged=new ArrayList<>();
        final boolean inverse;
        final Pose center;
        final double heading;
        Tree(Pose root,boolean inverse,Pose center,double heading) {
            this.inverse=inverse;this.center=center;this.heading=heading;
            Node n=new Node();n.p=root;open.add(n);
        }
        void add(Node n,double d,double w,double da) {
            Node q=new Node();
            q.parent=n;q.d=d;q.w=w;q.da=da;q.depth=n.depth+1;
            q.p=n.p.move(d,w,da);
            q.gear=d==0?n.gear:d>0?1:-1;
            boolean change=n.gear!=0 && q.gear!=n.gear;
            q.changes=n.changes+(change?1:0);
            if(q.changes>6 || seen.contains(q.key())) return;
            q.cost=n.cost+abs(d)+abs(w)+.25*abs(da)+(change?.55:0)+(d==0?(w==0?1.8:1.15):0);
            q.rank=q.cost+2.1*q.p.distance(center)+6*abs(wrap(heading-q.p.a));
            open.add(q);
        }
        Node step() {
            while(!open.isEmpty() && !expired()) {
                Node n=open.poll();
                if(seen.contains(n.key())) continue;
                if(n.parent!=null && !clear.test(n.edge(inverse).toArray(new double[0][]))) continue;
                seen.add(n.key());
                expanded++;
                double angle=wrap(heading-n.p.a);
                if(abs(angle)<1e-7) staged.add(n);
                if(n.depth>=12) return n;
                for(double sign:new double[]{1,-1}) {
                    for(double dist:new double[]{.36,.6,1.2}) add(n,sign*dist,0,0);
                    for(double side:new double[]{.15,.3,.45,.6}) if(side<=shift+1e-8) add(n,0,sign*side,0);
                    if(abs(angle)>.001) {
                        if(sign>0 && n.depth==0) for(double deg:new double[]{4,8}) add(n,0,0,copySign(toRadians(deg),angle));
                        for(double deg:new double[]{13,20,32,45}) {
                            double da=copySign(min(abs(angle),toRadians(deg)),angle);
                            add(n,sign*max(.35,abs(da)*radius),0,da);
                            if(sign>0) add(n,0,0,da);
                            if(abs(da)>=abs(angle)) break;
                        }
                        add(n,sign*.36,0,copySign(toRadians(6),angle));
                    }
                }
                return n;
            }
            return null;
        }
    }

    private double[][] connect(Node a,Node b,Pose start,Predicate<double[][]> accept) {
        double dx=b.p.x-a.p.x,dy=b.p.y-a.p.y;
        double d=dx*cos(a.p.a)+dy*sin(a.p.a),w=dy*cos(a.p.a)-dx*sin(a.p.a);
        if(abs(w)>min(1.5,2*shift) || a.changes+b.changes>8) return null;
        for(boolean lateralFirst:new boolean[]{true,false}) {
            if(expired()) return null;
            List<double[]> path=new ArrayList<>();
            path.add(start.radar());
            a.append(path,false);
            Pose p=a.p;
            if(lateralFirst && abs(w)>1e-6) {
                p=p.move(0,w,0);
                path.add(p.radar());
            }
            int n=(int)ceil(abs(d)/.12);
            for(int i=1;i<=n;i++) {
                if((i&63)==0 && expired()) return null;
                path.add(p.move(d*i/n,0,0).radar());
            }
            if(!lateralFirst && abs(w)>1e-6) path.add(b.p.radar());
            b.append(path,true);
            joined++;
            double[][] full=path.toArray(new double[0][]);
            if(accept.test(full)) return full;
        }
        return null;
    }

    // For a cross-aisle entry look around the intersection of the two axes.
    // Keep the original departure-side search for a U-turn.
    static double[] openingAnchor(double[] start,double[] goal) {
        Pose s=Pose.of(start),g=Pose.of(goal);
        double angle=wrap(g.a-s.a);
        if(abs(angle)<toRadians(60) || abs(angle)>=toRadians(120)) return start;
        double d=((g.x-s.x)*sin(g.a)-(g.y-s.y)*cos(g.a))/sin(angle);
        return s.move(d,0,0).radar();
    }

    double[][] search(double[] start,double[] goal,double[] opening,Predicate<double[][]> accept) {
        Pose s=Pose.of(start),g=Pose.of(goal),center=new Pose(opening[0],opening[1],0);
        double middle=s.a+wrap(g.a-s.a)/2;
        List<Tree> trees=new ArrayList<>();
        double[] headings=abs(wrap(g.a-s.a))<toRadians(120)
                ? new double[]{s.a,middle,g.a,middle+PI} : new double[]{middle+PI,middle};
        for(double h:headings) {
            trees.add(new Tree(s,false,center,h));
            trees.add(new Tree(g,true,center,h));
        }
        for(int cycle=0;cycle<240 && !expired();cycle++) {
            // First try to stay aligned with the incoming aisle until the turn.
            int active=headings.length==4 && cycle<20 ? 2 : trees.size();
            for(int i=0;i<active;i++) {
                Tree t=trees.get(i);
                Node n=t.step();
                if(n==null || abs(wrap(n.p.a-t.heading))>1e-7) continue;
                for(Node other:trees.get(i^1).staged) {
                    double[][] result=connect(t.inverse?other:n,t.inverse?n:other,s,accept);
                    if(result!=null) return result;
                    if(expired()) return null;
                }
            }
        }
        return null;
    }
}
