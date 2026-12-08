package dev.cwguard.checks.aima;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AimAMathTest {

    @Test
    void vanillaMouseStepsProduceStrongGcdFit() {
        List<AimAMath.RotationDelta> samples = new ArrayList<>();
        double step = 0.15;
        for (int i = 1; i <= 60; i++) {
            double yaw = ((i * 7) % 31 - 15) * step;
            double pitch = ((i * 11) % 19 - 9) * step;
            samples.add(new AimAMath.RotationDelta(yaw, pitch));
        }

        AimAMath.GcdFit fit = AimAMath.bestGcdFit(samples);

        assertTrue(fit.ratio() >= 0.95, "fit=" + fit);
        assertEquals(step, fit.step(), 0.0002);
    }

    @Test
    void unquantizedRotationSeriesDoesNotFitMouseGrid() {
        List<AimAMath.RotationDelta> samples = new ArrayList<>();
        for (int i = 1; i <= 60; i++) {
            double yaw = ((i * 137) % 997) / 997.0 * 24.0 + 0.00017 * i;
            double pitch = ((i * 313) % 991) / 991.0 * 14.0 + 0.00031 * i;
            samples.add(new AimAMath.RotationDelta(yaw, pitch));
        }

        AimAMath.GcdFit fit = AimAMath.bestGcdFit(samples);

        assertTrue(fit.ratio() < 0.78, "fit=" + fit);
    }

    @Test
    void yawDifferenceWrapsAcrossTheMinus180Boundary() {
        assertEquals(2.0, AimAMath.wrapDegrees(-179.0 - 179.0), 0.000001);
        assertEquals(-2.0, AimAMath.wrapDegrees(179.0 - (-179.0)), 0.000001);
    }

    @Test
    void angularErrorWeightsYawNearTheVerticalAxis() {
        double error = AimAMath.angularError(0.0f, 85.0f, 10.0, 85.0);
        assertTrue(error < 1.0);
    }
}
