package dev.cwguard.checks.clickpearl;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClickPearlMathTest {

    @Test
    void firstViolationCanEmitAnAlert() {
        assertTrue(ClickPearlMath.isAlertCooldownElapsed(
                1_000_000_000L, null, 5_000_000_000L
        ));
    }

    @Test
    void repeatedAttemptsInsideCooldownDoNotQueueMoreAlerts() {
        assertFalse(ClickPearlMath.isAlertCooldownElapsed(
                2_000_000_000L, 1_000_000_000L, 5_000_000_000L
        ));
    }

    @Test
    void alertCanEmitAgainAfterCooldownExpires() {
        assertTrue(ClickPearlMath.isAlertCooldownElapsed(
                6_000_000_000L, 1_000_000_000L, 5_000_000_000L
        ));
    }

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
    void shortHotbarSelectionWindowCatchesInstantSelection() {
        assertTrue(ClickPearlMath.isRecent(
                1_000_000_000L, 960_000_000L, 50_000_000L
        ));
    }

    @Test
    void hotbarSelectionOutsideShortWindowDoesNotBlockNormalThrow() {
        assertFalse(ClickPearlMath.isRecent(
                1_000_000_000L, 949_000_000L, 50_000_000L
        ));
    }

    @Test
    void inventoryPearlSwapIsCaughtOnlyInsideConfiguredGraceWindow() {
        assertTrue(ClickPearlMath.isRecent(
                1_000_000_000L, 880_000_000L, 150_000_000L
        ));
        assertFalse(ClickPearlMath.isRecent(
                1_000_000_000L, 849_000_000L, 150_000_000L
        ));
    }

    @Test
    void useIsDeniedWhenPearlOnlyExistsInInventoryAndNotInActualHand() {
        assertFalse(ClickPearlMath.isAllowedHandUse(
                true, false, false, true
        ));
    }

    @Test
    void useIsDeniedWhenServerHandAndEventItemDisagree() {
        assertFalse(ClickPearlMath.isAllowedHandUse(
                false, true, false, true
        ));
    }

    @Test
    void mainHandPearlIsAllowedWhenSelectedSlotIsStable() {
        assertTrue(ClickPearlMath.isAllowedHandUse(
                true, true, false, true
        ));
    }

    @Test
    void offhandPearlIsAllowedOnlyWhenOffhandUseIsEnabled() {
        assertTrue(ClickPearlMath.isAllowedHandUse(
                true, true, true, true
        ));
        assertFalse(ClickPearlMath.isAllowedHandUse(
                true, true, true, false
        ));
    }


    @Test
    void legitimateMainHandPearlIsAllowedImmediatelyAfterSlotSwitch() {
        assertTrue(ClickPearlMath.isAllowedHandUse(
                true, true, false, true
        ));
    }

    @Test
    void negativeElapsedTimeIsNeverTreatedAsStable() {
        assertFalse(ClickPearlMath.isSelectionStable(-1L, 75_000_000L));
    }
}
