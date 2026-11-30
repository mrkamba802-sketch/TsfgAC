package dev.tsfgac.checks.airstuck;

import java.util.OptionalInt;

/**
 * Collects a narrow AirStuck-shaped movement pattern for diagnostics.
 *
 * This class does not decide that a player is cheating. A candidate is only
 * telemetry for later correlation with a server-side physics prediction.
 */
public final class AirStuckEvidenceTracker {

    private final int requiredSamples;
    private final double verticalDeltaEpsilon;
    private final double minimumHorizontalDelta;

    private int consecutiveSamples;
    private boolean candidateEmitted;

    public AirStuckEvidenceTracker(
            int requiredSamples,
            double verticalDeltaEpsilon,
            double minimumHorizontalDelta
    ) {
        if (requiredSamples < 2) {
            throw new IllegalArgumentException("requiredSamples must be at least 2");
        }
        if (!Double.isFinite(verticalDeltaEpsilon) || verticalDeltaEpsilon < 0.0) {
            throw new IllegalArgumentException("verticalDeltaEpsilon must be finite and non-negative");
        }
        if (!Double.isFinite(minimumHorizontalDelta) || minimumHorizontalDelta < 0.0) {
            throw new IllegalArgumentException("minimumHorizontalDelta must be finite and non-negative");
        }

        this.requiredSamples = requiredSamples;
        this.verticalDeltaEpsilon = verticalDeltaEpsilon;
        this.minimumHorizontalDelta = minimumHorizontalDelta;
    }

    /**
     * Observes a server movement event.
     *
     * @param deltaX horizontal X displacement
     * @param deltaY vertical displacement
     * @param deltaZ horizontal Z displacement
     * @param hasFallDistanceEvidence whether the server has recorded a non-zero fall distance
     * @param eligible whether the caller has ruled out known exempt states
     * @return the qualifying sample count once, when a candidate is first reached
     */
    public OptionalInt observe(
            double deltaX,
            double deltaY,
            double deltaZ,
            boolean hasFallDistanceEvidence,
            boolean eligible
    ) {
        if (!eligible || !hasFallDistanceEvidence
                || !Double.isFinite(deltaX)
                || !Double.isFinite(deltaY)
                || !Double.isFinite(deltaZ)) {
            reset();
            return OptionalInt.empty();
        }

        double horizontalDelta = Math.hypot(deltaX, deltaZ);
        boolean verticalUnchanged = Math.abs(deltaY) <= verticalDeltaEpsilon;
        boolean horizontalMoved = horizontalDelta >= minimumHorizontalDelta;

        if (!verticalUnchanged || !horizontalMoved) {
            reset();
            return OptionalInt.empty();
        }

        consecutiveSamples++;

        if (consecutiveSamples >= requiredSamples && !candidateEmitted) {
            candidateEmitted = true;
            return OptionalInt.of(consecutiveSamples);
        }

        return OptionalInt.empty();
    }

    public void reset() {
        consecutiveSamples = 0;
        candidateEmitted = false;
    }

    public int getConsecutiveSamples() {
        return consecutiveSamples;
    }
}
