package dev.cwguard.checks.nofall;

/**
 * Tracks client-reported grounded claims during a server-observed fall.
 *
 * A claim is suspicious only after sufficient downward travel, across distinct
 * server ticks, while collision checks say the player is still unsupported.
 */
public final class NoFallEvidenceTracker {

    private final double minimumFallDistance;
    private final double downwardStepEpsilon;
    private final double upwardResetThreshold;
    private final int minimumAirborneTicks;
    private final int requiredGroundClaims;

    private double fallDistance;
    private int airborneTicks;
    private int consecutiveGroundClaims;
    private long lastDownwardTick = Long.MIN_VALUE;
    private long lastGroundClaimTick = Long.MIN_VALUE;
    private boolean flaggedThisFall;

    public NoFallEvidenceTracker(
            double minimumFallDistance,
            double downwardStepEpsilon,
            double upwardResetThreshold,
            int minimumAirborneTicks,
            int requiredGroundClaims
    ) {
        requireNonNegativeFinite(minimumFallDistance, "minimumFallDistance");
        requireNonNegativeFinite(downwardStepEpsilon, "downwardStepEpsilon");
        requireNonNegativeFinite(upwardResetThreshold, "upwardResetThreshold");

        if (minimumAirborneTicks < 1) {
            throw new IllegalArgumentException("minimumAirborneTicks must be positive");
        }
        if (requiredGroundClaims < 1) {
            throw new IllegalArgumentException("requiredGroundClaims must be positive");
        }

        this.minimumFallDistance = minimumFallDistance;
        this.downwardStepEpsilon = downwardStepEpsilon;
        this.upwardResetThreshold = upwardResetThreshold;
        this.minimumAirborneTicks = minimumAirborneTicks;
        this.requiredGroundClaims = requiredGroundClaims;
    }

    /**
     * @param deltaY packet Y displacement since the previous position packet
     * @param clientClaimsGrounded client-supplied onGround flag
     * @param serverHasSupport exact server-side collision support at packet position
     * @param exempt known safe/ambiguous movement context (liquid, web, slime, wind impulse, etc.)
     * @param serverTick current server tick, used to avoid counting many packets in one tick
     * @return true once per fall when enough unsupported grounded claims have been observed
     */
    public boolean observe(
            double deltaY,
            boolean clientClaimsGrounded,
            boolean serverHasSupport,
            boolean exempt,
            long serverTick
    ) {
        if (exempt || serverHasSupport || !Double.isFinite(deltaY)) {
            reset();
            return false;
        }

        if (deltaY > upwardResetThreshold) {
            reset();
            return false;
        }

        if (deltaY < -downwardStepEpsilon) {
            fallDistance += -deltaY;
            if (serverTick != lastDownwardTick) {
                airborneTicks++;
                lastDownwardTick = serverTick;
            }
        }

        if (!clientClaimsGrounded) {
            consecutiveGroundClaims = 0;
            return false;
        }

        if (fallDistance < minimumFallDistance || airborneTicks < minimumAirborneTicks) {
            consecutiveGroundClaims = 0;
            return false;
        }

        if (serverTick != lastGroundClaimTick) {
            consecutiveGroundClaims++;
            lastGroundClaimTick = serverTick;
        }

        if (!flaggedThisFall && consecutiveGroundClaims >= requiredGroundClaims) {
            flaggedThisFall = true;
            return true;
        }

        return false;
    }

    public void reset() {
        fallDistance = 0.0;
        airborneTicks = 0;
        consecutiveGroundClaims = 0;
        lastDownwardTick = Long.MIN_VALUE;
        lastGroundClaimTick = Long.MIN_VALUE;
        flaggedThisFall = false;
    }

    public double getFallDistance() {
        return fallDistance;
    }

    public int getAirborneTicks() {
        return airborneTicks;
    }

    public int getConsecutiveGroundClaims() {
        return consecutiveGroundClaims;
    }

    private static void requireNonNegativeFinite(double value, String name) {
        if (!Double.isFinite(value) || value < 0.0) {
            throw new IllegalArgumentException(name + " must be finite and non-negative");
        }
    }
}
