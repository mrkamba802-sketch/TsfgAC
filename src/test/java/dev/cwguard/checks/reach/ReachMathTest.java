package dev.cwguard.checks.reach;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReachMathTest {

    @Test
    void measuresDistanceToNearestPointOnBox() {
        double distance = ReachMath.distanceToAabb(
                0.0, 0.5, 0.0,
                2.0, 0.0, 1.0,
                3.0, 2.0, 2.0
        );

        assertEquals(Math.sqrt(5.0), distance, 0.000001);
    }

    @Test
    void pointInsideBoxHasZeroDistance() {
        double distance = ReachMath.distanceToAabb(
                2.5, 1.0, 1.5,
                2.0, 0.0, 1.0,
                3.0, 2.0, 2.0
        );

        assertEquals(0.0, distance, 0.000001);
    }

    @Test
    void distanceToFaceUsesOnlyTheOutsideAxis() {
        double distance = ReachMath.distanceToAabb(
                1.75, 1.0, 1.5,
                2.0, 0.0, 1.0,
                3.0, 2.0, 2.0
        );

        assertEquals(0.25, distance, 0.000001);
    }

    @Test
    void invalidBoundsAreInconclusive() {
        double distance = ReachMath.distanceToAabb(
                0.0, 0.0, 0.0,
                2.0, 0.0, 0.0,
                1.0, 1.0, 1.0
        );

        assertTrue(Double.isInfinite(distance));
    }
}
