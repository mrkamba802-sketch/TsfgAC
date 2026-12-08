package dev.cwguard.checks.reach;

/**
 * Stateless geometry helpers used by ReachCheck.
 */
public final class ReachMath {

    private ReachMath() {
    }

    /**
     * Calculates the shortest Euclidean distance from a point to an axis-aligned
     * box. Returns positive infinity for non-finite or inverted bounds.
     */
    public static double distanceToAabb(
            double x, double y, double z,
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ
    ) {
        if (!finite(x, y, z, minX, minY, minZ, maxX, maxY, maxZ)
                || minX > maxX || minY > maxY || minZ > maxZ) {
            return Double.POSITIVE_INFINITY;
        }

        double dx = axisDistance(x, minX, maxX);
        double dy = axisDistance(y, minY, maxY);
        double dz = axisDistance(z, minZ, maxZ);
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static double axisDistance(double value, double minimum, double maximum) {
        if (value < minimum) {
            return minimum - value;
        }
        return value > maximum ? value - maximum : 0.0;
    }

    private static boolean finite(double... values) {
        for (double value : values) {
            if (!Double.isFinite(value)) {
                return false;
            }
        }
        return true;
    }
}
