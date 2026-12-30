package org.jeecg.modules.ros2.service;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** In-memory diagnostics on a monotonic host timeline. No sensor reads or motion decisions. */
@Component
public class LocalizationTrace {
    private static final long BEFORE_NS = TimeUnit.SECONDS.toNanos(10);
    private static final long AFTER_NS = TimeUnit.SECONDS.toNanos(5);
    private static final int MAX_SAMPLES = 4096;
    private static final long CALIBRATION_NS = TimeUnit.SECONDS.toNanos(90);
    private static final int MAX_CALIBRATION_SAMPLES = 12000;
    private static final long NAVIGATION_CAPTURE_NS = TimeUnit.MINUTES.toNanos(5);
    private static final int MAX_NAVIGATION_SAMPLES = 80000;

    private final long origin = System.nanoTime();
    private final Deque<Sample> recent = new ArrayDeque<>();
    private Stop lastStop;
    private Calibration calibration;
    private volatile NavigationCapture navigationCapture;
    private NavigationCapture completedNavigationCapture;

    private static final class NavigationCapture {
        final String id = java.util.UUID.randomUUID().toString();
        final long startedNs = System.nanoTime();
        final long startedEpochMs = System.currentTimeMillis();
        final Map<String, Object> context;
        final List<Sample> samples = new ArrayList<>();
        final List<PlcTiming> plc=new ArrayList<>();
        long plcDropped;
        long dropped;
        long durationNs;
        long lastBin=-1,anchorNs;
        int motionCount;
        double[] anchor;

        NavigationCapture(Map<String, Object> context) {
            this.context = context;
        }
    }

    // Independent bounded buffer: high-rate command timings do not evict navigation samples.
    private static final class PlcTiming {
        final long start,end,connectionId;
        final String channel,operation,address,error;
        PlcTiming(long start,long end,String channel,String operation,String address,String error,long connectionId) {
            this.connectionId=connectionId;
            this.start=start; this.end=end; this.channel=channel;
            this.operation=operation; this.address=address; this.error=error;
        }
    }

    boolean collectingPlc() {
        NavigationCapture c=navigationCapture;
        return c!=null && System.nanoTime()-c.startedNs<NAVIGATION_CAPTURE_NS;
    }

    void plcTiming(String channel,String operation,String address,long start,long end,String error) {
        plcTiming(channel,operation,address,start,end,error,0);
    }

    void plcTiming(String channel,String operation,String address,long start,long end,String error,long connectionId) {
        NavigationCapture c=navigationCapture;
        if(c==null || end<c.startedNs || end-c.startedNs>NAVIGATION_CAPTURE_NS || end<start) return;
        synchronized(c.plc) {
            if(c!=navigationCapture) return;
            if(c.plc.size()<60000) c.plc.add(new PlcTiming(start,end,channel,operation,address,error,connectionId));
            else c.plcDropped++;
        }
    }

    private Map<String,Object> plcReport(NavigationCapture c) {
        List<PlcTiming> events;
        synchronized(c.plc) { events=new ArrayList<>(c.plc); }
        events.sort(java.util.Comparator.comparingLong(e->e.start));
        Map<String,Object> report=new LinkedHashMap<>(),stats=new LinkedHashMap<>();
        Map<String,List<Double>> durations=new LinkedHashMap<>();
        Map<String,Integer> failures=new LinkedHashMap<>();
        List<Object[]> rows=new ArrayList<>(events.size());
        for(PlcTiming e:events) {
            double ms=(e.end-e.start)/1e6;
            String key=e.channel+"."+e.operation+"."+e.address;
            durations.computeIfAbsent(key,k->new ArrayList<>()).add(ms);
            if(e.error!=null) failures.merge(key,1,Integer::sum);
            rows.add(new Object[]{elapsedMs(e.start),e.channel,e.operation,e.address,ms,e.error,e.connectionId==0 ? null : e.connectionId});
        }
        durations.forEach((key,times)->{
            java.util.Collections.sort(times);
            int n=times.size();
            Map<String,Object> line=new LinkedHashMap<>();
            line.put("count",n); line.put("failures",failures.getOrDefault(key,0));
            line.put("p50Ms",times.get((n-1)/2));
            line.put("p95Ms",times.get((int)Math.ceil(n*.95)-1));
            line.put("maxMs",times.get(n-1));
            stats.put(key,line);
        });
        report.put("columns",new String[]{"startedMs","channel","operation","addressOrLock","durationMs","error","connectionId"});
        report.put("notes","JVM monotonic ms as in receivedMs. lockWait measures Java monitor entry. S7 calls include library queue and transport. Match connectionId with plc-channels. Route lookups estimate egress and do not capture packets. Connection flags reflect local socket state. Emergency write return is not physical standstill.");
        report.put("dropped",c.plcDropped); report.put("summary",stats); report.put("rows",rows);
        return report;
    }

