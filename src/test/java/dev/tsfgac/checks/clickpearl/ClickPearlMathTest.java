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
    void packetActionInsideWindowIsRecent() {
        assertTrue(ClickPearlMath.isRecent(1_000_000_000L, 800_000_000L, 250_000_000L));
    }

    @Test
    void packetActionOutsideWindowIsNotRecent() {
        assertFalse(ClickPearlMath.isRecent(1_000_000_000L, 700_000_000L, 250_000_000L));
    }

    @Test
    void missingPacketActionIsNotRecent() {
        assertFalse(ClickPearlMath.isRecent(1_000_000_000L, 0L, 250_000_000L));
    }

    @Test
    void futurePacketTimestampIsNotRecent() {
        assertFalse(ClickPearlMath.isRecent(1_000_000_000L, 1_100_000_000L, 250_000_000L));
    }


    @Test
    void packetInventoryPearlSwapIsRecognizedImmediately() {
        assertTrue(ClickPearlMath.isRecent(1_000_000_000L, 999_000_000L, 500_000_000L));
    }

    @Test
    void oldInventoryPearlSwapDoesNotBlockLaterUse() {
        assertFalse(ClickPearlMath.isRecent(2_000_000_000L, 1_000_000_000L, 500_000_000L));
    }


    @Test
    void useIsDeniedWhenPearlOnlyExistsInInventoryAndNotInActualHand() {
        assertFalse(ClickPearlMath.isAllowedHandUse(
                true, false, false, true, false, true
        ));
    }

    @Test
    void useIsDeniedWhenServerHandAndEventItemDisagree() {
        assertFalse(ClickPearlMath.isAllowedHandUse(
                false, true, false, true, false, true
        ));
    }

    @Test
    void mainHandPearlIsAllowedWhenSelectedSlotIsStable() {
        assertTrue(ClickPearlMath.isAllowedHandUse(
                true, true, false, true, false, true
        ));
    }

    @Test
    void mainHandPearlIsDeniedAfterInventorySwap() {
        assertFalse(ClickPearlMath.isAllowedHandUse(
                true, true, false, true, true, true
        ));
    }

    @Test
    void offhandPearlIsAllowedOnlyWhenOffhandUseIsEnabled() {
        assertTrue(ClickPearlMath.isAllowedHandUse(
                true, true, true, true, false, false
        ));
        assertFalse(ClickPearlMath.isAllowedHandUse(
                true, true, true, false, false, false
        ));
    }

    @Test
    void negativeElapsedTimeIsNeverTreatedAsStable() {
        assertFalse(ClickPearlMath.isSelectionStable(-1L, 75_000_000L));
    }
}
