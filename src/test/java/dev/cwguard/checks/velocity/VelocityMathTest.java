package dev.cwguard.checks.velocity;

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
    void lateralMovementMakesVelocitySampleInconclusive() {
        assertFalse(VelocityMath.isStationaryHorizontalDisplacement(
                0.0, 0.25, 0.08
        ));
    }

    @Test
    void counterMovementMakesVelocitySampleInconclusive() {
        assertFalse(VelocityMath.isStationaryHorizontalDisplacement(
                -0.15, 0.0, 0.08
        ));
    }

    @Test
    void tinyHorizontalMovementCanBeEvaluated() {
        assertTrue(VelocityMath.isStationaryHorizontalDisplacement(
                0.03, 0.02, 0.08
        ));
    }

    @Test
    void invalidMovementIsNeverStationaryEvidence() {
        assertFalse(VelocityMath.isStationaryHorizontalDisplacement(
                Double.NaN, 0.0, 0.08
        ));
    }

    @Test
    void nearbyCollisionWithinExpectedDisplacementBlocksSample() {
        assertTrue(VelocityMath.isObstacleWithinKnockbackPath(
                0.42, 0.50, 0.10
        ));
    }

    @Test
    void distantCollisionDoesNotBlockSample() {
        assertFalse(VelocityMath.isObstacleWithinKnockbackPath(
                0.75, 0.50, 0.10
        ));
    }

    @Test
    void invalidCollisionDistanceIsNotTreatedAsBlocked() {
        assertFalse(VelocityMath.isObstacleWithinKnockbackPath(
                Double.NaN, 0.50, 0.10
        ));
    }

    @Test
    void invalidExpectedDistanceIsInconclusive() {
        assertTrue(Double.isInfinite(VelocityMath.projectedResponseRatio(
                1.0, 0.0, 1.0, 0.0, 0.0
        )));
    }
}
