package dev.tsfgac.checks.velocity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void invalidExpectedDistanceIsInconclusive() {
        assertTrue(Double.isInfinite(VelocityMath.projectedResponseRatio(
                1.0, 0.0, 1.0, 0.0, 0.0
        )));
    }
}
