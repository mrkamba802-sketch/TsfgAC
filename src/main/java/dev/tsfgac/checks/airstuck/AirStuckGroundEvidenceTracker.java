package dev.tsfgac.checks.airstuck;

/**
 * Tracks repeated client/server ground-state disagreement while the server
 * confirms collision support and the player's vertical movement is stable.
 *
 * The result is alert-only evidence; it does not prove that a cheat is enabled.
 */
public final class AirStuckGroundEvidenceTracker {

    private final int requiredSuspiciousTicks;
    private final int repeatFlagIntervalTicks;

    private int suspiciousTicks;
    private long lastFlagTick = Long.MIN_VALUE;

    public AirStuckGroundEvidenceTracker(
            int requiredSuspiciousTicks,
            int repeatFlagIntervalTicks
    ) {
        if (requiredSuspiciousTicks < 3) {
            throw new IllegalArgumentException(
                    "requiredSuspiciousTicks must be at least 3"
            );
        }
        if (repeatFlagIntervalTicks < 1) {
            throw new IllegalArgumentException(
                    "repeatFlagIntervalTicks must be positive"
            );
        }
        this.requiredSuspiciousTicks = requiredSuspiciousTicks;
        this.repeatFlagIntervalTicks = repeatFlagIntervalTicks;
    }

    public boolean observe(
            boolean serverSupported,
            boolean clientClaimsAirborne,
            boolean verticallyStable,
            long serverTick
    ) {
        if (!serverSupported || !clientClaimsAirborne || !verticallyStable) {
            reset();
            return false;
        }

        suspiciousTicks++;
        if (suspiciousTicks < requiredSuspiciousTicks) {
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
        suspiciousTicks = 0;
        lastFlagTick = Long.MIN_VALUE;
    }

    public int getSuspiciousTicks() {
        return suspiciousTicks;
    }
}
