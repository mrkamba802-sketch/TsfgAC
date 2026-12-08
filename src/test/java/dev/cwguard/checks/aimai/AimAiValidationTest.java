package dev.cwguard.checks.aimai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AimAiValidationTest {
    @Test
    void splitKeepsEveryPlayersSamplesTogetherAndIsDeterministic() {
        List<AimAiValidation.Sample> samples = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            samples.add(sample(id(i), true, 0.0));
            samples.add(sample(id(i), true, 0.1));
        }
        for (int i = 6; i <= 10; i++) {
            samples.add(sample(id(i), false, 10.0));
            samples.add(sample(id(i), false, 10.1));
        }

        AimAiValidation.Split first = AimAiValidation.splitByPlayer(samples, 20);
        AimAiValidation.Split second = AimAiValidation.splitByPlayer(samples, 20);

        assertTrue(first.available());
        assertEquals(first.training(), second.training());
        assertEquals(first.validation(), second.validation());

        Set<UUID> trainingPlayers = playerIds(first.training());
        Set<UUID> validationPlayers = playerIds(first.validation());
        Set<UUID> overlap = new HashSet<>(trainingPlayers);
        overlap.retainAll(validationPlayers);
        assertTrue(overlap.isEmpty());
        assertTrue(containsBothLabels(first.training()));
        assertTrue(containsBothLabels(first.validation()));
        assertTrue(first.validationPlayers() >= 2);
    }

    @Test
    void aPlayerWithBothLabelsStillBelongsToOnlyOneGroup() {
        UUID dualLabelPlayer = id(1);
        List<AimAiValidation.Sample> samples = List.of(
                sample(dualLabelPlayer, true, 0.0),
                sample(dualLabelPlayer, false, 10.0),
                sample(id(2), true, 0.1),
                sample(id(3), false, 10.1)
        );

        AimAiValidation.Split split = AimAiValidation.splitByPlayer(samples, 20);

        assertTrue(split.available());
        Set<UUID> training = playerIds(split.training());
        Set<UUID> validation = playerIds(split.validation());
        assertFalse(training.contains(dualLabelPlayer) && validation.contains(dualLabelPlayer));
        assertTrue(containsBothLabels(split.training()));
        assertTrue(containsBothLabels(split.validation()));
    }

    @Test
    void independentValidationIsUnavailableWithOnlyOneCheatPlayer() {
        List<AimAiValidation.Sample> samples = List.of(
                sample(id(1), true, 0.0),
                sample(id(2), false, 10.0),
                sample(id(3), false, 10.1)
        );

        AimAiValidation.Split split = AimAiValidation.splitByPlayer(samples, 20);

        assertFalse(split.available());
        assertFalse(split.reason().isBlank());
        assertEquals(0, split.validation().size());
        assertEquals(samples.size(), split.training().size());
    }

    @Test
    void computesConfusionMatrixAndValidationMetrics() {
        List<double[]> trainCheat = List.of(vector(0.0), vector(0.1));
        List<double[]> trainLegit = List.of(vector(10.0), vector(10.1));
        AimAiMath.Model model = AimAiMath.train(trainCheat, trainLegit, 1);

        List<AimAiValidation.Sample> training = List.of(
                sample(id(1), true, 0.0),
                sample(id(2), false, 10.0)
        );
        List<AimAiValidation.Sample> validation = List.of(
                sample(id(3), true, 0.0),   // TP
                sample(id(4), true, 10.0),  // FN
                sample(id(5), false, 0.0),  // FP
                sample(id(6), false, 10.0) // TN
        );
        AimAiValidation.Split split =
                new AimAiValidation.Split(true, "", training, validation);

        AimAiValidation.Result result = AimAiValidation.evaluate(model, split, 70);

        assertTrue(result.available());
        assertEquals(1, result.truePositives());
        assertEquals(1, result.falsePositives());
        assertEquals(1, result.trueNegatives());
        assertEquals(1, result.falseNegatives());
        assertEquals(0.5, result.accuracy(), 0.0001);
        assertEquals(0.5, result.precision(), 0.0001);
        assertEquals(0.5, result.recall(), 0.0001);
        assertEquals(0.5, result.f1(), 0.0001);
        assertEquals(0.5, result.falsePositiveRate(), 0.0001);
    }

    private static boolean containsBothLabels(List<AimAiValidation.Sample> samples) {
        boolean cheat = false;
        boolean legit = false;
        for (AimAiValidation.Sample sample : samples) {
            cheat |= sample.cheat();
            legit |= !sample.cheat();
        }
        return cheat && legit;
    }

    private static Set<UUID> playerIds(List<AimAiValidation.Sample> samples) {
        Set<UUID> ids = new HashSet<>();
        for (AimAiValidation.Sample sample : samples) {
            ids.add(sample.playerId());
        }
        return ids;
    }

    private static AimAiValidation.Sample sample(UUID id, boolean cheat, double marker) {
        return new AimAiValidation.Sample(id, vector(marker), cheat);
    }

    private static double[] vector(double marker) {
        double[] values = new double[AimAiMath.FEATURE_COUNT];
        java.util.Arrays.fill(values, marker);
        return values;
    }

    private static UUID id(long value) {
        return new UUID(0L, value);
    }
}
