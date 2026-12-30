package org.jeecg.modules.ros2.service;

import com.google.gson.JsonObject;
import java.util.*;
import static java.lang.Math.*;

/** Read-only replay of the Humble footprint raster. Never used to authorize motion. */
final class LatticeCollisionSnapshot {
    final double resolution, ox, oy;
    final int width, height;
    private final byte[] costs;

    LatticeCollisionSnapshot(JsonObject response) {
        JsonObject map = response.getAsJsonObject("map");
        JsonObject meta = map.getAsJsonObject("metadata");
        JsonObject origin = meta.getAsJsonObject("origin");
        if (!"map".equals(map.getAsJsonObject("header").get("frame_id").getAsString())
                || abs(origin.getAsJsonObject("orientation").get("z").getAsDouble()) > 1e-6)
            throw new IllegalArgumentException("全局代价地图坐标系不匹配");
        resolution = meta.get("resolution").getAsDouble();
        ox = origin.getAsJsonObject("position").get("x").getAsDouble();
        oy = origin.getAsJsonObject("position").get("y").getAsDouble();
        width = meta.get("size_x").getAsInt();
        height = meta.get("size_y").getAsInt();
        long count = (long)width * height;
        if (width<=0 || height<=0 || count>8000000 || !(resolution>=.001 && resolution<=1)
                || !Double.isFinite(ox) || !Double.isFinite(oy)) throw new IllegalArgumentException("地图尺寸异常");
        if (map.get("data").isJsonArray()) {
            com.google.gson.JsonArray data = map.getAsJsonArray("data");
            if (data.size()!=count) throw new IllegalArgumentException("数据长度异常");
            costs = new byte[data.size()];
            for (int i=0;i<costs.length;i++) costs[i]=(byte)data.get(i).getAsInt();
        } else {
            costs = Base64.getDecoder().decode(map.get("data").getAsString());
        }
        if (costs.length!=count) throw new IllegalArgumentException("地图不完整");
    }

    private int col(double x) { return (int)floor((x-ox)/resolution); }
    private int row(double y) { return (int)floor((y-oy)/resolution); }
    private double x(int i) { return ox+(i+.5)*resolution; }
    private double y(int j) { return oy+(j+.5)*resolution; }
    private void requireInside(int i,int j) {
        if (i<0 || j<0 || i>=width || j>=height) throw new IllegalArgumentException("超出地图");
    }

    // Additional veto only. Scan the interior as well as the footprint boundary.
    boolean clear(double[][] poly) { return below(poly,254); }
    boolean known(double[][] poly) { return below(poly,255); }
    boolean lethalAt(double x,double y) {
        int i=col(x),j=row(y);
        return i>=0 && j>=0 && i<width && j<height && (costs[j*width+i]&255)==254;
    }

    private boolean below(double[][] poly,int threshold) {
        int left=width,right=-1,bottom=height,top=-1;
        for(double[] p:poly) {
            if(!Double.isFinite(p[0]) || !Double.isFinite(p[1])) return false;
            int i=col(p[0]),j=row(p[1]);
            if(i<0 || i>=width || j<0 || j>=height) return false;
            left=min(left,i-1); right=max(right,i);
            bottom=min(bottom,j-1); top=max(top,j);
        }
        for(int j=bottom;j<=top;j++) for(int i=left;i<=right;i++)
            if((i<0 || j<0 || (costs[j*width+i]&255)>=threshold)
                    && NavigationGeometry.cellIntersects(poly,x(i),y(j),resolution)) return false;
        return true;
    }

