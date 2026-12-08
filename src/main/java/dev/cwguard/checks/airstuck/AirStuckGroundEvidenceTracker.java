package dev.cwguard.checks.airstuck;

/**
 * Tracks repeated client/server ground-state disagreement while the server
 * confirms collision support and the player's vertical movement is stable.
 *
 * Packet evidence is accumulated across a bounded gap because an idle client
 * does not necessarily send a movement packet every server tick. A missing
 * packet is not positive evidence, but it no longer erases recent evidence.
 * The result is alert-only evidence; it does not prove that a cheat is enabled.
 */
public final class AirStuckGroundEvidenceTracker {

    private final int requiredSuspiciousTicks;
    private final int repeatFlagIntervalTicks;
    private final int maximumEvidenceGapTicks;
    private final int requiredHeartbeatTicks;
    private final int requiredInputMismatchTicks;

    private int suspiciousTicks;
    private int heartbeatSuspiciousTicks;
    private int inputMismatchTicks;
    private long lastInputMismatchTick = Long.MIN_VALUE;
    private long lastEvidenceTick = Long.MIN_VALUE;
    private long lastHeartbeatEvidenceTick = Long.MIN_VALUE;
    private long lastFlagTick = Long.MIN_VALUE;

    public AirStuckGroundEvidenceTracker(
            int requiredSuspiciousTicks,
            int repeatFlagIntervalTicks
    ) {
        this(requiredSuspiciousTicks, repeatFlagIntervalTicks, 40);
    }

    public AirStuckGroundEvidenceTracker(
            int requiredSuspiciousTicks,
            int repeatFlagIntervalTicks,
            int maximumEvidenceGapTicks
    ) {
        this(requiredSuspiciousTicks, repeatFlagIntervalTicks, maximumEvidenceGapTicks, 4);
    }

    public AirStuckGroundEvidenceTracker(
            int requiredSuspiciousTicks,
            int repeatFlagIntervalTicks,
            int maximumEvidenceGapTicks,
            int requiredHeartbeatTicks
    ) {
        this(requiredSuspiciousTicks, repeatFlagIntervalTicks, maximumEvidenceGapTicks,
                requiredHeartbeatTicks, 4);
    }

    public AirStuckGroundEvidenceTracker(
            int requiredSuspiciousTicks,
            int repeatFlagIntervalTicks,
            int maximumEvidenceGapTicks,
            int requiredHeartbeatTicks,
            int requiredInputMismatchTicks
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
        if (maximumEvidenceGapTicks < 1) {
            throw new IllegalArgumentException(
                    "maximumEvidenceGapTicks must be positive"
            );
        }
        if (requiredHeartbeatTicks < 2) {
            throw new IllegalArgumentException(
                    "requiredHeartbeatTicks must be at least 2"
            );
        }
        if (requiredInputMismatchTicks < 2) {
            throw new IllegalArgumentException(
                    "requiredInputMismatchTicks must be at least 2"
            );
        }

        this.requiredSuspiciousTicks = requiredSuspiciousTicks;
        this.repeatFlagIntervalTicks = repeatFlagIntervalTicks;
        this.maximumEvidenceGapTicks = maximumEvidenceGapTicks;
        this.requiredHeartbeatTicks = requiredHeartbeatTicks;
        this.requiredInputMismatchTicks = requiredInputMismatchTicks;
    }

    /**
     * @param serverSupported      server collision shapes confirm ground support
     * @param hasClientSample      at least one client movement packet arrived this tick
     * @param clientClaimsAirborne all packets received this tick claim the player is airborne
     * @param verticallyStable     server position and vertical velocity are stable
     * @param serverTick           current server tick
     * @return true when a rate-limited violation should be recorded
     */
    public boolean observe(
            boolean serverSupported,
            boolean hasClientSample,
            boolean clientClaimsAirborne,
            boolean verticallyStable,
            long serverTick
    ) {
        if (!serverSupported || !verticallyStable) {
            clearEvidence();
            return false;
        }

        if (!hasClientSample) {
            expireEvidence(serverTick);
            return false;
        }

        if (!clientClaimsAirborne) {
            clearEvidence();
            return false;
        }

        expireEvidence(serverTick);
        if (lastEvidenceTick == serverTick) {
            return false;
        }

        suspiciousTicks++;
        lastEvidenceTick = serverTick;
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

    /**
     * Tracks a missing vanilla position heartbeat while CLIENT_TICK_END packets
     * continue to prove that the client itself is actively ticking.
     */
    public boolean observeMissingPositionHeartbeat(
            boolean serverSupported,
            boolean heartbeatMissing,
            boolean verticallyStable,
            long serverTick
    ) {
        if (!serverSupported || !verticallyStable || !heartbeatMissing) {
            heartbeatSuspiciousTicks = 0;
            lastHeartbeatEvidenceTick = Long.MIN_VALUE;
            return false;
        }

        if (lastHeartbeatEvidenceTick == serverTick) {
            return false;
        }

        heartbeatSuspiciousTicks++;
        lastHeartbeatEvidenceTick = serverTick;
        if (heartbeatSuspiciousTicks < requiredHeartbeatTicks) {
            return false;
        }

        if (lastFlagTick == Long.MIN_VALUE
                || serverTick - lastFlagTick >= repeatFlagIntervalTicks) {
            lastFlagTick = serverTick;
            return true;
        }
        return false;
    }

    /**
     * Tracks a directional key state that remains active while the client keeps
     * ticking, the server sees a clear movement path, but no position update
     * reaches the server.
     */
    public boolean observeSuppressedMovementInput(
            boolean serverSupported,
            boolean contradiction,
            long serverTick
    ) {
        if (!serverSupported || !contradiction) {
            resetInputEvidence();
            return false;
        }

        if (lastInputMismatchTick == serverTick) {
            return false;
        }

        inputMismatchTicks++;
        lastInputMismatchTick = serverTick;
        if (inputMismatchTicks < requiredInputMismatchTicks) {
            return false;
        }

        if (lastFlagTick == Long.MIN_VALUE
                || serverTick - lastFlagTick >= repeatFlagIntervalTicks) {
            lastFlagTick = serverTick;
            return true;
        }
        return false;
    }

    public void resetInputEvidence() {
        inputMismatchTicks = 0;
        lastInputMismatchTick = Long.MIN_VALUE;
    }

    public void reset() {
        clearEvidence();
        heartbeatSuspiciousTicks = 0;
        lastHeartbeatEvidenceTick = Long.MIN_VALUE;
        resetInputEvidence();
        lastFlagTick = Long.MIN_VALUE;
    }

    private void expireEvidence(long serverTick) {
        if (lastEvidenceTick != Long.MIN_VALUE
                && serverTick - lastEvidenceTick > maximumEvidenceGapTicks) {
            clearEvidence();
        }
    }

    private void clearEvidence() {
        suspiciousTicks = 0;
        lastEvidenceTick = Long.MIN_VALUE;
    }

    public int getSuspiciousTicks() {
        return suspiciousTicks;
    }

    public int getHeartbeatSuspiciousTicks() {
        return heartbeatSuspiciousTicks;
    }

    public int getInputMismatchTicks() {
        return inputMismatchTicks;
    }
}
