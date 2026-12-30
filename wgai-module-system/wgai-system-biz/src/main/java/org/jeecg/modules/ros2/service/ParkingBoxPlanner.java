package org.jeecg.modules.ros2.service;

import org.jeecg.modules.ros2.model.ParkingBay;
import java.util.*;
import java.util.function.*;
import static java.lang.Math.*;
import static org.jeecg.modules.ros2.service.ObstacleGuardService.*;

/** Estimate a single closed-end bay from paired side walls, in chassis-centre coordinates. */
public final class ParkingBoxPlanner {
    public String mapName;
    public double[] box;
    public interface Grid {
        // occupied = 1, free = 0, unknown/outside = -1
        int cell(double x,double y);
        boolean free(double[][] polygon);
    }
    private static final double REAR=CHASSIS_X-FOOTPRINT_BACK_M;
    private static final double FRONT=FOOTPRINT_FRONT_M-CHASSIS_X;
    private static final double HALF=(FOOTPRINT_LEFT_M+FOOTPRINT_RIGHT_M)/2;

    private static class Axis {
        double x,y,h,c,s,score,width;
        Axis(double x,double y,double yaw) {
            this.x=x;this.y=y;h=yaw;c=cos(h);s=sin(h);
        }
        double[] pose(double forward) {
            return new double[]{x+(forward-CHASSIS_X)*c+CHASSIS_Y*s,
                    y+(forward-CHASSIS_X)*s-CHASSIS_Y*c,h};
        }
        double side(Grid g,double u,int sign,double step,double limit) {
            for(double t=0;t<=limit;t+=step) {
                int v=g.cell(x+c*u-s*sign*t,y+s*u+c*sign*t);
                if(v!=0) return v==1?t:Double.NaN;
            }
            return Double.NaN;
        }
    }

    // Test each unoriented line once. Estimate its lateral correction from the wall midpoints.
    private Axis fit(Grid grid,double step,double pad) {
        if(box==null || box.length!=4 || !Arrays.stream(box).allMatch(Double::isFinite))
            throw new IllegalArgumentException("请框选完整的单个车位");
        double w=box[2]-box[0],d=box[3]-box[1];
        if(min(w,d)<1 || hypot(w,d)<FRONT+REAR || max(w,d)>30)
            throw new IllegalArgumentException("请沿车位外缘框选一个车位，包含两侧边界和库底");
        double x=(box[0]+box[2])/2,y=(box[1]+box[3])/2;
        Axis best=null;
        for(int deg=0;deg<180;deg++) {
            Axis a=new Axis(x,y,toRadians(deg));
            if(abs(a.c)*(FRONT+REAR)+abs(a.s)*2*HALF>w+1 ||
               abs(a.s)*(FRONT+REAR)+abs(a.c)*2*HALF>d+1) continue;
            double sum=0,sum2=0,width=0,w2=0,first=0,last=0;
            int count=0;
            for(int k=-12;k<=12;k++) {
                double u=k*.2;
                double l=a.side(grid,u,1,step,4.5),r=a.side(grid,u,-1,step,4.5);
                double span=l+r;
                if(!Double.isFinite(span) || span<2*(HALF+pad)-step || span>6.5) continue;
                double mid=(l-r)/2;
                sum+=mid;sum2+=mid*mid;width+=span;w2+=span*span;
                if(count++==0) first=u;
                last=u;
            }
            if(count<6 || last-first<1.2) continue;
            double offset=sum/count;
            a.width=width/count;
            double residual=sqrt(max(0,sum2/count-offset*offset+.25*(w2/count-a.width*a.width)));
            if(residual>.16 || abs(offset)>min(1.2,a.width*.4)) continue;
            a.x-=a.s*offset;a.y+=a.c*offset;
            if(a.x<box[0] || a.x>box[2] || a.y<box[1] || a.y>box[3]) continue;
            a.score=residual+.003*(25-count)+.02*abs(offset);
            if(best==null || a.score<best.score) best=a;
        }
        if(best==null) throw new IllegalArgumentException("无法确认平行库边或净宽不足，请框住单个车位，或手动指定车位");
        return best;
    }

    // 对正点还应容纳接近段实际停车误差，避免旋转圆恰好贴住墙面。
    public static final double ENTRY_RESERVE_M = 0.32;

