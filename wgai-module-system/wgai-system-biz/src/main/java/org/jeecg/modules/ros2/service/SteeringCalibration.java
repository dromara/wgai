package org.jeecg.modules.ros2.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Estimates an arc at a fixed steering angle from recorded feedback and odometry only. */
final class SteeringCalibration {
    private static final double ANGLE_TOLERANCE_DEG = 2;
    private static final double MAX_FEEDBACK_GAP_MS = 2500;
    private static final double MAX_ODOM_AGE_MS = 2000;
    private static final double MIN_SWEEP_RAD = Math.toRadians(30);

    private SteeringCalibration() {}

    static Map<String, Object> calculate(List<Map<String, Object>> rows, int targetDeg, double offsetX, double offsetY) {
        List<Map<String, Object>> feedback = new ArrayList<>();
        int straight = 0, matching = 0, opposite = 0;
        double measuredMin = Double.POSITIVE_INFINITY, measuredMax = Double.NEGATIVE_INFINITY;
        for (Map<String, Object> row : rows) {
            if (!"plc".equals(row.get("source"))) continue;
            feedback.add(row);
            double steer = number(row, "steeringVw1208Deg");
            measuredMin = Math.min(measuredMin, steer);
            measuredMax = Math.max(measuredMax, steer);
            if (Boolean.TRUE.equals(row.get("straightModeFeedback"))) {
                straight++;
                if (matches(row, targetDeg)) matching++;
                if (matches(row, -targetDeg)) opposite++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("targetSteerDeg", targetDeg);
        result.put("plcSampleCount", feedback.size());
        result.put("plcSteerMinDeg", feedback.isEmpty() ? null : measuredMin);
        result.put("plcSteerMaxDeg", feedback.isEmpty() ? null : measuredMax);
        result.put("straightModeSampleCount", straight);
        result.put("matchingSteerSampleCount", matching);
        result.put("oppositeSteerSampleCount", opposite);

        Arc current = new Arc();
        Arc best = current;
        Arc bestQualified = null;
        int feedbackIndex = 0;
        int odom = 0, missingStamp = 0, badClock = 0, discontinuity = 0, noBracket = 0, wrongFeedback = 0, matchedOdom = 0, badMotion = 0;
        long previousStamp = 0;
        for (Map<String, Object> row : rows) {
            if (!"fast-lio".equals(row.get("source"))) continue;
            odom++;
            Object rawStamp = row.get("rosStampNs");
            if (rawStamp == null) { missingStamp++; current = new Arc(); continue; }
            long stamp = Long.parseLong(rawStamp.toString());
            double ageMs = number(row, "receivedEpochMs") - stamp / 1_000_000.0;
            boolean sameStream = previousStamp == 0 || (stamp > previousStamp && stamp - previousStamp <= 500_000_000L);
            previousStamp = stamp;
            if (ageMs < -100 || ageMs > MAX_ODOM_AGE_MS) { badClock++; current = new Arc(); continue; }
            if (!sameStream) { discontinuity++; current = new Arc(); continue; }
            double poseTime = number(row, "receivedMs") - ageMs;
            while (feedbackIndex + 1 < feedback.size() && plcTime(feedback.get(feedbackIndex + 1)) < poseTime) feedbackIndex++;
            if (feedbackIndex + 1 >= feedback.size()) {
                noBracket++;
                current = new Arc();
                continue;
            }
            Map<String, Object> left = feedback.get(feedbackIndex);
            Map<String, Object> right = feedback.get(feedbackIndex + 1);
            double lower = plcTime(left), upper = plcTime(right);
            if (poseTime < lower || poseTime > upper || upper <= lower || upper - lower > MAX_FEEDBACK_GAP_MS) {
                noBracket++;
                current = new Arc();
                continue;
            }
            if (!matches(left, targetDeg) || !matches(right, targetDeg)) {
                wrongFeedback++;
                current = new Arc();
                continue;
            }
            matchedOdom++;
            double angle = number(left, "steeringVw1208Deg") +
                    (number(right, "steeringVw1208Deg") - number(left, "steeringVw1208Deg")) * (poseTime - lower) / (upper - lower);
            Point point = new Point(number(row, "xM"), number(row, "yM"), Math.toRadians(number(row, "yawDeg")), angle, stamp);
            if (!current.add(point, targetDeg)) { badMotion++; current = new Arc(); }
            if (current.travel > best.travel) best = current;
            if (qualifies(current, targetDeg) && (bestQualified == null || current.travel > bestQualified.travel)) bestQualified = current;
        }
        result.put("odomSampleCount", odom);
        result.put("missingOdomStampCount", missingStamp);
        result.put("odomClockOutOfRangeCount", badClock);
        result.put("odomDiscontinuityCount", discontinuity);
        result.put("noPlcBracketCount", noBracket);
        result.put("steeringMismatchCount", wrongFeedback);
        result.put("matchedOdomSampleCount", matchedOdom);
        result.put("motionBreakCount", badMotion);
        if (bestQualified != null) best = bestQualified;
        result.put("sampleCount", best.points.size());
        result.put("arcTravelM", best.travel);
        result.put("yawSweepDeg", Math.abs(Math.toDegrees(best.sweep)));
        result.put("signedYawSweepDeg", Math.toDegrees(best.sweep));
        if (feedback.size() < 2) return failure(result, "plc_feedback_missing", "PLC 舵角反馈不足");
        if (straight < 2) return failure(result, "straight_mode_unconfirmed", "PLC 未确认单一直行模式（请核对 V1200.1、V1200.2、V1200.3 反馈）");
        if (matching < 2) {
            if (opposite >= 2) return failure(result, "steering_sign_mismatch", "VW1208 反馈符号与所选方向相反，请核对左右转反馈约定");
            return failure(result, "steering_out_of_range", "VW1208 未在所选角度 ±2° 内保持稳定");
        }
        if (odom == 0) return failure(result, "odometry_missing", "采集期间未收到 FAST-LIO 里程计");
        if (matchedOdom < 12) {
            if (missingStamp + badClock + discontinuity >= odom - 11) {
                return failure(result, "odometry_timing", "FAST-LIO 时间戳缺失、超出有效范围或不连续，无法和 PLC 对齐");
            }
            return failure(result, "insufficient_matched_samples", "舵角与里程计没有足够的同时段样本，请先开始采集再前进");
        }
        if (!qualifies(best, targetDeg)) {
            return failure(result, "insufficient_arc", String.format(java.util.Locale.ROOT,
                    "最长连续前进段 %.2fm，车身转角 %.1f°，有效位姿 %d 条。需要至少 1m、同向 30° 和 12 条",
                    best.travel, Math.abs(Math.toDegrees(best.sweep)), best.points.size()));
        }
        Circle reference;
        Circle body;
        try {
            reference = fit(best.points, offsetX, offsetY);
            body = fit(best.points, 0, 0);
        } catch (IllegalArgumentException e) {
            return failure(result, "circle_fit_failed", e.getMessage());
        }
        if (reference.rms > Math.min(0.20, Math.max(0.08, reference.radius * 0.03))
                || Math.abs(Math.abs(reference.sweep) - Math.abs(best.sweep)) > Math.toRadians(12)) {
            return failure(result, "circle_fit_unstable", "轨迹与稳定圆弧不一致，请检查是否变舵、打滑或里程计跳变");
        }
        double sum = 0, min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
        for (Point point : best.points) {
            sum += point.steerDeg;
            min = Math.min(min, point.steerDeg);
            max = Math.max(max, point.steerDeg);
        }
        result.put("fitValid", true);
        result.put("actualSteerMeanDeg", sum / best.points.size());
        result.put("actualSteerMinDeg", min);
        result.put("actualSteerMaxDeg", max);
        result.put("radiusM", reference.radius);
        result.put("bodyRadiusM", body.radius);
        result.put("fitRmsM", reference.rms);
        result.put("fitStartRosStampNs", Long.toString(best.points.get(0).rosStampNs));
        result.put("fitEndRosStampNs", Long.toString(best.points.get(best.points.size() - 1).rosStampNs));
        result.put("referenceOffsetXM", offsetX);
        result.put("referenceOffsetYM", offsetY);
        return result;
    }

    private static boolean qualifies(Arc arc, int targetDeg) {
        return arc.points.size() >= 12 && -Math.signum(targetDeg) * arc.sweep >= MIN_SWEEP_RAD && arc.travel >= 1;
    }

    private static Map<String, Object> failure(Map<String, Object> result, String code, String message) {
        result.put("fitValid", false);
        result.put("failureCode", code);
        result.put("failureMessage", message);
        return result;
    }

    private static boolean matches(Map<String, Object> row, int targetDeg) {
        return Boolean.TRUE.equals(row.get("straightModeFeedback"))
                && Math.abs(number(row, "steeringVw1208Deg") - targetDeg) <= ANGLE_TOLERANCE_DEG;
    }

    private static double plcTime(Map<String, Object> row) {
        return (number(row, "readStartedMs") + number(row, "receivedMs")) / 2;
    }

    private static double number(Map<String, Object> row, String name) {
        return ((Number) row.get(name)).doubleValue();
    }

    private static final class Point {
        final double x, y, yaw, steerDeg;
        final long rosStampNs;
        Point(double x, double y, double yaw, double steerDeg, long rosStampNs) {
            this.x = x;
            this.y = y;
            this.yaw = yaw;
            this.steerDeg = steerDeg;
            this.rosStampNs = rosStampNs;
        }
    }

    private static final class Arc {
        final List<Point> points = new ArrayList<>();
        double sweep;
        double travel;

        boolean add(Point point, int targetDeg) {
            if (!points.isEmpty()) {
                Point previous = points.get(points.size() - 1);
                double dx = point.x - previous.x, dy = point.y - previous.y;
                double step = Math.hypot(dx, dy);
                double yawDelta = NavigationGeometry.wrap(point.yaw - previous.yaw);
                if (step > 0.75 || Math.abs(yawDelta) > Math.toRadians(15)) return false;
                if (step < 0.025) return true;
                // Left steering is negative in VW1208, but yaw increases during a forward left turn.
                if (dx * Math.cos(previous.yaw) + dy * Math.sin(previous.yaw) <= 0
                        || Math.signum(targetDeg) * yawDelta > Math.toRadians(2)) return false;
                travel += step;
                sweep += yawDelta;
            }
            points.add(point);
            return true;
        }
    }

    private static final class Circle {
        final double radius, rms, sweep;
        Circle(double radius, double rms, double sweep) {
            this.radius = radius;
            this.rms = rms;
            this.sweep = sweep;
        }
    }

    private static Circle fit(List<Point> points, double offsetX, double offsetY) {
        int count = points.size();
        double[] xs = new double[count], ys = new double[count];
        double mx = 0, my = 0;
        for (int i = 0; i < count; i++) {
            Point p = points.get(i);
            double cos = Math.cos(p.yaw), sin = Math.sin(p.yaw);
            xs[i] = p.x + cos * offsetX - sin * offsetY;
            ys[i] = p.y + sin * offsetX + cos * offsetY;
            mx += xs[i];
            my += ys[i];
        }
        mx /= count;
        my /= count;
        double xx = 0, xy = 0, yy = 0, xr = 0, yr = 0;
        for (int i = 0; i < count; i++) {
            double x = xs[i] - mx, y = ys[i] - my, r2 = x*x + y*y;
            xx += x*x;
            xy += x*y;
            yy += y*y;
            xr += x*r2/2;
            yr += y*r2/2;
        }
        double det = xx*yy - xy*xy;
        if (det <= 1e-6 * xx * yy) throw new IllegalArgumentException("采集轨迹接近直线，无法估算半径");
        double cx = mx + (xr*yy - yr*xy) / det, cy = my + (xx*yr - xy*xr) / det;
        double[] distances = new double[count];
        double radius = 0, sweep = 0, previous = 0;
        for (int i = 0; i < count; i++) {
            distances[i] = Math.hypot(xs[i] - cx, ys[i] - cy);
            radius += distances[i];
            double bearing = Math.atan2(ys[i] - cy, xs[i] - cx);
            if (i > 0) sweep += NavigationGeometry.wrap(bearing - previous);
            previous = bearing;
        }
        radius /= count;
        double squared = 0;
        for (double distance : distances) squared += (distance - radius) * (distance - radius);
        if (!Double.isFinite(radius) || radius <= 0) throw new IllegalArgumentException("无法拟合转弯半径");
        return new Circle(radius, Math.sqrt(squared / count), sweep);
    }
}