    private static final class Calibration {
        final String id = java.util.UUID.randomUUID().toString();
        final long startedNs = System.nanoTime();
        final long startedEpochMs = System.currentTimeMillis();
        final int angleDeg;
        final double centerX, centerY;
        final List<Sample> samples = new ArrayList<>();

        Calibration(int angleDeg, double centerX, double centerY) {
            this.angleDeg = angleDeg;
            this.centerX = centerX;
            this.centerY = centerY;
        }
    }

    private static final class Sample {
        final long receivedNs;
        final Map<String, Object> values;

        Sample(long receivedNs, Map<String, Object> values) {
            this.receivedNs = receivedNs;
            this.values = values;
        }
    }

    private static final class Stop {
        final long timeNs;
        final Map<String, Object> details;
        final Deque<Sample> samples = new ArrayDeque<>();

        Stop(long timeNs, Map<String, Object> details) {
            this.timeNs = timeNs;
            this.details = details;
        }
    }

    public void plc(long startedNs, long completedNs, long receivedMs, long counts,
                    double distanceM, double steerDeg, String mode, String readSource, boolean straightMode,
                    boolean walking, int feedbackSpeed, int feedbackMotorRpm) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("readStartedMs", elapsedMs(startedNs));
        row.put("readDurationMs", (completedNs - startedNs) / 1_000_000.0);
        row.put("rearLeftEncoderRaw", counts);
        row.put("rearLeftEncoderM", Double.isFinite(distanceM) ? distanceM : null);
        row.put("steeringVw1208Deg", steerDeg);
        row.put("commandedMode", mode);
        row.put("readSource", readSource);
        row.put("straightModeFeedback", straightMode);
        row.put("walking", walking);
        row.put("feedbackSpeed", feedbackSpeed);
        row.put("feedbackMotorRpm", feedbackMotorRpm);
        add("plc", completedNs, receivedMs, row);
    }

    public void pose(String source, long receivedNs, long receivedMs, long stampNs,
                     String frame, double x, double y, double yaw, Boolean accepted) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("rosStampNs", stampNs > 0 ? Long.toString(stampNs) : null);
        row.put("frame", frame);
        row.put("xM", x);
        row.put("yM", y);
        row.put("yawDeg", Math.toDegrees(yaw));
        if (accepted != null) row.put("accepted", accepted);
        add(source, receivedNs, receivedMs, row);
    }

    public void event(String source, Map<String, Object> fields) {
        add(source, System.nanoTime(), System.currentTimeMillis(), new LinkedHashMap<>(fields));
    }

    // Allocate only during a navigation capture, at most once per 100 ms time bin.
    public synchronized Map<String,Object> beginMotionSample(long ns) {
        NavigationCapture c=navigationCapture;
        if(c==null || ns<c.startedNs || ns-c.startedNs>=NAVIGATION_CAPTURE_NS) return null;
        long bin=(ns-c.startedNs)/100_000_000L;
        if(bin<=c.lastBin) return null;
        c.lastBin=bin;
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("captureId",c.id);
        return row;
    }

    private static double[][] corners(double x,double y,double yaw) {
        double c=Math.cos(yaw),s=Math.sin(yaw);
        double dx=ObstacleGuardService.CHASSIS_X,dy=ObstacleGuardService.CHASSIS_Y;
        return org.jeecg.modules.ros2.model.ParkingBay.sweptFootprint(
                new double[]{x-c*dx+s*dy,y-s*dx-c*dy,yaw},0,0);
    }

    public void motionSample(Map<String,Object> row,long ns,long epoch,long odomMs,
                             double x,double y,double yaw,double steer,ObstacleGuardService guard,
                             RobotHardwareService hw) {
        if(hw!=null) hw.motionDiagnostics(row);
        double c=Math.cos(yaw),s=Math.sin(yaw);
        double cx=x+c*ObstacleGuardService.CHASSIS_X-s*ObstacleGuardService.CHASSIS_Y;
        double cy=y+s*ObstacleGuardService.CHASSIS_X+c*ObstacleGuardService.CHASSIS_Y;
        row.putIfAbsent("frame","camera_init");
        row.put("odomAgeMs",epoch-odomMs);
        row.put("centerXY",new double[]{cx,cy});
        row.put("yawDeg",Math.toDegrees(yaw));
        row.put("footprintXY",corners(cx,cy,yaw));
        row.put("radar",guard.info());
        row.put("leftM",guard.getLeftClearanceM()==Double.MAX_VALUE?null:guard.getLeftClearanceM());
        row.put("rightM",guard.getRightClearanceM()==Double.MAX_VALUE?null:guard.getRightClearanceM());
        double k=guard.drivingCurvature(steer);
        double travel=hw==null?0:hw.getObstacleStopDistance();
        if(guard.isReverseFrame()) travel=-travel;
        row.put("guardTravelM",travel);
        row.put("guardCurvature",k);
        // Sample the longitudinal guard only. Shift/spin use separate interlocks.
        if(Double.isFinite(travel) && travel!=0) {
            int n=(int)Math.min(32,Math.max(1,Math.ceil(Math.abs(travel)/.05)));
            double[][][] sweep=new double[n][][];
            for(int i=1;i<=n;i++) {
                double d=travel*i/n,a=d*k;
                double u=k==0?d:Math.sin(a)/k,v=k==0?0:(1-Math.cos(a))/k;
                sweep[i-1]=corners(cx+c*u-s*v,cy+s*u+c*v,yaw+a);
            }
            row.put("guardSweepXY",sweep);
        }
        synchronized(this) {
            NavigationCapture cap=navigationCapture;
            if(cap==null || !cap.id.equals(row.get("captureId"))) return;
            if(odomMs<=0 || epoch-odomMs>300 || epoch<odomMs) cap.anchor=null;
            else {
                double[] p=cap.anchor;
                boolean reset=p==null || ns-cap.anchorNs>2_000_000_000L;
                if(!reset) {
                    double dx=cx-p[0],dy=cy-p[1],da=NavigationGeometry.wrap(yaw-p[2]);
                    double h=p[2]+da/2,along=dx*Math.cos(h)+dy*Math.sin(h),side=dy*Math.cos(h)-dx*Math.sin(h);
                    double chord=Math.hypot(dx,dy);
                    if(chord>=.04 || Math.abs(da)>=.035) {
                        row.put("motionWindowMs",(ns-cap.anchorNs)/1e6);
                        row.put("deltaYawDeg",Math.toDegrees(da));
                        row.put("alongM",along);
                        row.put("lateralM",side);
                        row.put("observedMotion",chord<.04?"rotation":Math.abs(side)>Math.abs(along)?"lateral":along<0?"reverse":"forward");
                        if(chord>=.08 && Math.abs(da)>=.035 && Math.abs(side)<.2*chord)
                            row.put("estimatedRadiusM",chord/(2*Math.abs(Math.sin(da/2))));
                    }
                    reset=chord>=.2 || Math.abs(da)>=.10;
                }
                if(reset) {
                    cap.anchor=new double[]{cx,cy,yaw};
                    cap.anchorNs=ns;
                }
            }
            cap.motionCount++;
            add("motion-radar",ns,epoch,row);
        }
    }

    public synchronized Map<String, Object> startNavigationCapture(Map<String, Object> context) {
        if (navigationCapture != null &&
                System.nanoTime() - navigationCapture.startedNs < NAVIGATION_CAPTURE_NS) {
            throw new IllegalArgumentException("已有导航日志正在采集");
        }
        completedNavigationCapture=null;
        navigationCapture = new NavigationCapture(new LinkedHashMap<>(context));
        for (Sample sample : recent) {
            if (!"motion-radar".equals(sample.values.get("source")) && sample.receivedNs >= navigationCapture.startedNs - BEFORE_NS) navigationCapture.samples.add(sample);
        }
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("captureId", navigationCapture.id);
        state.put("startedEpochMs", navigationCapture.startedEpochMs);
        state.put("maxSeconds", TimeUnit.NANOSECONDS.toSeconds(NAVIGATION_CAPTURE_NS));
        return state;
    }

    public Map<String, Object> finishNavigationCapture(String id) {
        NavigationCapture capture = takeNavigationCapture(id);
        List<Sample> samples = new ArrayList<>(capture.samples);
        samples.sort(java.util.Comparator.comparingLong(sample -> sample.receivedNs));
        List<Map<String, Object>> rows = new ArrayList<>(samples.size());
        for (Sample sample : samples) rows.add(sample.values);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("plcDiagnostics",plcReport(capture));
        result.put("captureId", capture.id);
        result.put("startedEpochMs", capture.startedEpochMs);
        result.put("durationMs", capture.durationNs / 1_000_000);
        result.put("preRollSeconds", TimeUnit.NANOSECONDS.toSeconds(BEFORE_NS));
        result.put("droppedSamples", capture.dropped);
        result.put("motionRadarSamples", capture.motionCount);
        result.put("motionRadarNotes","At most 10 Hz on cloud receipt. Odometry frame metres, CCW degrees; hitXYZ uses cloudFrame. hitXYZ is one point from the first accepted bin. guardSweepXY samples the longitudinal guard at stop distance, not lateral/rotation control. estimatedRadiusM uses odometry chord and yaw change, not wheel feedback.");
        result.put("context", capture.context);
        result.put("timeBasis", "receivedMs and readStartedMs are monotonic JVM times; rosStampNs is the ROS source timestamp");
        result.put("samples", rows);
        return result;
    }

    private synchronized NavigationCapture takeNavigationCapture(String id) {
        if (completedNavigationCapture != null && completedNavigationCapture.id.equals(id)) return completedNavigationCapture;
        if (navigationCapture == null || !navigationCapture.id.equals(id)) {
            throw new IllegalArgumentException("本次导航采集已结束或后端已重启");
        }
        NavigationCapture capture = navigationCapture;
        capture.durationNs = Math.min(NAVIGATION_CAPTURE_NS, System.nanoTime() - capture.startedNs);
        completedNavigationCapture = capture;
        navigationCapture = null;
        return capture;
    }

    private synchronized void add(String source, long receivedNs, long receivedMs, Map<String, Object> row) {
        row.put("source", source);
        row.put("receivedMs", elapsedMs(receivedNs));
        row.put("receivedEpochMs", receivedMs);
        Sample sample = new Sample(receivedNs, row);
        recent.addLast(sample);
        long cutoff = System.nanoTime() - BEFORE_NS - AFTER_NS;
        while (!recent.isEmpty() && (recent.size() > MAX_SAMPLES || recent.peekFirst().receivedNs < cutoff)) {
            recent.removeFirst();
        }
        if (lastStop != null && isStopTelemetry(sample) && inWindow(lastStop, sample)) {
            if (lastStop.samples.size() == MAX_SAMPLES) lastStop.samples.removeFirst();
            lastStop.samples.addLast(sample);
        }
        if (navigationCapture != null && receivedNs >= navigationCapture.startedNs - BEFORE_NS &&
                receivedNs - navigationCapture.startedNs <= NAVIGATION_CAPTURE_NS) {
            if (navigationCapture.samples.size() < MAX_NAVIGATION_SAMPLES) navigationCapture.samples.add(sample);
            else navigationCapture.dropped++;
        }
        if (calibration != null && receivedNs - calibration.startedNs >= 0
                && receivedNs - calibration.startedNs <= CALIBRATION_NS
                && calibration.samples.size() < MAX_CALIBRATION_SAMPLES
                && ("plc".equals(source) || "fast-lio".equals(source))) {
            calibration.samples.add(sample);
        }
    }

    public synchronized Map<String, Object> startCalibration(int angleDeg, double centerX, double centerY) {
        if (Math.abs(angleDeg) != 25 && Math.abs(angleDeg) != 45) throw new IllegalArgumentException("请选择 25° 或 45°");
        if (!Double.isFinite(centerX) || !Double.isFinite(centerY)) throw new IllegalArgumentException("转向参考点不可用");
        if (calibration != null && System.nanoTime() - calibration.startedNs < CALIBRATION_NS) {
            throw new IllegalArgumentException("已有转向采集正在进行");
        }
        calibration = new Calibration(angleDeg, centerX, centerY);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("captureId", calibration.id);
        result.put("maxSeconds", TimeUnit.NANOSECONDS.toSeconds(CALIBRATION_NS));
        return result;
    }

    public Map<String, Object> finishCalibration(String id) {
        Calibration finished = takeCalibration(id);
        finished.samples.sort(java.util.Comparator.comparingLong(row -> row.receivedNs));
        List<Map<String, Object>> rows = new ArrayList<>(finished.samples.size());
        for (Sample sample : finished.samples) rows.add(sample.values);
        Map<String, Object> result;
        if (finished.samples.size() == MAX_CALIBRATION_SAMPLES) {
            result = new LinkedHashMap<>();
            result.put("targetSteerDeg", finished.angleDeg);
            result.put("fitValid", false);
            result.put("failureCode", "sample_limit");
            result.put("failureMessage", "采样已达上限，请缩短采集后重试");
        } else {
            result = SteeringCalibration.calculate(rows, finished.angleDeg, finished.centerX, finished.centerY);
        }
        result.put("captureId", finished.id);
        result.put("startedEpochMs", finished.startedEpochMs);
        result.put("samples", rows);
        return result;
    }

    public void cancelCalibration(String id) {
        takeCalibration(id);
    }

    private synchronized Calibration takeCalibration(String id) {
        if (calibration == null || !calibration.id.equals(id)) throw new IllegalArgumentException("本次采集已结束或已被新的采集替换");
        Calibration result = calibration;
        calibration = null;
        return result;
    }

    public synchronized void markStop(long timeNs, long epochMs, long missionId, String reason,
                                      Map<String, Object> localization) {
        Map<String, Object> details = new LinkedHashMap<>(localization);
        details.put("stopRequestedMs", elapsedMs(timeNs));
        details.put("stopRequestedEpochMs", epochMs);
        details.put("missionId", missionId);
        details.put("reason", reason);
        add("localization-stop", timeNs, epochMs, new LinkedHashMap<>(details));
        lastStop = new Stop(timeNs, details);
        for (Sample sample : recent) {
            if (isStopTelemetry(sample) && inWindow(lastStop, sample)) lastStop.samples.addLast(sample);
        }
    }

    public synchronized Map<String, Object> snapshot(boolean live) {
        Stop stop = live ? null : lastStop;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("timeBasis", "receivedMs and readStartedMs are monotonic JVM host time; rosStampNs is sensor header time");
        result.put("beforeSeconds", 10);
        result.put("afterSeconds", 5);
        result.put("stop", stop == null ? null : stop.details);
        result.put("afterWindowElapsed", stop != null && System.nanoTime() - stop.timeNs >= AFTER_NS);
        long cutoff = System.nanoTime() - BEFORE_NS;
        List<Sample> samples = new ArrayList<>();
        for (Sample sample : stop == null ? recent : stop.samples) {
            if (stop != null || sample.receivedNs >= cutoff) samples.add(sample);
        }
        samples.sort(java.util.Comparator.comparingLong(s -> s.receivedNs));
        List<Map<String, Object>> rows = new ArrayList<>(samples.size());
        for (Sample sample : samples) rows.add(sample.values);
        result.put("samples", rows);
        return result;
    }

    public synchronized Map<String, Object> status() {
        if (lastStop == null) return null;
        long remainingNs = Math.max(0, AFTER_NS - (System.nanoTime() - lastStop.timeNs));
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("stopRequestedEpochMs", lastStop.details.get("stopRequestedEpochMs"));
        state.put("missionId", lastStop.details.get("missionId"));
        state.put("remainingMs", (remainingNs + 999_999) / 1_000_000);
        state.put("afterWindowElapsed", remainingNs == 0);
        return state;
    }

    private boolean inWindow(Stop stop, Sample sample) {
        return sample.receivedNs >= stop.timeNs - BEFORE_NS && sample.receivedNs <= stop.timeNs + AFTER_NS;
    }

    private boolean isStopTelemetry(Sample sample) {
        Object source = sample.values.get("source");
        return "plc".equals(source) || "amcl".equals(source) || "fast-lio".equals(source)
                || "emergency-stop".equals(source);
    }

    private double elapsedMs(long timeNs) {
        return (timeNs - origin) / 1_000_000.0;
    }
}
