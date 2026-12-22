package org.jeecg.modules.ros2.model;

/** Map-frame poses at the lidar origin, measured in metres and radians. */
public final class DemoRoute {
    public String mapName;
    public double[] parking;
    public double[] exit;
    public double[] rotation;
    public double[] returnApproach;

    public void validate() {
        validateMapName(mapName);
        for (double[] pose : new double[][]{parking, exit, rotation, returnApproach}) {
            validatePose(pose);
        }
        if (near(parking, exit, 0.5) || near(exit, rotation, 0.5) || near(rotation, returnApproach, 0.5)
                || near(returnApproach, parking, 0.25)) {
            throw new IllegalArgumentException("相邻演示点至少相距 0.5 米，回库对准点与车位至少相距 0.25 米");
        }
    }

    public static void validatePose(double[] pose) {
        if (pose == null || pose.length != 3 || !Double.isFinite(pose[0])
                || !Double.isFinite(pose[1]) || !Double.isFinite(pose[2]) || Math.abs(pose[2]) > Math.PI
                || Math.abs(pose[0]) > 1_000_000 || Math.abs(pose[1]) > 1_000_000) {
            throw new IllegalArgumentException("请设置有效的地图位置和车头朝向");
        }
    }

    public static void validateMapName(String mapName) {
        if (mapName == null || mapName.length() > 180 || mapName.contains("..")
                || !mapName.matches("[\\p{L}\\p{N}_\\- .]+") || !mapName.equals(mapName.trim())
                || "last_used".equals(mapName) || mapName.startsWith("nav2_params")) {
            throw new IllegalArgumentException("请选择有效地图");
        }
    }

    private static boolean near(double[] a, double[] b, double minimum) {
        return Math.hypot(a[0] - b[0], a[1] - b[1]) < minimum;
    }
}
