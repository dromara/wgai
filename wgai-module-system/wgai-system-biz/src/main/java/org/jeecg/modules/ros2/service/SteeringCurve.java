package org.jeecg.modules.ros2.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 2026-12-16 FAST-LIO base_link measurements. PLC left is negative. */
@Component
public class SteeringCurve {
    private final boolean enabled;
    private final double left25, left45, right25, right45;

    public SteeringCurve(@Value("${plc.steer.calibrated:true}") boolean enabled,
                         @Value("${plc.steer.left25-m:2.071}") double left25,
                         @Value("${plc.steer.left45-m:1.341}") double left45,
                         @Value("${plc.steer.right25-m:1.989}") double right25,
                         @Value("${plc.steer.right45-m:1.278}") double right45) {
        if (!(Double.isFinite(left25) && Double.isFinite(right25) &&
                left25 > left45 && left45 > 0 && right25 > right45 && right45 > 0)) {
            throw new IllegalArgumentException("左右标定半径必须满足 R25 > R45 > 0");
        }
        this.enabled = enabled;
        this.left25 = left25;
        this.left45 = left45;
        this.right25 = right25;
        this.right45 = right45;
    }

    boolean calibrated() { return enabled; }

    // Interpolate curvature, including the zero-curvature straight line.
    double angle(double curvature, double wheelbase) {
        if (!enabled) return -Math.toDegrees(Math.atan(wheelbase * curvature));
        double k = Math.abs(curvature);
        double mid = 1 / (curvature > 0 ? left25 : right25);
        double end = 1 / (curvature > 0 ? left45 : right45);
        double degrees = k <= mid ? 25 * k / mid : 25 + 20 * (k - mid) / (end - mid);
        return -Math.copySign(Math.min(45, degrees), curvature);
    }

    double radius(double angle, double wheelbase) {
        double a = Math.min(45, Math.abs(angle));
        if (!enabled) return wheelbase / Math.tan(Math.toRadians(a));
        double mid = 1 / (angle < 0 ? left25 : right25);
        double end = 1 / (angle < 0 ? left45 : right45);
        return 1 / (a <= 25 ? mid * a / 25 : mid + (end - mid) * (a - 25) / 20);
    }
}
