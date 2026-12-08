package dev.cwguard.checks.aimai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AimAiMathTest {
    @Test
    void extractsRotationAndTimingFeaturesFromAttackWindow() {
        long time = 1_000_000_000L;
        List<AimAiMath.RotationSample> samples = List.of(
                new AimAiMath.RotationSample(20.0f, 4.0f, time),
                new AimAiMath.RotationSample(12.0f, 2.0f, time + 50_000_000L),
                new AimAiMath.RotationSample(5.0f, 1.0f, time + 100_000_000L),
                new AimAiMath.RotationSample(0.5f, 0.0f, time + 150_000_000L)
        );
        double[] features = AimAiMath.extractFeatures(samples, 0.0, 0.0);
        assertEquals(16, features.length);
        assertTrue(features[2] > 0.99);
        assertTrue(features[4] < 1.0);
        assertTrue(features[5] > 19.5);
        assertTrue(features[7] > 0.0);
        assertTrue(features[8] >= features[7]);
        assertTrue(features[11] > 0.0);
        assertEquals(0.0, features[15]);
    }

    @Test
    void extractsStableAngularSpeedAndPacketInterval() {
        long time = 1_000_000_000L;
        List<AimAiMath.RotationSample> samples = List.of(
                new AimAiMath.RotationSample(0.0f, 0.0f, time),
                new AimAiMath.RotationSample(10.0f, 0.0f, time + 50_000_000L),
                new AimAiMath.RotationSample(20.0f, 0.0f, time + 100_000_000L)
        );
        double[] features = AimAiMath.extractFeatures(samples, 20.0, 0.0);
        assertEquals(200.0, features[7], 0.0001);
        assertEquals(200.0, features[8], 0.0001);
        assertEquals(0.0, features[9], 0.0001);
        assertEquals(0.0, features[10], 0.0001);
        assertEquals(50.0, features[11], 0.0001);
    }

    @Test
    void extractsAngularAccelerationWhenTurnSpeedChanges() {
        long time = 1_000_000_000L;
        List<AimAiMath.RotationSample> samples = List.of(
                new AimAiMath.RotationSample(0.0f, 0.0f, time),
                new AimAiMath.RotationSample(5.0f, 0.0f, time + 50_000_000L),
                new AimAiMath.RotationSample(15.0f, 0.0f, time + 100_000_000L)
        );
        double[] features = AimAiMath.extractFeatures(samples, 15.0, 0.0);
        assertEquals(150.0, features[7], 0.0001);
        assertEquals(200.0, features[8], 0.0001);
        assertEquals(2000.0, features[10], 0.0001);
    }

    @Test
    void ignoresDuplicateAndVeryLongPacketIntervalsForTiming() {
        List<AimAiMath.RotationSample> samples = List.of(
                new AimAiMath.RotationSample(0.0f, 0.0f, 1_000_000_000L),
                new AimAiMath.RotationSample(5.0f, 0.0f, 1_000_000_000L),
                new AimAiMath.RotationSample(10.0f, 0.0f, 1_400_000_000L)
        );
        double[] features = AimAiMath.extractFeatures(samples, 10.0, 0.0);
        assertEquals(0.0, features[7]);
        assertEquals(0.0, features[8]);
        assertEquals(0.0, features[11]);
    }

    @Test
    void doesNotInferAccelerationAcrossLongPacketGap() {
        List<AimAiMath.RotationSample> samples = List.of(
                new AimAiMath.RotationSample(0.0f, 0.0f, 1_000_000_000L),
                new AimAiMath.RotationSample(5.0f, 0.0f, 1_050_000_000L),
                new AimAiMath.RotationSample(10.0f, 0.0f, 1_450_000_000L),
                new AimAiMath.RotationSample(20.0f, 0.0f, 1_500_000_000L)
        );
        double[] features = AimAiMath.extractFeatures(samples, 20.0, 0.0);
        assertEquals(0.0, features[10], 0.0001);
    }

    @Test
    void includesMotionAndTrackingFeaturesForRepeatedPvpTarget() {
        long time = 1_000_000_000L;
        List<AimAiMath.RotationSample> samples = List.of(
                new AimAiMath.RotationSample(0.0f, 0.0f, time),
                new AimAiMath.RotationSample(2.0f, 0.0f, time + 50_000_000L)
        );
        AimAiMath.TargetMotionFeatures motion =
                new AimAiMath.TargetMotionFeatures(90.0, 0.8, -12.0, true);
        double[] features = AimAiMath.extractFeatures(samples, 2.0, 0.0, motion);
        assertEquals(90.0, features[12], 0.0001);
        assertEquals(0.8, features[13], 0.0001);
        assertEquals(-12.0, features[14], 0.0001);
        assertEquals(1.0, features[15]);
    }

    @Test
    void supervisedModelPrefersMatchingCheatAndLegitExamples() {
        List<double[]> cheat = new ArrayList<>();
        List<double[]> legit = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            cheat.add(sample(1.0 + i * 0.01, 0.05, 0.98, 18.0, 0.3, 17.0, 8.0,
                    150.0, 160.0, 0.02, 10.0, 50.0, 20.0, 0.9, -15.0, 1.0));
            legit.add(sample(7.0 + i * 0.01, 1.2, 0.35, 25.0, 9.0, 2.0, 3.0,
                    90.0, 220.0, 0.8, 900.0, 50.0, 5.0, 0.1, 25.0, 1.0));
        }
        AimAiMath.Model model = AimAiMath.train(cheat, legit, 5);
        assertTrue(model.scoreCheat(cheat.get(0)) >= 80);
        assertTrue(model.scoreCheat(legit.get(0)) <= 20);
    }


    @Test
    void targetMovementDoesNotOverrideAimDetectionWhenOpponentIsStationary() {
        List<double[]> cheat = new ArrayList<>();
        List<double[]> legit = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            cheat.add(sample(0.0, 0.2, 0.3, 1.0, 0.4, 0.5, 4.0,
                    50.0, 80.0, 0.1, 100.0, 50.0, 900.0, 1.0, 1800.0, 1.0));
            legit.add(sample(1.0, 0.2, 0.3, 1.0, 0.4, 0.5, 4.0,
                    50.0, 80.0, 0.1, 100.0, 50.0, 0.0, 0.0, 0.0, 0.0));
        }

        AimAiMath.Model model = AimAiMath.train(cheat, legit, 5);
        // Same attacker aim signature as CHEAT, but target-motion fields match
        // a stationary opponent (for example, one eating or drinking).
        double[] stationaryTarget = sample(0.0, 0.2, 0.3, 1.0, 0.4, 0.5, 4.0,
                50.0, 80.0, 0.1, 100.0, 50.0, 0.0, 0.0, 0.0, 0.0);
        double[] movingTarget = sample(0.0, 0.2, 0.3, 1.0, 0.4, 0.5, 4.0,
                50.0, 80.0, 0.1, 100.0, 50.0, 900.0, 1.0, 1800.0, 1.0);

        int stationaryScore = model.scoreCheat(stationaryTarget);
        assertTrue(stationaryScore >= 80);
        assertEquals(stationaryScore, model.scoreCheat(movingTarget));
    }


    @Test
    void keepsMeleeAimEvidenceWhenAbsorptionConsumesAllHealthDamage() {
        // The base melee damage is positive even when absorption hearts
        // consume the entire hit and the target's health damage is zero.
        assertTrue(AimAiCheck.hasPositiveBaseDamage(3.0));
        assertTrue(AimAiCheck.hasPositiveBaseDamage(0.5));
        assertTrue(!AimAiCheck.hasPositiveBaseDamage(0.0));
        assertTrue(!AimAiCheck.hasPositiveBaseDamage(-1.0));
        assertTrue(!AimAiCheck.hasPositiveBaseDamage(Double.NaN));
    }

    @Test
    void modelIsUnavailableWithoutBothLabels() {
        List<double[]> cheat = List.of(sample(1, 0, 1, 2, 0, 2, 4,
                1, 2, 0, 0, 50, 0, 0, 0, 0));
        assertEquals(null, AimAiMath.train(cheat, List.of(), 3));
    }

    @Test
    void yawWrapAroundUsesTheShortestRotation() {
        assertEquals(2.0, AimAiMath.wrapDegrees(-179.0 - 179.0), 0.0001);
    }

    private static double[] sample(double... values) {
        assertEquals(16, values.length);
        return values;
    }
}
