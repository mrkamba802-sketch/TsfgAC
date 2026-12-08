package dev.cwguard.checks.aimc;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AimCMathTest {
    @Test
    void shortMonotonicMicroCorrectionsConvergeOnTarget() {
        long time = 1_000_000_000L;
        List<AimCMath.RotationSample> samples = List.of(
                new AimCMath.RotationSample(18.0f, 0.0f, time),
                new AimCMath.RotationSample(12.0f, 0.0f, time + 40_000_000L),
                new AimCMath.RotationSample(6.0f, 0.0f, time + 80_000_000L),
                new AimCMath.RotationSample(0.5f, 0.0f, time + 120_000_000L)
        );
        AimCMath.Metrics metrics = AimCMath.analyze(samples, 0.0, 0.0);
        assertEquals(4, metrics.sampleCount());
        assertEquals(120_000_000L, metrics.durationNanos());
        assertTrue(metrics.improvement() > 17.0);
        assertEquals(1.0, metrics.monotonicRatio(), 0.0001);
        assertTrue(metrics.maximumStep() <= 6.0);
    }

    @Test
    void reversingCorrectionsReduceMonotonicity() {
        long time = 1_000_000_000L;
        List<AimCMath.RotationSample> samples = List.of(
                new AimCMath.RotationSample(18.0f, 0.0f, time),
                new AimCMath.RotationSample(12.0f, 0.0f, time + 40_000_000L),
                new AimCMath.RotationSample(14.0f, 0.0f, time + 80_000_000L),
                new AimCMath.RotationSample(6.0f, 0.0f, time + 120_000_000L),
                new AimCMath.RotationSample(9.0f, 0.0f, time + 160_000_000L),
                new AimCMath.RotationSample(0.5f, 0.0f, time + 200_000_000L)
        );
        AimCMath.Metrics metrics = AimCMath.analyze(samples, 0.0, 0.0);
        assertTrue(metrics.monotonicRatio() < 0.70);
    }

    @Test
    void yawWrapAroundIsMeasuredAsTheShortTurn() {
        long time = 1_000_000_000L;
        List<AimCMath.RotationSample> samples = List.of(
                new AimCMath.RotationSample(170.0f, 0.0f, time),
                new AimCMath.RotationSample(175.0f, 0.0f, time + 40_000_000L),
                new AimCMath.RotationSample(179.0f, 0.0f, time + 80_000_000L),
                new AimCMath.RotationSample(-179.5f, 0.0f, time + 120_000_000L)
        );
        AimCMath.Metrics metrics = AimCMath.analyze(samples, -179.5, 0.0);
        assertTrue(metrics.totalRotation() < 12.0);
        assertTrue(metrics.finalError() < 0.01);
    }
}
