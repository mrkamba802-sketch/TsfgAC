package dev.cwguard.checks.noslow;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NoSlowUseTimingTest {

    @Test
    void capturesInteractionStartBeforeTheNextSamplerTick() {
        assertEquals(40L, NoSlowUseTiming.startIfAbsent(-1L, 40L));
    }

    @Test
    void samplerDoesNotOverwriteEarlierInteractionStart() {
        assertEquals(40L, NoSlowUseTiming.startIfAbsent(40L, 41L));
    }

    @Test
    void instantFoodConsumptionIsRecognizedAsTooFast() {
        assertTrue(NoSlowUseTiming.completedTooQuickly(40L, 40L, 28));
    }

    @Test
    void validVanillaFoodDurationIsAccepted() {
        assertFalse(NoSlowUseTiming.completedTooQuickly(40L, 72L, 28));
    }

    @Test
    void missingStartSampleDoesNotInventAFastEatViolation() {
        assertFalse(NoSlowUseTiming.completedTooQuickly(-1L, 40L, 28));
        assertEquals(-1L, NoSlowUseTiming.elapsedTicks(-1L, 40L));
    }

    @Test
    void elapsedTimeNeverBecomesNegative() {
        assertEquals(0L, NoSlowUseTiming.elapsedTicks(42L, 40L));
    }
}