    // Maximise local clearance near the approach, even if the best point is
    // farther from the goal. This is a ranking hint only, never a clearance test.
    double[] opening(double[] start,java.util.function.BooleanSupplier cancelled,long deadline) {
        double[] origin=NarrowPassages.center(start);
        double best=-1,bx=origin[0],by=origin[1];
        for(int dx=-16;dx<=16;dx++) {
            if(cancelled.getAsBoolean() || System.nanoTime()>=deadline) return null;
            for(int dy=-16;dy<=16;dy++) {
                double distance=hypot(dx,dy)*.25;
                if(distance>4) continue;
                double cx=origin[0]+.25*dx,cy=origin[1]+.25*dy;
                double limit=min(4,min(min(cx-ox,cy-oy),min(ox+width*resolution-cx,oy+height*resolution-cy)));
                double threshold=max(0,best+.005*distance);
                if(limit<=threshold || limit<=0) continue;
                double square=limit*limit;
                int right=min(width-1,col(cx+limit)),top=min(height-1,row(cy+limit));
                int left=max(0,col(cx-limit));
                for(int j=max(0,row(cy-limit));j<=top && square>threshold*threshold;j++)
                    for(int i=left;i<=right;i++) if((costs[j*width+i]&255)>=254) {
                        double x=x(i)-cx,y=y(j)-cy;
                        square=min(square,x*x+y*y);
                    }
                double score=sqrt(square)-.005*distance;
                if(score>best) {best=score;bx=cx;by=cy;}
            }
        }
        return new double[]{bx,by};
    }

    // One synthetic return per lethal or unknown cell. Invalid tiles reject the preview.
    byte[] cloud(double cx,double cy,double radius) {
        int a=max(0,col(cx-radius)),b=min(width-1,col(cx+radius));
        int lo=max(0,row(cy-radius)),hi=min(height-1,row(cy+radius));
        if(a>b || lo>hi) throw new IllegalArgumentException("雷达预测超出代价地图");
        int count=0;
        for(int j=lo;j<=hi;j++) for(int i=a;i<=b;i++)
            if((costs[j*width+i]&255)>=254) count++;
        if(count>200000) throw new IllegalArgumentException("雷达预测区域栅格过多");
        java.nio.ByteBuffer buf=java.nio.ByteBuffer.allocate(count*12).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for(int j=lo;j<=hi;j++) for(int i=a;i<=b;i++)
            if((costs[j*width+i]&255)>=254) buf.putFloat((float)x(i)).putFloat((float)y(j)).putFloat(0);
        return buf.array();
    }

    double[] snappedRadar(double[] p) {
        return snappedRadar(p,false);
    }

    double[] snappedRadar(double[] p,boolean grid) {
        double dx=ObstacleGuardService.CHASSIS_X, dy=ObstacleGuardService.CHASSIS_Y;
        double t=p[2], bin=PI/36;
        double a=grid?copySign(floor(abs(t)/bin+.5)*bin,t):LatticePrimitives.collisionYaw(t);
        int i=col(p[0]+cos(t)*dx-sin(t)*dy), j=row(p[1]+sin(t)*dx+cos(t)*dy);
        requireInside(i,j);
        return new double[]{x(i)-cos(a)*dx+sin(a)*dy,y(j)-sin(a)*dx-cos(a)*dy,a};
    }

    List<double[]> hits(double[][] poly, double[] radar) {
        Set<Integer> cells=new LinkedHashSet<>();
        double a=radar[2], dx=ObstacleGuardService.CHASSIS_X, dy=ObstacleGuardService.CHASSIS_Y;
        int cx=col(radar[0]+cos(a)*dx-sin(a)*dy), cy=row(radar[1]+sin(a)*dx+cos(a)*dy);
        requireInside(cx,cy);
        int center=cy*width+cx;
        if ((costs[center]&255)>=253) cells.add(center);
        for (int k=0;k<poly.length;k++) {
            double[] p=poly[k], q=poly[(k+1)%poly.length];
            int i=col(p[0]), j=row(p[1]), u=col(q[0]), v=row(q[1]);
            requireInside(i,j);
            requireInside(u,v);
            int n=max(abs(u-i),abs(v-j));
            for (int step=0;step<=n;step++) {
                int c=i+Integer.signum(u-i)*(abs(u-i)*step+n/2)/max(n,1);
                int r=j+Integer.signum(v-j)*(abs(v-j)*step+n/2)/max(n,1);
                int index=r*width+c;
                if ((costs[index]&255)>=254) cells.add(index);
            }
        }
        List<double[]> out=new ArrayList<>();
        for (int index:cells) {
            out.add(new double[]{x(index%width), y(index/width)});
            if (out.size()==400) break;
        }
        return out;
    }
}
