package dev.tsfgac.checks.velocity;

/**
 * Stateless helpers for comparing movement with the direction of an applied
 * knockback impulse.
 */
public final class VelocityMath {

    private VelocityMath() {
    }

    /**
     * Returns displacement projected onto the impulse direction, divided by
     * the expected projected displacement. A non-finite or non-positive
     * expected distance is inconclusive and returns positive infinity.
     */
    public static double projectedResponseRatio(
            double deltaX,
            double deltaZ,
            double directionX,
            double directionZ,
            double expectedDistance
    ) {
        if (!Double.isFinite(deltaX)
                || !Double.isFinite(deltaZ)
                || !Double.isFinite(directionX)
                || !Double.isFinite(directionZ)
                || !Double.isFinite(expectedDistance)
                || expectedDistance <= 0.0) {
            return Double.POSITIVE_INFINITY;
        }

        double directionLength = Math.hypot(directionX, directionZ);
        if (directionLength <= 0.0) {
            return Double.POSITIVE_INFINITY;
        }

        double projected = deltaX * (directionX / directionLength)
                + deltaZ * (directionZ / directionLength);
        return projected / expectedDistance;
    }
}
