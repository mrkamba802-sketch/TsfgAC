package dev.cwguard.checks.aimc;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AimCMathTest {
    @Test
    void detectsRepeatedSinusoidalTargetError() {
        float[] yaw = {6, 3, -3, -6, -3, 3, 6, 3, -3, -6, -3, 3, 6, 3, -3};
        AimCMath.Metrics metrics = analyse(yaw, 40);

        assertTrue((metrics.patternMask() & AimCMath.PATTERN_SINUSOIDAL) != 0);
        assertTrue(metrics.sinusoidalCorrelation() >= 0.76);
        assertTrue(metrics.sinusoidalCycles() >= 1.45);
    }

    @Test
    void detectsRapidDirectionReversalsAsJitter() {
        float[] yaw = {9, 7, 9, 7, 9, 7, 9, 7, 9, 7, 9, 7};
        AimCMath.Metrics metrics = analyse(yaw, 30);

        assertTrue((metrics.patternMask() & AimCMath.PATTERN_JITTER) != 0);
        assertTrue(metrics.jitterReversals() >= 3);
        assertTrue(metrics.jitterRatio() >= 0.48);
    }

    @Test
    void detectsConstantSpeedFromTheFirstAimStep() {
        float[] yaw = {20, 17, 14, 11, 8, 5, 2, 0};
        AimCMath.Metrics metrics = analyse(yaw, 50);

        assertTrue((metrics.patternMask() & AimCMath.PATTERN_NO_ACCELERATION) != 0);
        assertTrue(metrics.initialSpeedRatio() >= 0.82);
        assertTrue(metrics.speedCoefficientOfVariation() <= 0.38);
        assertTrue(metrics.strongNoAcceleration());
    }

    @Test
    void doesNotCallAnAcceleratingTurnNoAcceleration() {
        float[] yaw = {20, 19.5f, 18.3f, 16.3f, 13.3f, 9.3f, 4.3f, 0};
        AimCMath.Metrics metrics = analyse(yaw, 35);

        assertFalse((metrics.patternMask() & AimCMath.PATTERN_NO_ACCELERATION) != 0);
    }

    @Test
    void handlesYawWrapAround() {
        long start = 1_000_000_000L;
        List<AimCMath.RotationSample> samples = List.of(
                new AimCMath.RotationSample(170.0f, 0.0f, start),
                new AimCMath.RotationSample(175.0f, 0.0f, start + 40_000_000L),
                new AimCMath.RotationSample(179.0f, 0.0f, start + 80_000_000L),
                new AimCMath.RotationSample(-179.5f, 0.0f, start + 120_000_000L),
                new AimCMath.RotationSample(-179.0f, 0.0f, start + 160_000_000L),
                new AimCMath.RotationSample(-179.5f, 0.0f, start + 200_000_000L)
        );

        AimCMath.Metrics metrics = AimCMath.analyze(samples, -179.5, 0.0);
        assertTrue(metrics.totalRotation() < 15.0);
        assertTrue(metrics.finalError() < 0.01);
    }

    @Test
    void ignoresNonIncreasingPacketTimestamps() {
        long start = 1_000_000_000L;
        List<AimCMath.RotationSample> samples = List.of(
                new AimCMath.RotationSample(10, 0, start),
                new AimCMath.RotationSample(8, 0, start + 40_000_000L),
                new AimCMath.RotationSample(6, 0, start + 40_000_000L),
                new AimCMath.RotationSample(4, 0, start + 120_000_000L),
                new AimCMath.RotationSample(2, 0, start + 160_000_000L)
        );

        assertTrue(AimCMath.analyze(samples, 0, 0).sampleCount() == 0);
    }

    private static AimCMath.Metrics analyse(float[] yaw, long intervalMillis) {
        long start = 1_000_000_000L;
        List<AimCMath.RotationSample> samples = new ArrayList<>();
        for (int i = 0; i < yaw.length; i++) {
            samples.add(new AimCMath.RotationSample(
                    yaw[i], 0.0f, start + i * intervalMillis * 1_000_000L));
        }
        return AimCMath.analyze(samples, 0.0, 0.0);
    }
}
