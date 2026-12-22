package org.jeecg.modules.ros2.service;

import com.google.gson.Gson;
import org.jeecg.modules.ros2.model.DemoRoute;
import org.jeecg.modules.ros2.model.ParkingBay;
import org.jeecg.modules.ros2.service.ParkingRouteStore.Segment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Predicate;
import static java.lang.Math.*;
import static org.jeecg.modules.ros2.service.NavigationGeometry.wrap;
import static org.jeecg.modules.ros2.service.ManeuverService.parkingOffset;

/** Map-bound, directed passages. Only server-generated previews can be committed. */
public final class NarrowPassages {
    private static final Gson JSON = new Gson();
    private static final int MAX_BYTES = 8*1024*1024;
    private final Map<String,Zone> previews = new LinkedHashMap<>();
    private Recording recording;

    public static class Request {
        public String mapName, name, id, token;
        public double[] box, entry, exit;
        public int maxRpm=60, maxChanges=2;
        public boolean allowShift=true, allowRotate=true;
    }

    public static final class Zone extends Request {
        public String source, revision;
        public Segment[] segments;
        public double[][] feedback; // elapsed ms, signed manual direction, measured steering degrees
        public int changes;
        public boolean valid=true;

        boolean inside(double[] radar) {
            double[] c=center(radar);
            return c[0]>=box[0] && c[0]<=box[2] && c[1]>=box[1] && c[1]<=box[3];
        }
    }

    static double[] center(double[] p) {
        double c=cos(p[2]),s=sin(p[2]),x=ObstacleGuardService.CHASSIS_X,y=ObstacleGuardService.CHASSIS_Y;
        return new double[]{p[0]+c*x-s*y,p[1]+s*x+c*y};
    }

    static double distance(double[] a,double[] b) {
        return hypot(parkingOffset(a,b,false),parkingOffset(a,b,true));
    }

    static Zone draft(Request r,String revision,String source) {
        DemoRoute.validateMapName(r.mapName);
        if (r.name==null || r.name.trim().isEmpty() || r.name.length()>40)
            throw new IllegalArgumentException("请填写通行区名称（最多40字）");
        if (r.box==null || r.box.length!=4 || !(r.box[2]-r.box[0]>=0.5) || !(r.box[3]-r.box[1]>=0.5)
                || r.box[2]-r.box[0]>100 || r.box[3]-r.box[1]>100)
            throw new IllegalArgumentException("请框选有效的窄弯区域");
        if (r.maxRpm<1 || r.maxRpm>3000 || r.maxChanges<0 || r.maxChanges>8)
            throw new IllegalArgumentException("请检查转速和换向上限");
        Zone z=new Zone();
        z.id=UUID.randomUUID().toString();
        z.name=r.name.trim(); z.mapName=r.mapName; z.box=r.box.clone();
        z.entry=r.entry; z.exit=r.exit; z.maxRpm=r.maxRpm; z.maxChanges=r.maxChanges;
        z.allowShift=r.allowShift; z.allowRotate=r.allowRotate;
        z.revision=revision; z.source=source;
        return z;
    }

    private static Path file(Path dir,String map) {
        DemoRoute.validateMapName(map);
        return dir.resolve(map+"_passages.json");
    }

    static String revision(Path dir,String map) throws IOException {
        DemoRoute.validateMapName(map);
        return ParkingRouteStore.hash(dir.resolve(map+".yaml"))+":"+ParkingRouteStore.hash(dir.resolve(map+".pgm"));
    }

