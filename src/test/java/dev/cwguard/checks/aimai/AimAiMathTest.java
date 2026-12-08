package dev.cwguard.checks.aimai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AimAiMathTest {
    @Test
    void extractsFeaturesFromAttackWindowOnly() {
        long time = 1_000_000_000L;
        List<AimAiMath.RotationSample> samples = List.of(
                new AimAiMath.RotationSample(20.0f, 4.0f, time),
                new AimAiMath.RotationSample(12.0f, 2.0f, time + 50_000_000L),
                new AimAiMath.RotationSample(5.0f, 1.0f, time + 100_000_000L),
                new AimAiMath.RotationSample(0.5f, 0.0f, time + 150_000_000L)
        );
        double[] features = AimAiMath.extractFeatures(samples, 0.0, 0.0);
        assertEquals(AimAiMath.FEATURE_COUNT, features.length);
        assertTrue(features[2] > 0.99);
        assertTrue(features[4] < 1.0);
        assertTrue(features[5] > 19.5);
    }

    @Test
    void supervisedModelPrefersMatchingCheatAndLegitExamples() {
        List<double[]> cheat = new ArrayList<>();
        List<double[]> legit = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            cheat.add(new double[]{1.0 + i * 0.01, 0.05, 0.98, 18.0, 0.3, 17.0, 8.0});
            legit.add(new double[]{7.0 + i * 0.01, 1.2, 0.35, 25.0, 9.0, 2.0, 3.0});
        }
        AimAiMath.Model model = AimAiMath.train(cheat, legit, 5);
        assertTrue(model.scoreCheat(cheat.get(0)) >= 80);
        assertTrue(model.scoreCheat(legit.get(0)) <= 20);
    }

    @Test
    void modelIsUnavailableWithoutBothLabels() {
        List<double[]> cheat = List.of(new double[]{1, 0, 1, 2, 0, 2, 4});
        assertEquals(null, AimAiMath.train(cheat, List.of(), 3));
    }

    @Test
    void yawWrapAroundUsesTheShortestRotation() {
        assertEquals(2.0, AimAiMath.wrapDegrees(-179.0 - 179.0), 0.0001);
    }
}
