package org.jeecg.modules.ros2.service;

import java.util.Map;
import java.util.List;

/** Synthetic sensor feedback. Does not connect to PLC or ROS. */
public final class SteeringCalibrationCheck {
    private static final double OFFSET_X = -2.45;
    private static final double OFFSET_Y = 0.15;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Map<String, Object> capture(int target, double radius, boolean straight, long delayMs, double sweep) {
        return capture(target, target, radius, straight, delayMs, sweep);
    }

    private static Map<String, Object> capture(int target, int feedbackTarget, double radius, boolean straight, long delayMs, double sweep) {
        LocalizationTrace trace = new LocalizationTrace();
        String id = (String) trace.startCalibration(target, OFFSET_X, OFFSET_Y).get("captureId");
        long base = System.nanoTime() + 10_000_000;
        long epoch = System.currentTimeMillis() + 10;
        int direction = target < 0 ? 1 : -1;
        for (int ms = 0; ms <= 9000; ms += 50) {
            long ns = base + ms * 1_000_000L;
            if (ms % 1000 == 0) {
                trace.plc(ns, ns + 2_000_000L, epoch + ms + 2, 0, 0,
                        feedbackTarget - direction * 0.4, "STOP", "status-poll", straight, false, 0, 0);
            }
            double phi = sweep * ms / 9000;
            double yaw = direction * phi;
            double bx = radius * Math.sin(phi);
            double by = direction * radius * (1 - Math.cos(phi));
            double x = bx - Math.cos(yaw) * OFFSET_X + Math.sin(yaw) * OFFSET_Y;
            double y = by - Math.sin(yaw) * OFFSET_X - Math.cos(yaw) * OFFSET_Y;
            trace.pose("fast-lio", ns + delayMs * 1_000_000L, epoch + ms + delayMs,
                    (epoch + ms) * 1_000_000L, "camera_init", x, y, yaw, null);
        }
        return trace.finishCalibration(id);
    }

    private static void rejects(int target, boolean straight, long delay, double sweep, String code) {
        Map<String, Object> result = capture(target, 4.5, straight, delay, sweep);
        check(Boolean.FALSE.equals(result.get("fitValid")) && code.equals(result.get("failureCode")),
                "Expected " + code + ", got " + result.get("failureCode"));
        check(!result.containsKey("radiusM") && ((List<?>) result.get("samples")).size() == 191,
                "Failed fits export the full original capture without a radius");
    }

    public static void main(String[] args) {
        for (int target : new int[]{-25, 25, -45, 45}) {
            double radius = Math.abs(target) == 25 ? 4.5 : 2.7;
            Map<String, Object> fit = capture(target, radius, true, 800, Math.toRadians(70));
            check(Math.abs(((Number) fit.get("radiusM")).doubleValue() - radius) < 0.01, "Planning reference radius");
            double sensorRadius = Math.hypot(OFFSET_X, radius + (target < 0 ? OFFSET_Y : -OFFSET_Y));
            check(Math.abs(((Number) fit.get("bodyRadiusM")).doubleValue() - sensorRadius) < 0.01, "Sensor radius at front mounting point");
            check(((Number) fit.get("fitRmsM")).doubleValue() < 1e-5, "Small circular residual");
            check(((Number) fit.get("sampleCount")).intValue() >= 12, "Report matched sample count");
            List<?> samples = (List<?>) fit.get("samples");
            check(samples.size() == 191 && fit.get("captureId") != null, "Export full capture with its fitted result");
            check(samples.stream().anyMatch(sample -> "plc".equals(((Map<?, ?>) sample).get("source"))
                    && ((Map<?, ?>) sample).containsKey("steeringVw1208Deg")), "Retain original steering feedback");
            Object firstFittedStamp = fit.get("fitStartRosStampNs");
            check(firstFittedStamp instanceof String && samples.stream().anyMatch(sample ->
                    firstFittedStamp.equals(((Map<?, ?>) sample).get("rosStampNs"))), "Link fitted window to lossless odometry timestamps");
        }
        rejects(-25, false, 100, Math.toRadians(70), "straight_mode_unconfirmed");
        rejects(-25, true, 2500, Math.toRadians(70), "odometry_timing");
        rejects(-25, true, 100, Math.toRadians(10), "insufficient_arc");
        Map<String, Object> opposite = capture(25, -25, 4.5, true, 100, Math.toRadians(70));
        check("steering_sign_mismatch".equals(opposite.get("failureCode"))
                && ((Number) opposite.get("oppositeSteerSampleCount")).intValue() > 2,
                "Distinguish the opposite VW1208 sign during forward right turn");
        LocalizationTrace trace = new LocalizationTrace();
        String id = (String) trace.startCalibration(-25, OFFSET_X, OFFSET_Y).get("captureId");
        trace.cancelCalibration(id);
        check(!id.equals(trace.startCalibration(25, OFFSET_X, OFFSET_Y).get("captureId")), "A canceled capture can be restarted");
        System.out.println("PASS: four steering cases, source-time alignment, distinct sensor/reference radii, short/stale/non-straight rejection and cancel");
    }
}
