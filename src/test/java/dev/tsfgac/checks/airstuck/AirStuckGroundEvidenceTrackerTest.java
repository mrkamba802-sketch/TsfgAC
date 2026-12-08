package dev.tsfgac.checks.airstuck;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AirStuckGroundEvidenceTrackerTest {

    private AirStuckGroundEvidenceTracker createTracker() {
        return new AirStuckGroundEvidenceTracker(4, 10);
    }

    @Test
    void requiresRepeatedAirborneClaimsWhileServerConfirmsGroundSupport() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(true, true, true, 1));
        assertFalse(tracker.observe(true, true, true, 2));
        assertFalse(tracker.observe(true, true, true, 3));
        assertTrue(tracker.observe(true, true, true, 4));
    }

    @Test
    void normalGroundClaimsResetTheEvidence() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        tracker.observe(true, true, true, 1);
        tracker.observe(true, true, true, 2);

        assertFalse(tracker.observe(true, false, true, 3));
        assertEquals(0, tracker.getSuspiciousTicks());
        assertFalse(tracker.observe(true, true, true, 4));
    }

    @Test
    void verticalMovementResetsTheEvidence() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        tracker.observe(true, true, true, 1);
        tracker.observe(true, true, true, 2);

        assertFalse(tracker.observe(true, true, false, 3));
        assertEquals(0, tracker.getSuspiciousTicks());
    }

    @Test
    void unsupportedServerPositionIsNotGroundEvidence() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        tracker.observe(true, true, true, 1);
        tracker.observe(true, true, true, 2);

        assertFalse(tracker.observe(false, true, true, 3));
        assertEquals(0, tracker.getSuspiciousTicks());
    }

    @Test
    void repeatedAlertsAreRateLimited() {
        AirStuckGroundEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(true, true, true, 1));
        assertFalse(tracker.observe(true, true, true, 2));
        assertFalse(tracker.observe(true, true, true, 3));
        assertTrue(tracker.observe(true, true, true, 4));

        assertFalse(tracker.observe(true, true, true, 5));
        assertFalse(tracker.observe(true, true, true, 13));
        assertTrue(tracker.observe(true, true, true, 14));
    }
}
