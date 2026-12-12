package dev.cwguard.checks.airstuck;

/**
 * Deterministic state tracker for a narrow AirStuck movement pattern.
 *
 * A flag requires:
 * - the player to be unsupported and otherwise eligible;
 * - evidence that downward movement/falling had begun;
 * - stable Y plus either horizontal movement or a complete position freeze;
 * - the configured number of consecutive samples.
 *
 * This is still a server-side heuristic, not a proof of cheating.
 */
public final class AirStuckEvidenceTracker {

    private final int minimumStillTicks;
    private final double verticalEpsilon;
    private final double horizontalMotionThreshold;
    private final double fullStationaryDistance;
    private final double downwardEvidenceDelta;
    private final int repeatFlagIntervalTicks;

    private int frozenTicks;
    private boolean fallingEvidence;
    private long lastFlagTick = Long.MIN_VALUE;

    public AirStuckEvidenceTracker(
            int minimumStillTicks,
            double verticalEpsilon,
            double horizontalMotionThreshold,
            double fullStationaryDistance,
            double downwardEvidenceDelta,
            int repeatFlagIntervalTicks
    ) {
        if (minimumStillTicks < 2) {
            throw new IllegalArgumentException("minimumStillTicks must be at least 2");
        }
        requireNonNegativeFinite(verticalEpsilon, "verticalEpsilon");
        requireNonNegativeFinite(horizontalMotionThreshold, "horizontalMotionThreshold");
        requireNonNegativeFinite(fullStationaryDistance, "fullStationaryDistance");
        requireNonNegativeFinite(downwardEvidenceDelta, "downwardEvidenceDelta");
        if (repeatFlagIntervalTicks < 1) {
            throw new IllegalArgumentException("repeatFlagIntervalTicks must be positive");
        }

        this.minimumStillTicks = minimumStillTicks;
        this.verticalEpsilon = verticalEpsilon;
        this.horizontalMotionThreshold = horizontalMotionThreshold;
        this.fullStationaryDistance = fullStationaryDistance;
        this.downwardEvidenceDelta = downwardEvidenceDelta;
        this.repeatFlagIntervalTicks = repeatFlagIntervalTicks;
    }

    public boolean observe(
            double deltaX,
            double deltaY,
            double deltaZ,
            boolean supported,
            boolean eligible,
            boolean hasFallDistanceEvidence,
            boolean enoughAirborneTicks,
            long serverTick
    ) {
        if (!eligible || supported
                || !Double.isFinite(deltaX)
                || !Double.isFinite(deltaY)
                || !Double.isFinite(deltaZ)) {
            reset();
            return false;
        }

        if (deltaY <= -downwardEvidenceDelta || hasFallDistanceEvidence) {
            fallingEvidence = true;
        }

        double horizontalDelta = Math.hypot(deltaX, deltaZ);
        double totalDelta = Math.sqrt(
                deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ
        );

        boolean verticalFrozen = Math.abs(deltaY) <= verticalEpsilon;
        boolean horizontalStillMoving = horizontalDelta >= horizontalMotionThreshold;
        boolean completelyStationary = totalDelta <= fullStationaryDistance;

        boolean freezePattern = verticalFrozen
                && (horizontalStillMoving || completelyStationary)
                && fallingEvidence
                && enoughAirborneTicks;

        if (!freezePattern) {
            frozenTicks = 0;
            lastFlagTick = Long.MIN_VALUE;
            return false;
        }

        frozenTicks++;

        if (frozenTicks < minimumStillTicks) {
            return false;
        }

        if (lastFlagTick == Long.MIN_VALUE
                || serverTick - lastFlagTick >= repeatFlagIntervalTicks) {
            lastFlagTick = serverTick;
            return true;
        }

        return false;
    }

    public void reset() {
        frozenTicks = 0;
        fallingEvidence = false;
        lastFlagTick = Long.MIN_VALUE;
    }

    public int getFrozenTicks() {
        return frozenTicks;
    }

    private static void requireNonNegativeFinite(double value, String name) {
        if (!Double.isFinite(value) || value < 0.0) {
            throw new IllegalArgumentException(name + " must be finite and non-negative");
        }
    }
}
