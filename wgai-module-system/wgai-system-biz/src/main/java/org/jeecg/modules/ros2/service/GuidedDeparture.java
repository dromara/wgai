package org.jeecg.modules.ros2.service;

import java.util.*;
import java.util.function.Predicate;
import org.jeecg.modules.ros2.model.ParkingBay;
import static java.lang.Math.*;
import static org.jeecg.modules.ros2.service.NavigationGeometry.wrap;
import static org.jeecg.modules.ros2.service.ObstacleGuardService.*;

/** Bounded alternative for a forward or reversing departure into a cross aisle. All coordinates here are base_link. */
final class GuidedDeparture {
    private final double radius, pad, margin, shift, reverse;
    private final Predicate<double[][]> free;

    GuidedDeparture(double radius,double pad,double margin,double shift,double reverse,Predicate<double[][]> free) {
        this.radius=radius;
        this.pad=pad;
        this.margin=margin;
        this.shift=shift;
        this.reverse=reverse;
        this.free=free;
    }

    private static final class Pose {
        final double x,y,a;
        Pose(double x,double y,double a) {this.x=x; this.y=y; this.a=a;}
        Pose(double[] radar) {
            double[] p=NarrowPassages.center(radar);
            x=p[0]; y=p[1]; a=radar[2];
        }
        double[] radar() {
            return new double[]{x-cos(a)*CHASSIS_X+sin(a)*CHASSIS_Y,
                    y-sin(a)*CHASSIS_X-cos(a)*CHASSIS_Y,wrap(a)};
        }
        Pose move(double d,double w) {
            return new Pose(x+d*cos(a)-w*sin(a),y+d*sin(a)+w*cos(a),a);
        }
        Pose arc(double delta,double r) {
            return new Pose(x+r*(sin(a+delta)-sin(a)),y+r*(cos(a)-cos(a+delta)),a+delta);
        }
    }

    private static void arc(List<double[]> path,Pose p,double delta,double r) {
        int n=(int)ceil(abs(delta)/toRadians(3));
        for(int i=1;i<=n;i++) path.add(p.arc(delta*i/n,r).radar());
    }

    private boolean clear(Pose p,double w) {
        return free.test(ParkingBay.sweptFootprint(p.radar(),0,pad,w==0?0:w+copySign(margin,w)));
    }

    // Finish tangent to the target using a cubic lane change with zero endpoint slopes.
    private boolean finish(List<double[]> path,Pose p,Pose end,double r) {
        double angle=wrap(end.a-p.a);
        Pose t=p.arc(angle,r);
        double dx=end.x-t.x,dy=end.y-t.y;
        double length=dx*cos(end.a)+dy*sin(end.a),side=dy*cos(end.a)-dx*sin(end.a);
        if(length<.4 || 6*abs(side)*radius>length*length) return false;
        arc(path,p,angle,r);
        int n=(int)ceil(hypot(length,side*1.5)/.1);
        for(int i=1;i<=n;i++) {
            double u=(double)i/n;
            Pose q=t.move(length*u,side*u*u*(3-2*u));
            path.add(new Pose(q.x,q.y,end.a+atan2(6*side*u*(1-u),length)).radar());
        }
        return true;
    }

    // Positive distance to a reversing cusp, negative distance to a forward aisle intersection.
    static double departure(double[][] guide,int exit,double[] start,double[] goal) {
        for(int i=1;i<=exit;i++) {
            double along=ManeuverService.parkingOffset(guide[i-1],guide[i],false);
            if(abs(along)<=.001) continue;
            if(along<0) break;
            Pose a=new Pose(start),b=new Pose(goal);
            double cross=sin(b.a-a.a);
            if(abs(cross)<.1) return 0;
            double travel=((b.x-a.x)*sin(b.a)-(b.y-a.y)*cos(b.a))/cross;
            return -max(0,travel);
        }
        return departure(guide,exit);
    }

    static double departure(double[][] guide,int exit) {
        double d=0;
        for(int i=1;i<=exit;i++) {
            if(ManeuverService.parkingOffset(guide[i-1],guide[i],false)>.001) return d;
            d+=NarrowPassages.distance(guide[i-1],guide[i]);
        }
        return 0;
    }

