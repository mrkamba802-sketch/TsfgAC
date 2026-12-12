package dev.cwguard.checks.scaffold;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScaffoldMathTest {
    @Test
    void acceptsOnlyFastOffAngleNonSneakingPlacementNearFeet() {
        assertTrue(candidate(0.9, 0.05, 0.7, 0.1, 0.11, 35.0f, 68.0, false));
    }

    @Test
    void ignoresNormalDownwardLookingBridging() {
        assertFalse(candidate(0.9, 0.05, 0.7, 0.1, 0.11, 78.0f, 20.0, false));
    }

    @Test
    void ignoresSneakingPlacement() {
        assertFalse(candidate(0.9, 0.05, 0.7, 0.1, 0.11, 35.0f, 68.0, true));
    }

    @Test
    void ignoresPlacementFarFromFootprint() {
        assertFalse(candidate(2.2, 0.05, 1.8, 0.1, 0.11, 35.0f, 68.0, false));
    }

    @Test
    void ignoresPlacementWhenMovementIsNotPresent() {
        assertFalse(candidate(0.9, 0.05, 0.7, 0.1, 0.01, 35.0f, 68.0, false));
    }

    @Test
    void ignoresViewAlignedWithSupportBlock() {
        assertFalse(candidate(0.9, 0.05, 0.7, 0.1, 0.11, 35.0f, 15.0, false));
    }

    @Test
    void rejectsNonFiniteGeometry() {
        assertFalse(candidate(Double.NaN, 0.05, 0.7, 0.1, 0.11, 35.0f, 68.0, false));
    }

    private static boolean candidate(
            double distance,
            double feetGap,
            double forward,
            double lateral,
            double motion,
            float pitch,
            double angle,
            boolean sneaking
    ) {
        return ScaffoldMath.isSuspiciousPlacement(
                distance, feetGap, forward, lateral, motion, pitch, angle, sneaking,
                1.35, -0.15, 1.05, -0.05, 1.30, 0.85, 0.08, 52.0, 55.0
        );
    }

    @Test
    void flagsOnlyAfterSixConsecutiveCandidatePlacements() {
        ScaffoldEvidenceTracker tracker = new ScaffoldEvidenceTracker();
        long start = 1_000_000_000L;
        for (int i = 0; i < 5; i++) {
            assertFalse(tracker.observe(true, start + i * 180_000_000L, 6, 1_400_000_000L));
        }
        assertTrue(tracker.observe(true, start + 5 * 180_000_000L, 6, 1_400_000_000L));
    }

    @Test
    void legitimatePlacementResetsTheSuspiciousSequence() {
        ScaffoldEvidenceTracker tracker = new ScaffoldEvidenceTracker();
        long start = 1_000_000_000L;
        for (int i = 0; i < 4; i++) {
            tracker.observe(true, start + i * 100_000_000L, 6, 1_400_000_000L);
        }

        assertFalse(tracker.observe(false, start + 400_000_000L, 6, 1_400_000_000L));
        assertEquals(0, tracker.size());
        for (int i = 0; i < 5; i++) {
            assertFalse(tracker.observe(true, start + 500_000_000L + i * 100_000_000L,
                    6, 1_400_000_000L));
        }
    }

    @Test
    void oldCandidatesExpireOutsideTheWindow() {
        ScaffoldEvidenceTracker tracker = new ScaffoldEvidenceTracker();
        long start = 1_000_000_000L;
        for (int i = 0; i < 5; i++) {
            tracker.observe(true, start + i * 100_000_000L, 6, 500_000_000L);
        }
        assertFalse(tracker.observe(true, start + 2_000_000_000L, 6, 500_000_000L));
        assertEquals(1, tracker.size());
    }

}
