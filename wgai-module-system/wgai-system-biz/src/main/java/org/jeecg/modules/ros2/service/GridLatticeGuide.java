package org.jeecg.modules.ros2.service;

import org.jeecg.modules.ros2.model.ParkingBay;
import java.util.function.Predicate;
import static java.lang.Math.*;

/** Index range on the original GridBased path. Distances are measured at base_link. */
final class GridLatticeGuide {
    final int entry,exit;
    GridLatticeGuide(int entry,int exit) { this.entry=entry; this.exit=exit; }

    static GridLatticeGuide find(double[][] path,double padding,double tight,Predicate<double[][]> free) {
        if (path.length<3 || path.length>5000) return null;
        double[] s=new double[path.length];
        for (int i=1;i<path.length;i++) {
            double ds=NarrowPassages.distance(path[i-1],path[i]);
            if (!(ds<=1.5)) return null;
            s[i]=s[i-1]+ds;
        }
        int left=0,right=0,previous=0,first=-1,last=-1;
        double sampled=-1;
        for (int i=1;i<path.length-1;i++) {
            double along=ManeuverService.parkingOffset(path[i-1],path[i],false);
            int dir=abs(along)<.001?0:along>0?1:-1;
            boolean cusp=dir!=0 && previous==-dir;
            if (dir!=0) previous=dir;
            if (!cusp && s[i]-sampled<.20) continue;
            sampled=s[i];
            while (left<i && s[i]-s[left+1]>=.40) left++;
            right=max(i,right);
            while (right+1<path.length && s[right]-s[i]<.40) right++;
            double bend=abs(NavigationGeometry.wrap(path[right][2]-path[left][2]));
            if (!cusp && bend<toRadians(7)) continue;
            if (free.test(ParkingBay.sweptFootprint(path[i],0,max(padding,tight)))) continue;
            if (first<0) first=i;
            // Limit the optional search to one connected cluster per preview.
            if (s[i]-s[last<0?first:last]>1.5 || s[i]-s[first]>3.0) break;
            last=i;
        }
        if (first<0) return null;
        int a=first,b=last;
        while (a>0 && s[first]-s[a]<1.6) a--;
        while (b+1<path.length && s[b]-s[last]<1.6) b++;
        if (s[a]<.65) a=0;
        if (s[path.length-1]-s[b]<.65) b=path.length-1;
        return new GridLatticeGuide(a,b);
    }

    static GridLatticeGuide around(double[][] path,int hit) {
        int a=hit,b=hit;
        for(double d=0;a>0 && d<1.6;a--) d+=NarrowPassages.distance(path[a],path[a-1]);
        for(double d=0;b+1<path.length && d<1.6;b++) d+=NarrowPassages.distance(path[b],path[b+1]);
        return new GridLatticeGuide(a,b);
    }

    GridLatticeGuide wider(double[][] path) {
        int a=entry,b=exit;
        for(double d=0;a>0 && d<.6;a--) d+=NarrowPassages.distance(path[a],path[a-1]);
        for(double d=0;b+1<path.length && d<.6;b++) d+=NarrowPassages.distance(path[b],path[b+1]);
        if(a==entry && b==exit) return null;
        return new GridLatticeGuide(a,b);
    }

    double[][] splice(double[][] grid,double[][] local) {
        if (local==null || local.length<2) throw new IllegalArgumentException("窄弯局部路线为空");
        for (int end=0;end<2;end++) {
            double[] p=grid[end==0?entry:exit],q=local[end==0?0:local.length-1];
            if (NarrowPassages.distance(p,q)>.08 || abs(NavigationGeometry.wrap(p[2]-q[2]))>toRadians(2))
                throw new IllegalArgumentException("局部路线未对准引导点");
        }
        double[][] joined=new double[entry+local.length+grid.length-1-exit][];
        System.arraycopy(grid,0,joined,0,entry);
        System.arraycopy(local,0,joined,entry,local.length);
        System.arraycopy(grid,exit+1,joined,entry+local.length,grid.length-1-exit);
        return joined;
    }
}
