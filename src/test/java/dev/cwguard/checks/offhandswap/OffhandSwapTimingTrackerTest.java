package dev.cwguard.checks.offhandswap;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OffhandSwapTimingTrackerTest {
    private static final long CORRELATION = 1_500_000_000L;
    private static final long EVIDENCE = 20_000_000_000L;

    private OffhandSwapTimingTracker tracker() {
        return new OffhandSwapTimingTracker(3, 80.0, 3.0, CORRELATION, EVIDENCE);
    }

    @Test
    void detectsThreeFastPacketSwapsAfterHealthDrops() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 1_000_000_000L;

        tracker.markTrigger(base, "HEALTH_DROP");
        assertFalse(tracker.recordSwap(base + 61_000_000L,
                "CLICK_WINDOW").suspicious());

        tracker.markTrigger(base + 2_000_000_000L, "HEALTH_DROP");
        assertFalse(tracker.recordSwap(base + 2_070_000_000L,
                "PLAYER_DIGGING/SWAP_ITEM_WITH_OFFHAND").suspicious());

        tracker.markTrigger(base + 4_000_000_000L, "HEALTH_DROP");
        OffhandSwapTimingTracker.Outcome result = tracker.recordSwap(
                base + 4_078_000_000L, "CLICK_WINDOW/SWAP button=40");

        assertTrue(result.suspicious());
        assertEquals("FAST", result.pattern());
        assertEquals(3, result.samples().size());
    }

    @Test
    void detectsStableDelaysAcrossThreeDifferentPacketSources() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 5_000_000_000L;

        tracker.markTrigger(base, "TOTEM_POP");
        assertFalse(tracker.recordSwap(base + 102_000_000L,
                "PLAYER_DIGGING").suspicious());

        tracker.markTrigger(base + 2_000_000_000L, "HEALTH_DROP");
        assertFalse(tracker.recordSwap(base + 2_101_000_000L,
                "CLICK_WINDOW").suspicious());

        tracker.markTrigger(base + 4_000_000_000L, "HEALTH_DROP");
        OffhandSwapTimingTracker.Outcome result = tracker.recordSwap(
                base + 4_102_000_000L, "CLICK_WINDOW/changed-slot-45");

        assertTrue(result.suspicious());
        assertEquals("STABLE", result.pattern());
    }

    @Test
    void oneFastManualSwapIsNotEnoughToFlag() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 8_000_000_000L;

        tracker.markTrigger(base, "HEALTH_DROP");
        OffhandSwapTimingTracker.Outcome outcome = tracker.recordSwap(
                base + 40_000_000L, "PLAYER_DIGGING");

        assertTrue(outcome.correlated());
        assertFalse(outcome.suspicious());
    }

    @Test
    void inventorySwapWithoutRecentDamageIsNotCorrelated() {
        OffhandSwapTimingTracker tracker = tracker();
        OffhandSwapTimingTracker.Outcome outcome =
                tracker.recordSwap(9_000_000_000L, "CLICK_WINDOW/SWAP");

        assertFalse(outcome.correlated());
        assertEquals(0, tracker.sampleCount());
    }

    @Test
    void ignoresSwapOutsideCorrelationWindow() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 10_000_000_000L;
        tracker.markTrigger(base, "HEALTH_DROP");

        OffhandSwapTimingTracker.Outcome outcome = tracker.recordSwap(
                base + CORRELATION + 1L, "CLICK_WINDOW");

        assertFalse(outcome.correlated());
        assertEquals(0, tracker.sampleCount());
    }

    @Test
    void totemPopHealthPacketDoesNotCreateDuplicateTrigger() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 12_000_000_000L;
        tracker.markTrigger(base, "TOTEM_POP");
        tracker.markTrigger(base + 80_000_000L, "HEALTH_DROP");

        assertTrue(tracker.recordSwap(base + 100_000_000L, "CLICK_WINDOW").correlated());
        assertEquals(1, tracker.sampleCount());
    }

    @Test
    void irregularDelaysDoNotFlag() {
        OffhandSwapTimingTracker tracker = tracker();
        long base = 14_000_000_000L;
        long[] delays = {150, 490, 260};

        for (int i = 0; i < delays.length; i++) {
            long trigger = base + i * 2_000_000_000L;
            tracker.markTrigger(trigger, "HEALTH_DROP");
            OffhandSwapTimingTracker.Outcome result = tracker.recordSwap(
                    trigger + delays[i] * 1_000_000L, "CLICK_WINDOW");
            assertFalse(result.suspicious());
        }
    }
}
