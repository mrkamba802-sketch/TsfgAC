package dev.cwguard.checks.nofall;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NoFallEvidenceTrackerTest {

    private NoFallEvidenceTracker tracker() {
        return new NoFallEvidenceTracker(3.5, 0.002, 0.08, 3, 2);
    }

    @Test
    void flagsRepeatedGroundClaimsDuringUnsupportedFall() {
        NoFallEvidenceTracker tracker = tracker();

        assertFalse(tracker.observe(-1.2, false, false, false, 1));
        assertFalse(tracker.observe(-1.2, false, false, false, 2));
        assertFalse(tracker.observe(-1.2, false, false, false, 3));

        // First false grounded claim after enough descent.
        assertFalse(tracker.observe(0.0, true, false, false, 4));
        // A second claim on a later server tick confirms the pattern.
        assertTrue(tracker.observe(0.0, true, false, false, 5));
    }

    @Test
    void doesNotFlagWhenServerCollisionSaysPlayerLanded() {
        NoFallEvidenceTracker tracker = tracker();

        tracker.observe(-1.5, false, false, false, 1);
        tracker.observe(-1.5, false, false, false, 2);
        tracker.observe(-1.0, false, false, false, 3);

        assertFalse(tracker.observe(0.0, true, true, false, 4));
        assertEquals(0.0, tracker.getFallDistance());
    }

    @Test
    void doesNotFlagMitigatingSurfaceOrMovementContext() {
        NoFallEvidenceTracker cobweb = tracker();
        cobweb.observe(-1.2, false, false, false, 1);
        cobweb.observe(-1.2, false, false, false, 2);
        assertFalse(cobweb.observe(0.0, true, false, true, 3));

        NoFallEvidenceTracker water = tracker();
        water.observe(-1.2, false, false, false, 1);
        water.observe(-1.2, false, false, false, 2);
        assertFalse(water.observe(0.0, true, false, true, 3));
    }

    @Test
    void oneFallProducesOnlyOneFlag() {
        NoFallEvidenceTracker tracker = tracker();

        tracker.observe(-1.2, false, false, false, 1);
        tracker.observe(-1.2, false, false, false, 2);
        tracker.observe(-1.2, false, false, false, 3);

        assertFalse(tracker.observe(0.0, true, false, false, 4));
        assertTrue(tracker.observe(0.0, true, false, false, 5));
        assertFalse(tracker.observe(0.0, true, false, false, 6));
        assertFalse(tracker.observe(0.0, true, false, false, 7));
    }

    @Test
    void countsGroundClaimsOncePerServerTick() {
        NoFallEvidenceTracker tracker = tracker();

        tracker.observe(-1.2, false, false, false, 1);
        tracker.observe(-1.2, false, false, false, 2);
        tracker.observe(-1.2, false, false, false, 3);

        assertFalse(tracker.observe(0.0, true, false, false, 4));
        // A second packet in the same tick cannot count as a second claim.
        assertFalse(tracker.observe(0.0, true, false, false, 4));
        assertTrue(tracker.observe(0.0, true, false, false, 5));
    }

    @Test
    void upwardMovementResetsFallEvidence() {
        NoFallEvidenceTracker tracker = tracker();

        tracker.observe(-1.2, false, false, false, 1);
        tracker.observe(-1.2, false, false, false, 2);
        assertFalse(tracker.observe(0.2, true, false, false, 3));

        assertEquals(0.0, tracker.getFallDistance());
        assertEquals(0, tracker.getAirborneTicks());
    }

    @Test
    void rejectsNonFiniteSamplesWithoutFlagging() {
        NoFallEvidenceTracker tracker = tracker();

        assertFalse(tracker.observe(Double.NaN, true, false, false, 1));
        assertEquals(0.0, tracker.getFallDistance());
    }
}
