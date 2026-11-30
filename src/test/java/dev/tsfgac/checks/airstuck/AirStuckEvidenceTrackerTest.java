package dev.tsfgac.checks.airstuck;

import org.junit.jupiter.api.Test;

import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.*;

class AirStuckEvidenceTrackerTest {

    @Test
    void emitsCandidateOnlyAfterConfiguredConsecutiveSamples() {
        AirStuckEvidenceTracker tracker = new AirStuckEvidenceTracker(
                3, 0.0001, 0.01
        );

        assertTrue(tracker.observe(0.02, 0.0, 0.0, true, true).isEmpty());
        assertTrue(tracker.observe(0.02, 0.0, 0.0, true, true).isEmpty());

        OptionalInt candidate = tracker.observe(0.02, 0.0, 0.0, true, true);

        assertTrue(candidate.isPresent());
        assertEquals(3, candidate.getAsInt());
    }

    @Test
    void doesNotEmitRepeatedCandidateUntilPatternBreaks() {
        AirStuckEvidenceTracker tracker = new AirStuckEvidenceTracker(
                2, 0.0001, 0.01
        );

        assertTrue(tracker.observe(0.02, 0.0, 0.0, true, true).isEmpty());
        assertTrue(tracker.observe(0.02, 0.0, 0.0, true, true).isPresent());
        assertTrue(tracker.observe(0.02, 0.0, 0.0, true, true).isEmpty());
    }

    @Test
    void resetsWhenNoServerFallEvidenceOrIneligible() {
        AirStuckEvidenceTracker tracker = new AirStuckEvidenceTracker(
                2, 0.0001, 0.01
        );

        tracker.observe(0.02, 0.0, 0.0, true, true);
        tracker.observe(0.02, 0.0, 0.0, false, true);
        assertEquals(0, tracker.getConsecutiveSamples());

        tracker.observe(0.02, 0.0, 0.0, true, true);
        tracker.observe(0.02, 0.0, 0.0, true, false);
        assertEquals(0, tracker.getConsecutiveSamples());
    }

    @Test
    void resetsWhenVerticalMovementChanges() {
        AirStuckEvidenceTracker tracker = new AirStuckEvidenceTracker(
                3, 0.0001, 0.01
        );

        tracker.observe(0.02, 0.0, 0.0, true, true);
        tracker.observe(0.02, 0.0, 0.0, true, true);
        tracker.observe(0.02, 0.001, 0.0, true, true);

        assertEquals(0, tracker.getConsecutiveSamples());
    }

    @Test
    void rejectsNonFiniteSamples() {
        AirStuckEvidenceTracker tracker = new AirStuckEvidenceTracker(
                2, 0.0001, 0.01
        );

        assertTrue(tracker.observe(Double.NaN, 0.0, 0.0, true, true).isEmpty());
        assertEquals(0, tracker.getConsecutiveSamples());
    }
}
