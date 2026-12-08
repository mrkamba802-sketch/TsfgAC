package dev.tsfgac.checks.velocity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VelocityMathTest {

    @Test
    void fullMovementAlongTheImpulseHasFullResponse() {
        assertEquals(1.0,
                VelocityMath.projectedResponseRatio(1.25, 0.0, 1.0, 0.0, 1.25),
                0.000001);
    }

    @Test
    void perpendicularMovementDoesNotCountAsKnockbackResponse() {
        assertEquals(0.0,
                VelocityMath.projectedResponseRatio(0.0, 1.0, 1.0, 0.0, 1.25),
                0.000001);
    }

    @Test
    void movementAgainstTheImpulseProducesNegativeResponse() {
        assertTrue(VelocityMath.projectedResponseRatio(
                -0.5, 0.0, 1.0, 0.0, 1.25
        ) < 0.0);
    }

    @Test
    void initialVelocityAgainstImpulseMakesSampleInconclusive() {
        assertTrue(VelocityMath.hasOpposingInitialVelocity(
                -0.20, 0.0, 1.0, 0.0, 0.06
        ));
    }

    @Test
    void initialVelocityAlongImpulseDoesNotMakeSampleInconclusive() {
        assertFalse(VelocityMath.hasOpposingInitialVelocity(
                0.20, 0.0, 1.0, 0.0, 0.06
        ));
    }

    @Test
    void perpendicularInitialVelocityDoesNotMakeSampleInconclusive() {
        assertFalse(VelocityMath.hasOpposingInitialVelocity(
                0.0, 0.20, 1.0, 0.0, 0.06
        ));
    }

    @Test
    void tinyOpposingVelocityBelowToleranceIsNotSkipped() {
        assertFalse(VelocityMath.hasOpposingInitialVelocity(
                -0.04, 0.0, 1.0, 0.0, 0.06
        ));
    }

    @Test
    void invalidExpectedDistanceIsInconclusive() {
        assertTrue(Double.isInfinite(VelocityMath.projectedResponseRatio(
                1.0, 0.0, 1.0, 0.0, 0.0
        )));
    }
}
