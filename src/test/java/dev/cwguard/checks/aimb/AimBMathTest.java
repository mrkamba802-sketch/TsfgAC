package dev.cwguard.checks.aimb;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AimBMathTest {

    @Test
    void uniformStraightRotationHasLowSpeedVariationAndHighDirectionConsistency() {
        List<AimBMath.RotationSample> samples = new ArrayList<>();
        long time = 1_000_000_000L;
        float yaw = 0.0f;
        samples.add(new AimBMath.RotationSample(yaw, 0.0f, time));

        for (int i = 0; i < 16; i++) {
            long interval = (i % 3 == 0) ? 45_000_000L : 55_000_000L;
            time += interval;
            yaw += (float) (12.0 * interval / 1_000_000_000.0);
            samples.add(new AimBMath.RotationSample(yaw, 0.0f, time));
        }

        AimBMath.Metrics metrics = AimBMath.analyze(samples);

        assertTrue(metrics.sampleCount() >= 14);
        assertTrue(metrics.angularSpeedCoefficientOfVariation() < 0.001);
        assertTrue(metrics.directionConsistency() > 0.999);
    }

    @Test
    void reversingJitterDoesNotLookLikeAConsistentTrackingPath() {
        List<AimBMath.RotationSample> samples = new ArrayList<>();
        long time = 1_000_000_000L;
        float yaw = 0.0f;
        samples.add(new AimBMath.RotationSample(yaw, 0.0f, time));

        for (int i = 0; i < 16; i++) {
            time += 50_000_000L;
            yaw += (i % 2 == 0) ? 0.8f : -0.65f;
            samples.add(new AimBMath.RotationSample(yaw, 0.0f, time));
        }

        AimBMath.Metrics metrics = AimBMath.analyze(samples);

        assertTrue(metrics.directionConsistency() < 0.20);
    }

    @Test
    void irregularSpeedDoesNotFitAUniformRotationProfile() {
        List<AimBMath.RotationSample> samples = new ArrayList<>();
        long time = 1_000_000_000L;
        float yaw = 0.0f;
        samples.add(new AimBMath.RotationSample(yaw, 0.0f, time));

        for (int i = 0; i < 16; i++) {
            time += 50_000_000L;
            yaw += (i % 2 == 0) ? 0.15f : 1.1f;
            samples.add(new AimBMath.RotationSample(yaw, 0.0f, time));
        }

        AimBMath.Metrics metrics = AimBMath.analyze(samples);

        assertTrue(metrics.angularSpeedCoefficientOfVariation() > 0.50);
    }
}
