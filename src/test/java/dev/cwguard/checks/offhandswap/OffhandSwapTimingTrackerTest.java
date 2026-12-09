package dev.cwguard.checks.offhandswap;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OffhandSwapTimingTrackerTest {
    private static final long MAX_CORRELATION = 1_500_000_000L;
    private static final long EVIDENCE_WINDOW = 20_000_000_000L;

    private OffhandSwapTimingTracker tracker() {
        return new OffhandSwapTimingTracker(
                3, 80.0, 3.0, MAX_CORRELATION, EVIDENCE_WINDOW
        );
    }

    @Test
    void requiresThreeFastResponsesBeforeFlagging() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 1_000_000_000L;

        tracker.markTrigger(base, "TOTEM_POP");
        assertFalse(tracker.recordSwap(base + 61_000_000L,
                "TOTEM_OF_UNDYING", "PLAYER_DIGGING").suspicious());

        tracker.markTrigger(base + 2_000_000_000L, "HEALTH_DROP");
        assertFalse(tracker.recordSwap(base + 2_070_000_000L,
                "GOLDEN_APPLE", "CLICK_WINDOW").suspicious());

        tracker.markTrigger(base + 4_000_000_000L, "HEALTH_DROP");
        OffhandSwapTimingTracker.Outcome result = tracker.recordSwap(
                base + 4_078_000_000L, "SHIELD", "CLICK_WINDOW+HELD_ITEM_CHANGE"
        );

        assertTrue(result.suspicious());
        assertEquals("FAST", result.pattern());
        assertEquals(3, result.samples().size());
    }

    @Test
    void detectsStableOneHundredAndTwoMillisecondPattern() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 5_000_000_000L;

        tracker.markTrigger(base, "TOTEM_POP");
        assertFalse(tracker.recordSwap(base + 102_000_000L,
                "TOTEM_OF_UNDYING", "PLAYER_DIGGING").suspicious());

        tracker.markTrigger(base + 2_000_000_000L, "HEALTH_DROP");
        assertFalse(tracker.recordSwap(base + 2_101_000_000L,
                "ENDER_PEARL", "CLICK_WINDOW").suspicious());

        tracker.markTrigger(base + 4_000_000_000L, "HEALTH_DROP");
        OffhandSwapTimingTracker.Outcome result = tracker.recordSwap(
                base + 4_102_000_000L, "SHIELD", "CLICK_WINDOW"
        );

        assertTrue(result.suspicious());
        assertEquals("STABLE", result.pattern());
    }

    @Test
    void oneFastManualSwapIsNotEnoughEvidence() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 8_000_000_000L;

        tracker.markTrigger(base, "HEALTH_DROP");
        OffhandSwapTimingTracker.Outcome result = tracker.recordSwap(
                base + 40_000_000L, "TOTEM_OF_UNDYING", "PLAYER_DIGGING"
        );

        assertTrue(result.correlated());
        assertFalse(result.suspicious());
    }

    @Test
    void irregularManualTimingDoesNotFlag() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 10_000_000_000L;

        tracker.markTrigger(base, "HEALTH_DROP");
        assertFalse(tracker.recordSwap(base + 160_000_000L,
                "SHIELD", "PLAYER_DIGGING").suspicious());

        tracker.markTrigger(base + 2_000_000_000L, "HEALTH_DROP");
        assertFalse(tracker.recordSwap(base + 2_480_000_000L,
                "ENDER_PEARL", "CLICK_WINDOW").suspicious());

        tracker.markTrigger(base + 4_000_000_000L, "HEALTH_DROP");
        assertFalse(tracker.recordSwap(base + 4_730_000_000L,
                "GOLDEN_APPLE", "CLICK_WINDOW").suspicious());
    }

    @Test
    void ignoresSwapsOutsideTheDamageCorrelationWindow() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 12_000_000_000L;
        tracker.markTrigger(base, "TOTEM_POP");

        OffhandSwapTimingTracker.Outcome result = tracker.recordSwap(
                base + MAX_CORRELATION + 1L, "TOTEM_OF_UNDYING", "PLAYER_DIGGING"
        );

        assertFalse(result.correlated());
        assertEquals(0, tracker.sampleCount());
    }

    @Test
    void eachSampleCanRepresentAnyItemType() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 14_000_000_000L;
        String[] items = {"SHIELD", "ENDER_PEARL", "TOTEM_OF_UNDYING"};

        for (int i = 0; i < items.length; i++) {
            tracker.markTrigger(base + i * 2_000_000_000L, "HEALTH_DROP");
            OffhandSwapTimingTracker.Outcome outcome = tracker.recordSwap(
                    base + i * 2_000_000_000L + 65_000_000L,
                    items[i], "CLICK_WINDOW"
            );
            if (i < 2) {
                assertFalse(outcome.suspicious());
            } else {
                assertTrue(outcome.suspicious());
                assertTrue(outcome.samples().stream().anyMatch(s -> s.contains("SHIELD")));
            }
        }
    }
}
