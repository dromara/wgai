package org.jeecg.modules.ros2.service;

import static org.jeecg.modules.ros2.service.NavigationRuntimeCheck.check;

public final class TurnControlCheck {
    public static void main(String[] args) {
        SteeringCurve curve = new SteeringCurve(true, 2.071, 1.341, 1.989, 1.278);
        double[] angles = {-45, -25, 25, 45};
        double[] radii = {1.341, 2.071, 1.989, 1.278};
        for (int i = 0; i < angles.length; i++) {
            check(Math.abs(curve.radius(angles[i], 2.1) - radii[i]) < 1e-9, "Measured radius");
        }
        for (int a = -45; a <= 45; a++) {
            double k = Math.copySign(1 / curve.radius(a, 2.1), -a);
            check(Math.abs(curve.angle(k, 2.1) - a) < 1e-8, "Inverse curve");
        }
        check(curve.angle(10, 2.1) == -45 && curve.angle(-10, 2.1) == 45, "Saturation");
        RobotHardwareService hw = new RobotHardwareService();
        int[] limits = {500,400,300,225,150};
        for (int i = 0; i < limits.length; i++) {
            check(hw.turnLimit(500, -(5 + i * 10), 0) == limits[i], "Turn limit");
            check(hw.turnLimit(500, 0, 5 + i * 10) == limits[i], "Exit limit");
        }
        RobotHardwareService.ShiftGate gate = new RobotHardwareService.ShiftGate();
        check(!gate.ready(0, 0, 3, 600) && !gate.ready(250, -4, 3, 600), "Moving");
        check(!gate.ready(500, 1, 3, 600) && !gate.ready(800, 1, 3, 600), "Hold");
        check(!gate.ready(1200, 1, 3, 600), "Feedback gap resets");
        check(!gate.ready(1500, 0, 3, 600) && gate.ready(1800, -3, 3, 600), "Stable");
        gate.reset();
        check(!gate.ready(1810, 0, 3, 600), "Interrupted request");
        System.out.println("PASS steering curve, turn limits and shift gate");
    }
}