    static List<Zone> load(Path dir,String map) throws IOException {
        Path path=file(dir,map);
        if (Files.notExists(path,LinkOption.NOFOLLOW_LINKS)) return new ArrayList<>();
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || Files.size(path)>MAX_BYTES)
            throw new IOException("通行区文件无效");
        Zone[] zones=JSON.fromJson(new String(Files.readAllBytes(path),StandardCharsets.UTF_8),Zone[].class);
        if (zones==null || zones.length>64) throw new IOException("通行区列表无效");
        String stamp=revision(dir,map);
        for (Zone z:zones) {
            if (z==null || !map.equals(z.mapName) || z.id==null) throw new IOException("通行区地图不匹配");
            z.valid=stamp.equals(z.revision);
        }
        return new ArrayList<>(Arrays.asList(zones));
    }

    synchronized Zone preview(Zone zone) {
        if (previews.size()>=12) previews.remove(previews.keySet().iterator().next());
        zone.token=UUID.randomUUID().toString();
        previews.put(zone.token,zone);
        return zone;
    }

    synchronized List<Zone> update(Path dir,Request r,boolean remove) throws IOException {
        List<Zone> zones=load(dir,r.mapName);
        if (remove) {
            if (!zones.removeIf(z->z.id.equals(r.id))) throw new IllegalArgumentException("通行区已变化，请刷新");
        } else {
            Zone z=previews.get(r.token);
            if (z==null || !z.mapName.equals(r.mapName) || !z.revision.equals(revision(dir,r.mapName)))
                throw new IllegalArgumentException("轨迹预览过期或地图已变更，请重新检查");
            if (zones.size()>=64) throw new IllegalArgumentException("每张地图最多64条通行轨迹");
            for (Zone old:zones) if (old.name.equals(z.name))
                throw new IllegalArgumentException("已有同名通行区，请换名或先移除旧轨迹");
            Zone saved=JSON.fromJson(JSON.toJson(z),Zone.class);
            saved.token=null;
            zones.add(saved);
        }
        byte[] bytes=JSON.toJson(zones).getBytes(StandardCharsets.UTF_8);
        if (bytes.length>MAX_BYTES) throw new IOException("通行区文件已达容量上限");
        ParkingRouteStore.writeAtomically(dir,file(dir,r.mapName),bytes);
        if (!remove) previews.remove(r.token);
        return zones;
    }

    // Directed matching: the base centre enters the box, with an approach to the saved
    // entry before the exit. Crossing the same rectangle on another aisle is insufficient.
    static Zone between(List<Zone> zones,double[] start,double[] goal,Set<String> passed) {
        if (!NavigationGeometry.finitePose(start)) return null;
        Zone best=null;
        double shortest=Double.POSITIVE_INFINITY;
        for (Zone z:zones) {
            if (!z.valid || passed.contains(z.id) || z.inside(start) || z.inside(goal)) continue;
            double a=distance(start,z.entry), b=distance(z.exit,goal);
            if (a>=distance(start,z.exit) || b>=distance(z.entry,goal)
                    || a+b+distance(z.entry,z.exit)>1.5*distance(start,goal)+1) continue;
            if (a+b<shortest) { best=z;shortest=a+b; }
        }
        return best;
    }

    // Preview paths can be sparse. Sample the chassis centre, including the lidar offset on bends.
    static double[][] densify(double[][] path) {
        List<double[]> out=new ArrayList<>();
        for (int i=0;i<path.length;i++) {
            double[] b=path[i];
            if (i>0) {
                double[] a=path[i-1];
                double yaw=wrap(b[2]-a[2]);
                int n=(int)ceil(max(distance(a,b)/.15,abs(yaw)/toRadians(3)));
                if (n>2000 || out.size()+n>100000) throw new IllegalArgumentException("路径跨度或点数异常");
                for (int k=1;k<n;k++) {
                    double t=(double)k/n;
                    out.add(new double[]{a[0]+t*(b[0]-a[0]),a[1]+t*(b[1]-a[1]),wrap(a[2]+t*yaw)});
                }
            }
            out.add(b);
        }
        return out.toArray(new double[0][]);
    }

    static Zone match(List<Zone> zones,double[][] path,Set<String> passed) {
        path=densify(path);
        Zone best=null;
        double bestOrder=Double.POSITIVE_INFINITY;
        for (Zone z:zones) {
            if (!z.valid || passed.contains(z.id) || path.length<2 || z.inside(path[0]) || z.inside(path[path.length-1])) continue;
            int enter=-1, first=-1;
            double minEntry=Double.POSITIVE_INFINITY, minExit=Double.POSITIVE_INFINITY;
            for (int i=0;i<path.length;i++) {
                double[] p=path[i];
                if (enter<0 && z.inside(p)) enter=i;
                double a=distance(p,z.entry), b=distance(p,z.exit);
                if (enter<0 && a<b && a<minEntry && abs(wrap(p[2]-z.entry[2]))<PI/3) {
                    first=i; minEntry=a;
                }
                if (enter>=0 && i>enter && b<a && !z.inside(p) && abs(wrap(p[2]-z.exit[2]))<PI/3)
                    minExit=min(minExit,b);
            }
            double order=enter+0.1*(minEntry+minExit);
            if (first>=0 && minEntry<=1.5 && minExit<=1.5 && order<bestOrder) {best=z;bestOrder=order;}
        }
        return best;
    }

    static Segment action(ParkingBay.Step step,double[] start) {
        Segment leg=new Segment();
        leg.mode=step.rotation()?"rotate":"shift";
        leg.turnDeg=step.rotation()?step.signed():0;
        leg.distanceM=step.rotation()?0:step.value;
        leg.action=step.rotation()?String.format("原地旋转 %.1f°",leg.turnDeg):String.format("横移 %.2f m",step.signed());
        int n=(int)ceil(step.value/(step.rotation()?3:.05));
        leg.points=new double[n+1][];
        for (int i=0;i<=n;i++) leg.points[i]=step.at(start,(double)i/n);
        return leg;
    }

    static void validate(Zone z,double pad,double radius,Predicate<double[][]> free,CornerPlanner planner) {
        draft(z,z.revision,z.source);
        DemoRoute.validatePose(z.entry); DemoRoute.validatePose(z.exit);
        if (z.inside(z.entry) || z.inside(z.exit) || distance(z.entry,z.exit)<0.5)
            throw new IllegalArgumentException("请在框外两端设置不同的入口和出口，留出停车空间");
        if (z.segments==null || z.segments.length==0 || z.segments.length>32)
            throw new IllegalArgumentException("通行分段数量无效");
        int last=0, count=0;
        z.changes=0;
        boolean hit=false;
        double[] prev=z.entry;
        for (Segment leg:z.segments) {
            if (leg.points==null || leg.points.length<2 || (count+=leg.points.length)>5000)
                throw new IllegalArgumentException("轨迹点数无效");
            for (double[] p:leg.points) DemoRoute.validatePose(p);
            double[] from=leg.points[0], to=leg.points[leg.points.length-1];
            if (distance(prev,from)>.04 || abs(wrap(prev[2]-from[2]))>toRadians(2))
                throw new IllegalArgumentException("通行轨迹段不连续");
            if ("shift".equals(leg.mode) || "rotate".equals(leg.mode)) {
                boolean turn="rotate".equals(leg.mode);
                if (turn?!z.allowRotate:!z.allowShift) throw new IllegalArgumentException("轨迹含未允许的机动");
                ParkingBay.Step step=new ParkingBay.Step();
                double amount=turn?leg.turnDeg:parkingOffset(from,to,true);
                step.mode=turn?(amount>0?"turnLeft":"turnRight"):(amount>0?"left":"right");
                step.value=abs(amount);
                double[] expected=step.at(from,1);
                if (!(step.value>0) || (turn && step.value>120) || distance(expected,to)>.01
                        || abs(wrap(expected[2]-to[2]))>.01 || !planner.safe(from,step))
                    throw new IllegalArgumentException("横移或旋转扫掠区不可通行");
            } else {
                int dir="previewForward".equals(leg.mode)?1:"previewReverse".equals(leg.mode)?-1:0;
                if (dir==0) throw new IllegalArgumentException("未知通行动作");
                if (last!=0 && last!=dir) z.changes++;
                last=dir;
                double length=0;
                for (int i=1;i<leg.points.length;i++) {
                    double[] a=leg.points[i-1], b=leg.points[i];
                    double d=distance(a,b), yaw=wrap(b[2]-a[2]);
                    if (d<1e-5 && abs(yaw)<1e-5) continue;
                    if (d>1.5 || dir*parkingOffset(a,b,false)<0.75*d || abs(yaw)>d/radius+0.035)
                        throw new IllegalArgumentException("轨迹存在跳点、侧滑或过急转向，请重新规划或示教");
                    length+=d;
                    int n=(int)ceil(max(d/.05,abs(yaw)/toRadians(1)));
                    for (int k=0;k<=n;k++) {
                        double t=(double)k/n;
                        double[] q={a[0]+t*(b[0]-a[0]),a[1]+t*(b[1]-a[1]),wrap(a[2]+yaw*t)};
                        if (!free.test(ParkingBay.sweptFootprint(q,0,pad)))
                            throw new IllegalArgumentException("整车扫掠区碰到障碍、未知格或地图边界");
                        hit|=z.inside(q);
                    }
                }
                if (length<=.32 || distance(from,to)<=.32) throw new IllegalArgumentException("换向段过短，无法可靠停车");
                leg.distanceM=length;
            }
            for (double[] p:leg.points) {
                double[] c=center(p);
                if (c[0]<z.box[0]-4 || c[0]>z.box[2]+4 || c[1]<z.box[1]-4 || c[1]>z.box[3]+4)
                    throw new IllegalArgumentException("轨迹绕出框选区域过远，请扩大范围或调整出入口");
                hit|=z.inside(p);
            }
            prev=to;
        }
        if (!hit || distance(prev,z.exit)>.04 || abs(wrap(prev[2]-z.exit[2]))>toRadians(2))
            throw new IllegalArgumentException("轨迹没有穿过通行区或未衔接出口");
        if (z.changes>z.maxChanges) throw new IllegalArgumentException("轨迹换向次数超过设置上限");
    }

    private static final class Recording {
        final Zone zone;
        final List<double[]> poses=new ArrayList<>(), feedback=new ArrayList<>();
        final long started=System.nanoTime();
        long last=started, polled=started;
        String error;
        int direction;
        Recording(Zone z) {zone=z;}
    }

    synchronized boolean teaching() {return recording!=null;}
    synchronized String begin(Zone z) {
        if (teaching()) throw new IllegalStateException("已有示教正在录制");
        z.token=UUID.randomUUID().toString();
        recording=new Recording(z);
        return z.token;
    }

    synchronized void sample(double[] pose,int dir,double angle,String error) {
        Recording r=recording;
        if (r==null) return;
        long now=System.nanoTime();
        if (now-r.polled>15_000_000_000L || now-r.started>600_000_000_000L) {recording=null;return;}
        if (r.error!=null) return;
        if (error!=null || now-r.last>750_000_000L || !NavigationGeometry.finitePose(pose) || !Double.isFinite(angle)) {
            r.error=error==null?"示教定位或反馈中断，请重录":error;
            return;
        }
        r.last=now;
        if (dir!=0) r.direction=dir;
        if (!r.poses.isEmpty()) {
            double[] last=r.poses.get(r.poses.size()-1);
            double d=distance(last,pose);
            if (d>.5 || abs(wrap(pose[2]-last[2]))>toRadians(15)) {r.error="示教定位跳变，请重新录制";return;}
            if (d<.08) return;
            if (r.direction==0 || parkingOffset(last,pose,false)*r.direction<0) {
                r.error="示教位移与手动方向不一致，请重新录制";return;
            }
        }
        if (r.poses.size()>=2500) {r.error="示教轨迹过长，请分段录制";return;}
        r.poses.add(pose.clone());
        r.feedback.add(new double[]{(now-r.started)/1e6,r.direction,angle});
    }

    private Recording owner(Request r) {
        if (recording==null || !recording.zone.token.equals(r.token) || !recording.zone.mapName.equals(r.mapName))
            throw new IllegalStateException("示教已结束或过期");
        return recording;
    }

    synchronized Map<String,Object> progress(Request request) {
        Recording r=owner(request);r.polled=System.nanoTime();
        Map<String,Object> result=new HashMap<>();
        result.put("points",r.poses.toArray(new double[0][]));
        result.put("error",r.error);
        return result;
    }

    synchronized Zone end(Request request,boolean cancel) {
        Recording r=owner(request); recording=null;
        if (cancel) return null;
        if (r.error!=null) throw new IllegalStateException(r.error);
        if (r.poses.size()<3) throw new IllegalStateException("示教行程过短");
        Zone z=r.zone;
        z.entry=r.poses.get(0);z.exit=r.poses.get(r.poses.size()-1);
        z.feedback=r.feedback.toArray(new double[0][]);
        z.segments=ManeuverService.confirmedSegments(r.poses.toArray(new double[0][]),z.entry,z.exit);
        return z;
    }
}
