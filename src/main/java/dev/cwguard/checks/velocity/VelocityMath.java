package dev.cwguard.checks.velocity;

/**
 * Stateless helpers for comparing movement with the direction of an applied
 * knockback impulse.
 */
public final class VelocityMath {

    private VelocityMath() {
    }

    /**
     * Returns true when the player was already moving meaningfully against
     * the incoming impulse before the knockback event. Such samples are
     * inconclusive because existing momentum can legitimately counteract
     * part of the resulting displacement.
     */
    public static boolean hasOpposingInitialVelocity(
            double velocityX,
            double velocityZ,
            double directionX,
            double directionZ,
            double minimumOpposingSpeed
    ) {
        if (!Double.isFinite(velocityX)
                || !Double.isFinite(velocityZ)
                || !Double.isFinite(directionX)
                || !Double.isFinite(directionZ)
                || !Double.isFinite(minimumOpposingSpeed)) {
            return false;
        }

        double directionLength = Math.hypot(directionX, directionZ);
        if (directionLength <= 0.0) {
            return false;
        }

        double projectedVelocity = velocityX * (directionX / directionLength)
                + velocityZ * (directionZ / directionLength);
        return projectedVelocity < -Math.max(0.0, minimumOpposingSpeed);
    }

    /**
     * Returns true only for near-stationary horizontal movement. Movement in
     * another direction is inconclusive; it must not be interpreted as a
     * missing knockback response.
     */
    public static boolean isStationaryHorizontalDisplacement(
            double deltaX,
            double deltaZ,
            double maximumDisplacement
    ) {
        if (!Double.isFinite(deltaX) || !Double.isFinite(deltaZ)
                || !Double.isFinite(maximumDisplacement)
                || maximumDisplacement < 0.0) {
            return false;
        }
        return Math.hypot(deltaX, deltaZ) <= maximumDisplacement;
    }

    /**
     * Returns true when a ray-traced collision is close enough to obstruct
     * the expected knockback displacement. Invalid distances are inconclusive.
     */
    public static boolean isObstacleWithinKnockbackPath(
            double obstacleDistance,
            double expectedDistance,
            double margin
    ) {
        if (!Double.isFinite(obstacleDistance)
                || !Double.isFinite(expectedDistance)
                || !Double.isFinite(margin)
                || obstacleDistance < 0.0
                || expectedDistance < 0.0
                || margin < 0.0) {
            return false;
        }
        return obstacleDistance <= expectedDistance + margin;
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
