package dev.cwguard.checks.airstuck;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AirStuckGroundEvidenceTrackerTest {

    private AirStuckGroundEvidenceTracker createTracker() {
        return new AirStuckGroundEvidenceTracker(4, 10, 4);
    }

    @Test
    void requiresRepeatedAirborneClaimsWhileServerConfirmsGroundSupport() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(true, true, true, true, 1));
        assertFalse(tracker.observe(true, true, true, true, 2));
        assertFalse(tracker.observe(true, true, true, true, 3));
        assertTrue(tracker.observe(true, true, true, true, 4));
    }

    @Test
    void missingPacketTicksDoNotEraseRecentEvidence() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(true, true, true, true, 1));
        assertFalse(tracker.observe(true, false, false, true, 2));
        assertFalse(tracker.observe(true, false, false, true, 3));
        assertFalse(tracker.observe(true, true, true, true, 4));
        assertFalse(tracker.observe(true, true, true, true, 5));
        assertTrue(tracker.observe(true, true, true, true, 6));
    }

    @Test
    void evidenceExpiresAfterConfiguredGap() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(true, true, true, true, 1));
        // More than four ticks without a packet clears old evidence.
        assertFalse(tracker.observe(true, false, false, true, 6));
        assertEquals(0, tracker.getSuspiciousTicks());

        assertFalse(tracker.observe(true, true, true, true, 7));
        assertEquals(1, tracker.getSuspiciousTicks());
    }

    @Test
    void normalGroundClaimsResetTheEvidence() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        tracker.observe(true, true, true, true, 1);
        tracker.observe(true, true, true, true, 2);

        assertFalse(tracker.observe(true, true, false, true, 3));
        assertEquals(0, tracker.getSuspiciousTicks());
        assertFalse(tracker.observe(true, true, true, true, 4));
    }

    @Test
    void verticalMovementResetsTheEvidence() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        tracker.observe(true, true, true, true, 1);
        tracker.observe(true, true, true, true, 2);

        assertFalse(tracker.observe(true, true, true, false, 3));
        assertEquals(0, tracker.getSuspiciousTicks());
    }

    @Test
    void unsupportedServerPositionIsNotGroundEvidence() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        tracker.observe(true, true, true, true, 1);
        tracker.observe(true, true, true, true, 2);

        assertFalse(tracker.observe(false, true, true, true, 3));
        assertEquals(0, tracker.getSuspiciousTicks());
    }

    @Test
    void duplicateSamplesInOneServerTickCountOnlyOnce() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(true, true, true, true, 1));
        assertFalse(tracker.observe(true, true, true, true, 1));
        assertEquals(1, tracker.getSuspiciousTicks());
    }

    @Test
    void missingPositionHeartbeatFlagsWhileClientTickStreamRemainsActive() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 4);

        assertFalse(tracker.observeMissingPositionHeartbeat(true, true, true, 1));
        assertFalse(tracker.observeMissingPositionHeartbeat(true, true, true, 2));
        assertFalse(tracker.observeMissingPositionHeartbeat(true, true, true, 3));
        assertTrue(tracker.observeMissingPositionHeartbeat(true, true, true, 4));
    }

    @Test
    void normalPositionHeartbeatResetsMissingHeartbeatEvidence() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 4);

        tracker.observeMissingPositionHeartbeat(true, true, true, 1);
        tracker.observeMissingPositionHeartbeat(true, true, true, 2);

        assertFalse(tracker.observeMissingPositionHeartbeat(true, false, true, 3));
        assertEquals(0, tracker.getHeartbeatSuspiciousTicks());
        assertFalse(tracker.observeMissingPositionHeartbeat(true, true, true, 4));
    }

    @Test
    void unstableOrUnsupportedPositionDoesNotAccumulateHeartbeatEvidence() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 4);

        tracker.observeMissingPositionHeartbeat(true, true, true, 1);
        tracker.observeMissingPositionHeartbeat(true, true, true, 2);

        assertFalse(tracker.observeMissingPositionHeartbeat(true, true, false, 3));
        assertEquals(0, tracker.getHeartbeatSuspiciousTicks());
        assertFalse(tracker.observeMissingPositionHeartbeat(false, true, true, 4));
        assertEquals(0, tracker.getHeartbeatSuspiciousTicks());
    }

    @Test
    void duplicateHeartbeatSamplesInOneServerTickCountOnlyOnce() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 2);

        assertFalse(tracker.observeMissingPositionHeartbeat(true, true, true, 1));
        assertFalse(tracker.observeMissingPositionHeartbeat(true, true, true, 1));
        assertEquals(1, tracker.getHeartbeatSuspiciousTicks());
    }

    @Test
    void repeatedHeartbeatAlertsAreRateLimited() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 3, 40, 2);

        assertFalse(tracker.observeMissingPositionHeartbeat(true, true, true, 1));
        assertTrue(tracker.observeMissingPositionHeartbeat(true, true, true, 2));
        assertFalse(tracker.observeMissingPositionHeartbeat(true, true, true, 3));
        assertTrue(tracker.observeMissingPositionHeartbeat(true, true, true, 5));
    }

    @Test
    void serverTickFallbackFlagsMissingPositionSyncWithoutClientTickEnd() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 4);

        for (long tick = 1; tick <= 25; tick++) {
            assertFalse(tracker.observeMissingPositionHeartbeat(
                    true, tick, 26, true, true, tick));
        }

        assertFalse(tracker.observeMissingPositionHeartbeat(
                true, 26, 26, true, true, 26));
        assertFalse(tracker.observeMissingPositionHeartbeat(
                true, 27, 26, true, true, 27));
        assertFalse(tracker.observeMissingPositionHeartbeat(
                true, 28, 26, true, true, 28));
        assertTrue(tracker.observeMissingPositionHeartbeat(
                true, 29, 26, true, true, 29));
    }

    @Test
    void missingServerPositionDoesNotAccumulateWithoutRecentClientActivity() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 2);

        assertFalse(tracker.observeMissingPositionHeartbeat(
                true, 40, 26, false, true, 1));
        assertFalse(tracker.observeMissingPositionHeartbeat(
                true, 41, 26, false, true, 2));
        assertFalse(tracker.observeMissingPositionHeartbeat(
                true, 42, 26, true, true, 3));
        assertTrue(tracker.observeMissingPositionHeartbeat(
                true, 43, 26, true, true, 4));
    }

    @Test
    void normalPositionHeartbeatWithinTwentyTicksDoesNotFlag() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 2);

        for (long tick = 1; tick <= 60; tick++) {
            assertFalse(tracker.observeMissingPositionHeartbeat(
                    true, 20, 26, true, true, tick));
        }
    }

    @Test
    void missingClientTickEndFlagsOnlyAfterStableRepeatedServerTicks() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 4);

        assertFalse(tracker.observeClientTickFreeze(true, true, true, true, 1));
        assertFalse(tracker.observeClientTickFreeze(true, true, true, true, 2));
        assertFalse(tracker.observeClientTickFreeze(true, true, true, true, 3));
        assertTrue(tracker.observeClientTickFreeze(true, true, true, true, 4));
    }

    @Test
    void clientTickEndRecoveryResetsFreezeEvidence() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 4);

        tracker.observeClientTickFreeze(true, true, true, true, 1);
        tracker.observeClientTickFreeze(true, true, true, true, 2);

        assertFalse(tracker.observeClientTickFreeze(true, false, true, true, 3));
        assertFalse(tracker.observeClientTickFreeze(true, true, true, true, 4));
        assertFalse(tracker.observeClientTickFreeze(true, true, true, true, 5));
        assertFalse(tracker.observeClientTickFreeze(true, true, true, true, 6));
    }

    @Test
    void highPingOrUnstableServerDoesNotAccumulateClientFreezeEvidence() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 3);

        assertFalse(tracker.observeClientTickFreeze(true, true, false, true, 1));
        assertFalse(tracker.observeClientTickFreeze(true, true, true, false, 2));
        assertFalse(tracker.observeClientTickFreeze(true, true, true, true, 3));
        assertFalse(tracker.observeClientTickFreeze(true, true, true, true, 4));
        assertTrue(tracker.observeClientTickFreeze(true, true, true, true, 5));
    }

    @Test
    void directionalInputWithoutPositionUpdatesFlagsOnClearPath() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 4, 3);

        assertFalse(tracker.observeSuppressedMovementInput(true, true, 1));
        assertFalse(tracker.observeSuppressedMovementInput(true, true, 2));
        assertTrue(tracker.observeSuppressedMovementInput(true, true, 3));
    }

    @Test
    void blockedPathOrReleasedInputResetsSuppressionEvidence() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 4, 3);

        tracker.observeSuppressedMovementInput(true, true, 1);
        tracker.observeSuppressedMovementInput(true, true, 2);

        assertFalse(tracker.observeSuppressedMovementInput(true, false, 3));
        assertEquals(0, tracker.getInputMismatchTicks());
        assertFalse(tracker.observeSuppressedMovementInput(true, true, 4));
        assertFalse(tracker.observeSuppressedMovementInput(false, true, 5));
        assertEquals(0, tracker.getInputMismatchTicks());
    }

    @Test
    void duplicateInputSamplesInOneServerTickCountOnlyOnce() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 10, 40, 4, 2);

        assertFalse(tracker.observeSuppressedMovementInput(true, true, 1));
        assertFalse(tracker.observeSuppressedMovementInput(true, true, 1));
        assertEquals(1, tracker.getInputMismatchTicks());
    }

    @Test
    void repeatedInputMismatchAlertsAreRateLimited() {
        AirStuckGroundEvidenceTracker tracker =
                new AirStuckGroundEvidenceTracker(8, 3, 40, 4, 2);

        assertFalse(tracker.observeSuppressedMovementInput(true, true, 1));
        assertTrue(tracker.observeSuppressedMovementInput(true, true, 2));
        assertFalse(tracker.observeSuppressedMovementInput(true, true, 3));
        assertTrue(tracker.observeSuppressedMovementInput(true, true, 5));
    }

    @Test
    void repeatedAlertsAreRateLimited() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(true, true, true, true, 1));
        assertFalse(tracker.observe(true, true, true, true, 2));
        assertFalse(tracker.observe(true, true, true, true, 3));
        assertTrue(tracker.observe(true, true, true, true, 4));

        for (long tick = 5; tick <= 13; tick++) {
            assertFalse(tracker.observe(true, true, true, true, tick));
        }
        assertTrue(tracker.observe(true, true, true, true, 14));
    }
}
