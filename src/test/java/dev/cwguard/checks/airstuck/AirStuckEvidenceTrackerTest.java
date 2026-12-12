package dev.cwguard.checks.airstuck;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AirStuckEvidenceTrackerTest {

    private AirStuckEvidenceTracker createTracker() {
        return new AirStuckEvidenceTracker(
                3,
                0.0001,
                0.01,
                0.0001,
                0.02,
                20
        );
    }

    @Test
    void requiresDownwardEvidenceAndConsecutiveFrozenSamples() {
        AirStuckEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 1));
        assertEquals(0, tracker.getFrozenTicks());

        assertFalse(tracker.observe(0.0, -0.08, 0.0,
                false, true, false, true, 2));
        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 3));
        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 4));
        assertTrue(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 5));
    }

    @Test
    void detectsVerticalFreezeWhileHorizontalMovementContinues() {
        AirStuckEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(0.0, -0.08, 0.0,
                false, true, false, true, 1));
        assertFalse(tracker.observe(0.03, 0.0, 0.0,
                false, true, false, true, 2));
        assertFalse(tracker.observe(0.03, 0.0, 0.0,
                false, true, false, true, 3));
        assertTrue(tracker.observe(0.03, 0.0, 0.0,
                false, true, false, true, 4));
    }

    @Test
    void canUseServerFallDistanceAsEvidence() {
        AirStuckEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, true, true, true, 1));
        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, true, true, true, 2));
        assertTrue(tracker.observe(0.0, 0.0, 0.0,
                false, true, true, true, 3));
    }

    @Test
    void resetsWhenSupportedOrIneligible() {
        AirStuckEvidenceTracker tracker = createTracker();

        tracker.observe(0.0, -0.08, 0.0,
                false, true, false, true, 1);
        tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 2);

        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                true, true, false, true, 3));
        assertEquals(0, tracker.getFrozenTicks());

        tracker.observe(0.0, -0.08, 0.0,
                false, true, false, true, 4);
        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, false, false, true, 5));
        assertEquals(0, tracker.getFrozenTicks());
    }

    @Test
    void waitsForMinimumAirborneTicks() {
        AirStuckEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(0.0, -0.08, 0.0,
                false, true, false, false, 1));
        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, false, 2));
        assertEquals(0, tracker.getFrozenTicks());
    }

    @Test
    void repeatsOnlyAfterConfiguredInterval() {
        AirStuckEvidenceTracker tracker = createTracker();

        assertFalse(tracker.observe(0.0, -0.08, 0.0,
                false, true, false, true, 1));
        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 2));
        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 3));
        assertTrue(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 4));

        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 5));
        assertFalse(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 22));
        assertTrue(tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 24));
    }

    @Test
    void resetsWhenVerticalMovementResumes() {
        AirStuckEvidenceTracker tracker = createTracker();

        tracker.observe(0.0, -0.08, 0.0,
                false, true, false, true, 1);
        tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 2);
        tracker.observe(0.0, 0.0, 0.0,
                false, true, false, true, 3);

        assertFalse(tracker.observe(0.0, -0.03, 0.0,
                false, true, false, true, 4));
        assertEquals(0, tracker.getFrozenTicks());
    }
}
