package dev.tsfgac.checks.clickpearl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClickPearlMathTest {

    @Test
    void immediateSlotSwitchIsNotStable() {
        assertFalse(ClickPearlMath.isSelectionStable(0L, 75_000_000L));
    }

    @Test
    void selectionBelowRequiredDurationIsNotStable() {
        assertFalse(ClickPearlMath.isSelectionStable(74_000_000L, 75_000_000L));
    }

    @Test
    void selectionAtRequiredDurationIsStable() {
        assertTrue(ClickPearlMath.isSelectionStable(75_000_000L, 75_000_000L));
    }

    @Test
    void alreadyHeldItemIsAllowedWhenNoDelayIsConfigured() {
        assertTrue(ClickPearlMath.isSelectionStable(0L, 0L));
    }

    @Test
    void negativeElapsedTimeIsNeverTreatedAsStable() {
        assertFalse(ClickPearlMath.isSelectionStable(-1L, 75_000_000L));
    }
}