    public ParkingBay recognize(Grid grid,double resolution,double pad,double radius,DoublePredicate allowed) {
        if(!(resolution>=.005 && resolution<=.25 && radius>0 && Double.isFinite(radius)))
            throw new IllegalArgumentException("地图分辨率或旋转净空参数无效");
        double step=resolution*.5;
        Axis line=fit(grid,step,pad);
        double front=wall(grid,line,1,step), back=wall(grid,line,-1,step);
        if(!Double.isFinite(min(front,back)) || abs(front-back)<.75)
            throw new IllegalArgumentException("无法区分库底和出口，请将库底框入，或手动指定车头方向");
        Axis a=new Axis(line.x,line.y,NavigationGeometry.wrap(line.h+(front<back?PI:0)));
        // Preserve the selected longitudinal centre unless the rear would overlap the end wall.
        double shift=max(0,REAR+pad+2*resolution-min(front,back));
        if(shift>1.2) throw new IllegalArgumentException("框选中心离库底过近，请重新框选");
        a.x+=shift*a.c;a.y+=shift*a.s;
        double[] p=a.pose(0);
        if(!grid.free(ParkingBay.sweptFootprint(p,0,pad)))
            throw new IllegalArgumentException("停车车身或安全余量与库边、未知区域冲突，请核对框选");
        double mouth=Double.NaN;
        int open=0;
        for(int i=0;i<=200;i++) {
            double u=i*.1;
            double extent=line.width/2+.35;
            if(clearSection(grid,a,u,extent,step)) open++;
            else open=0;
            if(open>=8) { mouth=u-.7;break; }
        }
        if(!Double.isFinite(mouth)) throw new IllegalArgumentException("沿中线未找到两侧均开阔的库口");
        double r=max(radius,hypot(max(REAR,FRONT)+pad,HALF+pad)) + ENTRY_RESERVE_M;
        for(int dm=(int)ceil((mouth+REAR+pad+resolution)*10);dm<=200;dm++) {
            double distance=dm/10.0;
            if(!grid.free(ParkingBay.sweptFootprint(p,distance,pad))) break;
            if(!grid.free(turningArea(a.x+distance*a.c,a.y+distance*a.s,r))) continue;
            if(!allowed.test(distance))
                throw new IllegalArgumentException(String.format(Locale.ROOT,
                        "库外对正需连续倒车 %.2f 米，超过固定车位入库倒车上限或倒车未启用，未生成路线",distance));
            ParkingBay bay=new ParkingBay();
            bay.mapName=mapName;bay.parking=p;bay.staging=a.pose(distance);
            ParkingBay aligned=bay.aligned();
            if (!allowed.test(aligned.distanceM())) throw new IllegalArgumentException("倒车距离达到固定车位入库倒车上限，请检查车位");
            return aligned;
        }
        throw new IllegalArgumentException("库外没有同时满足整车出库口、旋转净空和连续直线倒入的接入点");
    }

    // Circumscribed polygon conservatively covers the full turning disk.
    public static double[][] turningArea(double x,double y,double radius) {
        if (!(radius>0) || !Double.isFinite(radius)) throw new IllegalArgumentException("旋转半径无效");
        double outer=radius/cos(PI/32);
        double[][] disc=new double[32][2];
        for(int i=0;i<disc.length;i++) {
            disc[i][0]=x+outer*cos(i*PI/16);
            disc[i][1]=y+outer*sin(i*PI/16);
        }
        return disc;
    }

    private double wall(Grid g,Axis a,int sign,double step) {
        double[] hits=new double[5];
        Arrays.fill(hits,Double.POSITIVE_INFINITY);
        double maxDepth=(abs(a.c)*(box[2]-box[0])+abs(a.s)*(box[3]-box[1]))/2+REAR;
        for(int i=0;i<5;i++) for(double t=0;t<=maxDepth;t+=step) {
            double v=(i-2)*HALF*.4;
            int cell=g.cell(a.x+sign*a.c*t-a.s*v,a.y+sign*a.s*t+a.c*v);
            if(cell!=0) { if(cell==1) hits[i]=t; break; }
        }
        Arrays.sort(hits);
        return hits[2];
    }

    private static boolean clearSection(Grid g,Axis a,double u,double extent,double step) {
        for(double v=-extent;v<=extent;v+=step)
            if(g.cell(a.x+u*a.c-v*a.s,a.y+u*a.s+v*a.c)!=0) return false;
        return true;
    }
}
