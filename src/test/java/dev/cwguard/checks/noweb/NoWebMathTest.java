package dev.cwguard.checks.noweb;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NoWebMathTest {

    @Test
    void speedEffectLevelOneHundredScalesEffectiveAttributeWithoutCap() {
        double base = NoWebMath.maximumHorizontalInWeb(
                0.1, false, false, false, 0.0, 1.0, 0.0, 0.0);
        // Vanilla Speed I..C yields a 21x MOVEMENT_SPEED multiplier at level 100.
        double speedOneHundred = NoWebMath.maximumHorizontalInWeb(
                2.1, false, false, false, 0.0, 1.0, 0.0, 0.0);

        assertEquals(base * 21.0, speedOneHundred, 1.0E-9);
    }

    @Test
    void weavingDoublesWebMovementBudget() {
        double normal = NoWebMath.maximumHorizontalInWeb(
                0.1, false, false, false, 0.0, 1.0, 0.0, 0.0);
        double weaving = NoWebMath.maximumHorizontalInWeb(
                0.1, false, true, false, 0.0, 1.0, 0.0, 0.0);

        assertEquals(normal * 2.0, weaving, 1.0E-9);
    }

    @Test
    void sprintJumpAndKnockbackAreAddedToTheMovementBudget() {
        double base = NoWebMath.maximumHorizontalInWeb(
                0.1, false, false, false, 0.0, 1.0, 0.0, 0.0);
        double adjusted = NoWebMath.maximumHorizontalInWeb(
                0.1, true, false, true, 0.4, 1.0, 0.0, 0.05);

        assertTrue(adjusted > base);
        assertEquals(
                base * 1.30 + 0.05 + 0.4 * 0.25,
                adjusted,
                1.0E-9
        );
    }

    @Test
    void weavingAlsoScalesTheJumpAllowance() {
        double normal = NoWebMath.maximumHorizontalInWeb(
                0.1, false, false, true, 0.0, 1.0, 0.0, 0.05);
        double weaving = NoWebMath.maximumHorizontalInWeb(
                0.1, false, true, true, 0.0, 1.0, 0.0, 0.05);

        assertEquals(normal * 2.0, weaving, 1.0E-9);
    }

    @Test
    void velocityImpulseDecaysDuringItsConfiguredWindow() {
        double initial = NoWebMath.decayedImpulse(1.0, 0.0, 0.78);
        double afterFiveTicks = NoWebMath.decayedImpulse(1.0, 5.0, 0.78);
        double afterTenTicks = NoWebMath.decayedImpulse(1.0, 10.0, 0.78);

        assertEquals(1.0, initial, 1.0E-9);
        assertTrue(afterFiveTicks < initial);
        assertTrue(afterTenTicks < afterFiveTicks);
    }

    @Test
    void tightenedDefaultBudgetLeavesOnlyASmallMarginAboveVanilla() {
        double allowed = NoWebMath.maximumHorizontalInWeb(
                0.1, false, false, false, 0.0, 1.05, 0.005, 0.025);

        assertEquals(0.0617, allowed, 1.0E-9);
        assertTrue(0.0620 > allowed);
        assertTrue(allowed < 0.1025); // former default budget
    }

    @Test
    void verticalBudgetAccountsForJumpBoostAndWeaving() {
        double normal = NoWebMath.maximumVerticalInWeb(0.14, -1, false);
        double jumpBoostOne = NoWebMath.maximumVerticalInWeb(0.14, 0, false);
        double jumpBoostThreeWithWeaving = NoWebMath.maximumVerticalInWeb(0.14, 2, true);

        assertEquals(0.14, normal, 1.0E-9);
        assertEquals(0.165, jumpBoostOne, 1.0E-9);
        assertEquals(0.43, jumpBoostThreeWithWeaving, 1.0E-9);
    }

    @Test
    void invalidImpulseValuesCannotCreateAnUnboundedAllowance() {
        assertEquals(0.0, NoWebMath.decayedImpulse(Double.NaN, 1.0, 0.78), 0.0);
        assertEquals(0.0, NoWebMath.decayedImpulse(1.0, 1.0, Double.NaN), 0.0);
    }
}
