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
    private static final long NAVIGATION_CAPTURE_NS = TimeUnit.SECONDS.toNanos(90);
    private static final int MAX_NAVIGATION_SAMPLES = 16000;

    private final long origin = System.nanoTime();
    private final Deque<Sample> recent = new ArrayDeque<>();
    private Stop lastStop;
    private Calibration calibration;
    private NavigationCapture navigationCapture;
    private NavigationCapture completedNavigationCapture;

    private static final class NavigationCapture {
        final String id = java.util.UUID.randomUUID().toString();
        final long startedNs = System.nanoTime();
        final long startedEpochMs = System.currentTimeMillis();
        final Map<String, Object> context;
        final List<Sample> samples = new ArrayList<>();
        long dropped;
        long durationNs;

        NavigationCapture(Map<String, Object> context) {
            this.context = context;
        }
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
                    double distanceM, double steerDeg, String mode, String readSource, boolean straightMode) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("readStartedMs", elapsedMs(startedNs));
        row.put("readDurationMs", (completedNs - startedNs) / 1_000_000.0);
        row.put("rearLeftEncoderRaw", counts);
        row.put("rearLeftEncoderM", Double.isFinite(distanceM) ? distanceM : null);
        row.put("steeringVw1208Deg", steerDeg);
        row.put("commandedMode", mode);
        row.put("readSource", readSource);
        row.put("straightModeFeedback", straightMode);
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

    public synchronized Map<String, Object> startNavigationCapture(Map<String, Object> context) {
        if (navigationCapture != null &&
                System.nanoTime() - navigationCapture.startedNs < NAVIGATION_CAPTURE_NS) {
            throw new IllegalArgumentException("已有导航日志正在采集");
        }
        navigationCapture = new NavigationCapture(new LinkedHashMap<>(context));
        for (Sample sample : recent) {
            if (sample.receivedNs >= navigationCapture.startedNs - BEFORE_NS) navigationCapture.samples.add(sample);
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
        result.put("captureId", capture.id);
        result.put("startedEpochMs", capture.startedEpochMs);
        result.put("durationMs", capture.durationNs / 1_000_000);
        result.put("preRollSeconds", TimeUnit.NANOSECONDS.toSeconds(BEFORE_NS));
        result.put("droppedSamples", capture.dropped);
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