    // Offset away from the turn before backing on lock, then cross the aisle in stages.
    private double[][] offsetTurn(double[] start,double[] goal,double cusp,RouteRadar radar,long deadline,
            java.util.function.BooleanSupplier cancelled,Predicate<double[][]> accept) {
        Pose s=new Pose(start),end=new Pose(goal);
        double sign=signum(wrap(end.a-s.a)),r=sign*radius;
        for(double delta:new double[]{0,-.1,-.2,-.3,.1,.2,.3}) {
            double d=cusp-.55+delta;
            if(d<.34 || d+.34>reverse) continue;
            Pose a=s.move(-d,0);
            if(!free.test(ParkingBay.sweptFootprint(a.radar(),d,pad))) continue;
            for(double side:new double[]{.25,.15,.35,.1,0,.45}) {
                if(side>shift || !clear(a,-sign*side)) continue;
                Pose b=a.move(0,-sign*side);
                for(double back:new double[]{.34,.40,.46,.52}) {
                    if(cancelled.getAsBoolean() || System.nanoTime()>=deadline || Thread.currentThread().isInterrupted()) return null;
                    if(d+back>reverse) continue;
                    for(double scale:new double[]{1,1.35,1.7}) {
                        double br=r*scale;
                        Pose c=b.arc(back/br,-br);
                        if(!clear(c,0) || !radar.shiftStart(c.radar())) continue;
                        List<double[]> bend=new ArrayList<>();
                        bend.add(b.radar());
                        arc(bend,b,back/br,-br);
                        if(radar.blockedGuide(bend.toArray(new double[0][]))>=0) continue;
                        for(int i=1;i<=12;i++) {
                            double w=sign*i*.10;
                            if(abs(w)>min(1.5,2*shift+1e-6) || !clear(c,w)) break;
                            Pose h=c.move(0,w);
                            if(!radar.shiftStart(h.radar())) continue;
                            for(double extra:new double[]{0,.34,.39,.42,.46,.52}) {
                                if(d+back+extra>reverse) continue;
                                Pose j=h.arc(extra/r,-r);
                                if(!clear(j,0)) continue;
                                for(int m=0;m<=(extra==0?0:6);m++) {
                                    if(System.nanoTime()>=deadline || cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) return null;
                                    double u=sign*m*.10;
                                    if(abs(u)>shift+1e-6 || !clear(j,u)) break;
                                    Pose f=j.move(0,u);
                                    double sweep=wrap(end.a-f.a);
                                    if(!clear(f.arc(sweep*.25,r),0) || !clear(f.arc(sweep*.55,r),0)) continue;
                                    List<double[]> path=new ArrayList<>();
                                    path.add(start);
                                    int samples=(int)ceil(d/.15);
                                    for(int l=1;l<=samples;l++) path.add(s.move(-d*l/samples,0).radar());
                                    if(side>0) path.add(b.radar());
                                    path.addAll(bend.subList(1,bend.size()));
                                    path.add(h.radar());
                                    if(extra>0) arc(path,h,extra/r,-r);
                                    if(m>0) path.add(f.radar());
                                    if(!finish(path,f,end,r)) continue;
                                    double[][] candidate=path.toArray(new double[0][]);
                                    if(accept.test(candidate)) return candidate;
                                }
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    /** Try the simpler templates first, then expand only validated motion prefixes. */
    double[][] searchWithAdjustments(double[] start,double[] goal,double cusp,RouteRadar radar,
            CornerPlanner checks,java.util.function.BooleanSupplier cancelled,Predicate<double[][]> accept) {
        long begin=System.nanoTime();
        if(cancelled.getAsBoolean()) return null;
        if(cusp>0) {
            double[][] simple=search(start,goal,cusp,begin+650000000L,radar,accept);
            if(simple!=null || cancelled.getAsBoolean()) return simple;
            if(radar!=null) {
                double[][] offset=offsetTurn(start,goal,cusp,radar,begin+1500000000L,cancelled,accept);
                if(offset!=null || cancelled.getAsBoolean()) return offset;
            }
        }
        return adjust(start,goal,cusp,radar,checks,cancelled,begin+3000000000L,accept);
    }

    private static final class State {
        Pose p;
        List<double[]> path;
        int direction,changes,steps,kind;
        double cost,rank,back;
        String key() {
            return round(p.x/.06)+":"+round(p.y/.06)+":"+round(toDegrees(wrap(p.a))/3)
                    +":"+direction+":"+kind+":"+round(back/.4)+":"+changes;
        }
    }

    int expanded,blockedGeometry,blockedRadar,reverseExpanded,connections;
    double[][] closestSuffix;

    private static final class Frontier {
        final PriorityQueue<State> open=new PriorityQueue<>(Comparator.comparingDouble(n->n.rank));
        final Map<String,Double> costs=new HashMap<>();
        final List<State> closed=new ArrayList<>();
        Frontier(double[] pose) {
            State root=new State();
            root.p=new Pose(pose);
            root.path=Collections.singletonList(pose);
            add(root);
        }
        void add(State n) {
            open.add(n);
            costs.put(n.key(),n.cost);
        }
    }

    private static void straight(List<double[]> path,Pose p,double distance) {
        int n=(int)ceil(abs(distance)/.15);
        for(int i=1;i<=n;i++) path.add(p.move(distance*i/n,0).radar());
    }

    // Connect the two tangent lines by a signed arc. Both straight lengths may be negative.
    private double[][] bridge(State from,State to,Predicate<double[][]> accept,long deadline) {
        Pose a=from.p,b=to.p;
        double yaw=wrap(b.a-a.a);
        if(abs(yaw)>toRadians(100) || hypot(a.x-b.x,a.y-b.y)>3.5) return null;
        for(double r:new double[]{copySign(radius,yaw),-copySign(radius,yaw),0}) {
            if(System.nanoTime()>=deadline || Thread.currentThread().isInterrupted()) return null;
            Pose arcEnd=a.arc(yaw,r);
            double dx=b.x-arcEnd.x,dy=b.y-arcEnd.y;
            double x=dx*cos(a.a)+dy*sin(a.a),y=dy*cos(a.a)-dx*sin(a.a);
            boolean lateral=abs(yaw)<.001 || r==0;
            double tail=lateral?0:y/sin(yaw);
            double lead=x-tail*cos(yaw);
            if(abs(lead)+abs(tail)>3.8 || (lateral && abs(y)>2*shift)) continue;
            Pose q=a.move(lead,0);
            if(!clear(q,lateral?y:0) || (!lateral && !clear(q.arc(yaw*.5,r),0))) continue;
            List<double[]> full=new ArrayList<>(from.path);
            straight(full,a,lead);
            if(lateral && abs(y)>1e-8) {
                q=q.move(0,y);
                full.add(q.radar());
            }
            if(abs(yaw)>1e-8) arc(full,q,yaw,r);
            straight(full,q.arc(yaw,r),tail);
            full.addAll(to.path.subList(1,to.path.size()));
            double[][] candidate=full.toArray(new double[0][]);
            connections++;
            if(accept.test(candidate)) return candidate;
            if(abs(yaw)<.001) break;
        }
        // For close frontiers try the opposite order: steer first, then translate
        // in the goal-side frame. The complete path must pass the execution checks.
        if(hypot(a.x-b.x,a.y-b.y)<1.8 && abs(yaw)<toRadians(75)) {
            for(double r:new double[]{copySign(radius,yaw),-copySign(radius,yaw),0}) {
                if(System.nanoTime()>=deadline || Thread.currentThread().isInterrupted()) return null;
                Pose t=a.arc(yaw,r);
                double dx=b.x-t.x,dy=b.y-t.y;
                double along=dx*cos(b.a)+dy*sin(b.a),side=dy*cos(b.a)-dx*sin(b.a);
                if(abs(side)>2*shift || abs(along)>1.5) continue;
                List<double[]> full=new ArrayList<>(from.path);
                if(r==0 && abs(yaw)>1e-8) full.add(t.radar());
                else if(abs(yaw)>1e-8) arc(full,a,yaw,r);
                if(abs(side)>1e-8) {
                    t=t.move(0,side);
                    full.add(t.radar());
                }
                straight(full,t,along);
                full.addAll(to.path.subList(1,to.path.size()));
                double[][] candidate=full.toArray(new double[0][]);
                connections++;
                if(accept.test(candidate)) return candidate;
            }
        }
        if(System.nanoTime()>=deadline || Thread.currentThread().isInterrupted()) return null;
        // A side offset before the arc can avoid an infeasible stop on a short tangent.
        if(abs(yaw)>.12 && abs(yaw)<1.51) {
            double r=copySign(radius,yaw);
            Pose t=a.arc(yaw,r);
            double dx=b.x-t.x,dy=b.y-t.y;
            double tail=(dx*cos(a.a)+dy*sin(a.a))/cos(yaw);
            double offset=dy*cos(a.a)-dx*sin(a.a)-tail*sin(yaw);
            if(abs(tail)<2.5 && abs(offset)>.05 && abs(offset)<=2*shift && clear(a,offset)) {
                Pose q=a.move(0,offset);
                List<double[]> full=new ArrayList<>(from.path);
                full.add(q.radar());
                arc(full,q,yaw,r);
                straight(full,q.arc(yaw,r),tail);
                full.addAll(to.path.subList(1,to.path.size()));
                connections++;
                double[][] candidate=full.toArray(new double[0][]);
                if(accept.test(candidate)) return candidate;
            }
        }
        return null;
    }

    // Diagnostic prefix only. It must never be dispatched as a route.
    double[][] closest;
    int spinsTried,changesTried,shiftsTried;

    double[][] adjust(double[] start,double[] goal,double cusp,RouteRadar radar,CornerPlanner checks,
            java.util.function.BooleanSupplier cancelled,long deadline,Predicate<double[][]> accept) {
        Pose s=new Pose(start),end=new Pose(goal);
        double sign=signum(wrap(end.a-s.a));
        Frontier startTree=new Frontier(start),goalTree=new Frontier(goal);
        double suffixScore=Double.POSITIVE_INFINITY;
        State head=null,tail=null;
        Pose corner=s.move(-cusp,0);
        closestSuffix=null;
        connections=reverseExpanded=0;
        double best=Double.POSITIVE_INFINITY;
        expanded=blockedGeometry=blockedRadar=0;
        closest=null;
        spinsTried=changesTried=shiftsTried=0;
        // Signed travel, heading change, lateral displacement. Travel above the stop minimum.
        List<double[]> moves=new ArrayList<>();
        for(double d:new double[]{-.40,-.65,.40,.65,-.34,.34}) {
            moves.add(new double[]{d,0,0});
            for(double factor:new double[]{1,.5,-.5,-1})
                moves.add(new double[]{d,sign*factor*abs(d)/radius,0});
        }
        for(double side:new double[]{sign,-sign}) {
            for(double w:new double[]{.12,.25,.40,.60})
                if(w<=shift+1e-6) moves.add(new double[]{0,0,side*w});
            for(double deg:new double[]{4,10,20}) moves.add(new double[]{0,side*toRadians(deg),0});
        }
        // Approach the cross aisle along the goal tangent before trying tighter compound turns.
        Pose gate=corner.move(0,sign*radius);
        List<double[]> approachMoves=new ArrayList<>();
        for(double d:new double[]{1.15,.65}) {
            approachMoves.add(new double[]{d,0,0});
            for(double k:new double[]{.35,-.35,.75,-.75})
                approachMoves.add(new double[]{d,k*d/radius,0});
        }
        while((!startTree.open.isEmpty() || !goalTree.open.isEmpty()) && expanded<180) {
            boolean inverse=startTree.open.isEmpty() || (!goalTree.open.isEmpty() && expanded%7==1);
            Frontier tree=inverse?goalTree:startTree, opposite=inverse?startTree:goalTree;
            State n=tree.open.poll();
            if(n.cost>tree.costs.get(n.key())) continue;
            if(cancelled.getAsBoolean() || System.nanoTime()>=deadline || Thread.currentThread().isInterrupted()) return null;
            expanded++;
            if(inverse) reverseExpanded++;
            tree.closed.add(n);
            int attempts=0;
            for(int i=opposite.closed.size()-1;i>=0 && attempts<4;i--) {
                if(cancelled.getAsBoolean() || System.nanoTime()>=deadline) return null;
                State other=opposite.closed.get(i);
                if(n.steps+other.steps>20 || hypot(other.p.x-n.p.x,other.p.y-n.p.y)>3.5) continue;
                int before=connections;
                double[][] joined=bridge(inverse?other:n,inverse?n:other,accept,deadline);
                if(joined!=null) return joined;
                if(connections!=before) attempts++;
            }
            double yaw=wrap(end.a-n.p.a);
            if(!inverse && abs(yaw)<toRadians(85)) {
                List<double[]> full=new ArrayList<>(n.path);
                if(finish(full,n.p,end,copySign(radius,yaw))) {
                    double[][] candidate=full.toArray(new double[0][]);
                    if(accept.test(candidate)) return candidate;
                }
            }
            if(n.steps>=14) continue;
            boolean approach=inverse && hypot(gate.x-n.p.x,gate.y-n.p.y)>1.35 && n.steps<6;
            for(double[] move:approach?approachMoves:moves) {
                if(cancelled.getAsBoolean() || System.nanoTime()>=deadline || Thread.currentThread().isInterrupted()) return null;
                double d=move[0],turn=move[1],w=move[2];
                State next=new State();
                next.kind=d!=0?1:w!=0?2:3;
                next.direction=d==0?n.direction:d>0?1:-1;
                boolean change=n.direction!=0 && next.direction!=n.direction;
                next.changes=n.changes+(change?1:0);
                next.back=d>0?0:n.back-d;
                if(next.back>reverse || next.changes>8) continue;
                // d, turn and w are always in the direction of execution.
                double sense=inverse?-1:1;
                Pose p=turn==0?n.p.move(sense*d,sense*w):n.p.arc(sense*turn,d/turn);
                if(hypot(p.x-s.x,p.y-s.y)>max(abs(cusp)+3,hypot(end.x-s.x,end.y-s.y)+1)
                        || abs(wrap(end.a-p.a))>toRadians(135)) continue;
                next.p=p;
                next.steps=n.steps+1;
                next.cost=n.cost+abs(d)+abs(w)+abs(turn)*.3+(change?.7:0)+(next.kind==1?0:next.kind==2?.4:.65);
                String key=next.key();
                if(tree.costs.getOrDefault(key,Double.POSITIVE_INFINITY)<=next.cost) continue;
                if(next.kind==3) spinsTried++;
                if(next.kind==2) shiftsTried++;
                if(change) changesTried++;
                if(!clear(p,0)) {
                    blockedGeometry++;
                    continue;
                }
                List<double[]> edge=new ArrayList<>();
                Pose source=inverse?p:n.p;
                edge.add(source.radar());
                if(d!=0 && turn!=0) arc(edge,source,turn,d/turn);
                else edge.add((inverse?n.p:p).radar());
                NarrowPassages.Zone z=new NarrowPassages.Zone();
                z.entry=edge.get(0); z.exit=edge.get(edge.size()-1);
                try {
                    z.segments=LatticeRoute.split(edge.toArray(new double[0][]),shift);
                    NarrowPassages.validateSegments(z,pad,radius,free,checks,false);
                } catch(IllegalArgumentException rejected) {
                    blockedGeometry++;
                    continue;
                }
                if(!radar.clear(z.segments)) {
                    blockedRadar++;
                    continue;
                }
                double along=-signum(cusp)*((p.x-s.x)*cos(s.a)+(p.y-s.y)*sin(s.a));
                double score=hypot(end.x-p.x,end.y-p.y)+2.6*abs(wrap(end.a-p.a))+1.5*max(0,abs(cusp)-along);
                boolean improved=false;
                if(inverse) {
                    double range=hypot(gate.x-p.x,gate.y-p.y);
                    score=hypot(corner.x-p.x,corner.y-p.y)+.65*abs(wrap(p.a-s.a));
                    if(approach) score=range+1.4*abs(wrap(p.a-end.a))+1.15;
                    next.path=new ArrayList<>(edge);
                    next.path.addAll(n.path.subList(1,n.path.size()));
                    if(score<suffixScore) {
                        suffixScore=score;
                        tail=next;
                        improved=true;
                        closestSuffix=next.path.toArray(new double[0][]);
                    }
                } else {
                    next.path=new ArrayList<>(n.path);
                    next.path.addAll(edge.subList(1,edge.size()));
                }
                next.rank=next.cost+2.4*score;
                if(!inverse && score<best) {
                    best=score;
                    head=next;
                    improved=true;
                    closest=next.path.toArray(new double[0][]);
                }
                // Try an improved pair immediately, even if the time budget expires
                // before both nodes are popped from their queues.
                if(improved && head!=null && tail!=null && head.steps+tail.steps<=20) {
                    double[][] joined=bridge(head,tail,accept,deadline);
                    if(joined!=null) return joined;
                }
                tree.add(next);
            }
        }
        return null;
    }


    // The acceptance callback checks the complete trajectory, including hardware and saved zones.
    double[][] search(double[] start,double[] goal,double cusp,long deadline,Predicate<double[][]> accept) {
        return search(start,goal,cusp,deadline,null,accept);
    }

    double[][] search(double[] start,double[] goal,double cusp,long deadline,RouteRadar radar,Predicate<double[][]> accept) {
        Pose s=new Pose(start),end=new Pose(goal);
        double turn=wrap(end.a-s.a),sign=signum(turn),r=sign*radius;
        if(!(radius>0 && shift>0 && reverse>.32 && cusp>.5 && cusp<5)
                || abs(turn)<toRadians(60) || abs(turn)>toRadians(120)
                || hypot(s.x-end.x,s.y-end.y)>12) return null;
        // Prefer one lateral leg. A second is separated by a stoppable reverse arc.
        for(int stage=0;stage<2;stage++) {
            for(int deg=8;deg<=22;deg+=2) {
                double bend=sign*toRadians(deg);
                // Straight first, then try both the minimum-radius and a gentler departure.
                for(int variant=0;variant<=(radar==null?4:8);variant++) {
                    int early=variant==0?0:2*(1+(variant-1)%4);
                    double approach=variant<=4?-r:-sign*max(4.5,radius);
                    if(early>0 && radar!=null && !radar.reverseStart(start,1/approach)) continue;
                    double first=sign*toRadians(early);
                    Pose a=s.arc(first,approach);
                    if(!clear(a,0)) continue;
                    double arcs=abs(first*approach)+radius*abs(bend-first);
                    for(int k=0;k<=64;k++) {
                        if(System.nanoTime()>=deadline || Thread.currentThread().isInterrupted()) return null;
                        double d=round((cusp-arcs)*40)/40.0+(k%2==0?k/2:-(k+1)/2)*.025;
                        double back=d+arcs;
                        if(d<.35 || back>reverse) continue;
                        Pose b=a.move(-d,0),c=b.arc(bend-first,-r);
                        if(!clear(c,0) || !clear(b,0)) continue;
                        if(radar!=null && !radar.shiftStart(c.radar())) continue;
                        for(int i=1;i<=12;i++) {
                            double w=sign*i*.1;
                            if(abs(w)>2*shift+1e-6 || !clear(c,w)) break;
                            Pose h=c.move(0,w);
                            if(radar!=null && !radar.shiftStart(h.radar())) break;
                            for(double extra:stage==0?new double[]{0}:new double[]{.34,.36,.39,.44,.49,.54}) {
                                if(back+extra>reverse) continue;
                                double da=extra/r;
                                Pose j=h.arc(da,-r);
                                if(!clear(j,0)) continue;
                                for(int m=stage;m<=(stage==0?0:6);m++) {
                                    if(System.nanoTime()>=deadline || Thread.currentThread().isInterrupted()) return null;
                                    double u=sign*m*.1;
                                    if(abs(u)>shift+1e-6 || (m>0 && !clear(j,u))) break;
                                    Pose f=j.move(0,u);
                                    double sweep=wrap(end.a-f.a);
                                    if(!clear(f.arc(sweep*.15,r),0) || !clear(f.arc(sweep*.33,r),0)) continue;
                                    List<double[]> path=new ArrayList<>();
                                    path.add(start);
                                    arc(path,s,first,approach);
                                    int n=(int)ceil(d/.15);
                                    for(int l=1;l<=n;l++) path.add(a.move(-d*l/n,0).radar());
                                    arc(path,b,bend-first,-r);
                                    path.add(h.radar());
                                    if(m>0) {
                                        arc(path,h,da,-r);
                                        path.add(f.radar());
                                    }
                                    if(!finish(path,f,end,r)) continue;
                                    double[][] candidate=path.toArray(new double[0][]);
                                    if(accept.test(candidate)) return candidate;
                                }
                            }
                        }
                    }
                }
            }
        }
        return null;
    }
}
