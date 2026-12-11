package dev.cwguard.checks.scaffold;

/**
 * Pure geometry checks for a conservative Scaffold candidate.
 *
 * A placement is only a candidate when it is close to the player's feet,
 * follows recent horizontal movement, occurs at a rapid/non-sneaking bridge
 * cadence, and the player's view is substantially off the clicked support
 * block. No single geometric signal is sufficient on its own.
 */
final class ScaffoldMath {
    private ScaffoldMath() {
    }

    static boolean isSuspiciousPlacement(
            double horizontalDistance,
            double feetToBlockTop,
            double forwardProjection,
            double lateralOffset,
            double horizontalMotion,
            float pitch,
            double viewAngleDegrees,
            boolean sneaking,
            double maximumHorizontalDistance,
            double minimumFeetGap,
            double maximumFeetGap,
            double minimumForwardProjection,
            double maximumForwardProjection,
            double maximumLateralOffset,
            double minimumHorizontalMotion,
            double maximumPitch,
            double minimumViewAngleDegrees
    ) {
        if (!finite(horizontalDistance, feetToBlockTop, forwardProjection,
                lateralOffset, horizontalMotion, pitch, viewAngleDegrees,
                maximumHorizontalDistance, minimumFeetGap, maximumFeetGap,
                minimumForwardProjection, maximumForwardProjection,
                maximumLateralOffset, minimumHorizontalMotion, maximumPitch,
                minimumViewAngleDegrees)) {
            return false;
        }
        if (sneaking
                || horizontalDistance < 0.0
                || horizontalDistance > maximumHorizontalDistance
                || feetToBlockTop < minimumFeetGap
                || feetToBlockTop > maximumFeetGap
                || forwardProjection < minimumForwardProjection
                || forwardProjection > maximumForwardProjection
                || Math.abs(lateralOffset) > maximumLateralOffset
                || horizontalMotion < minimumHorizontalMotion
                || pitch < -10.0f
                || pitch > maximumPitch
                || viewAngleDegrees < minimumViewAngleDegrees) {
            return false;
        }
        return true;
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
