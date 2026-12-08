package dev.cwguard.checks.aimai;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Deterministic, player-grouped holdout validation. A player's samples are never
 * split between the training and validation sets.
 */
public final class AimAiValidation {
    private AimAiValidation() {
    }

    public static Split splitByPlayer(List<Sample> samples, int holdoutPercent) {
        Map<UUID, List<Sample>> grouped = new LinkedHashMap<>();
        if (samples != null) {
            for (Sample sample : samples) {
                if (sample == null || !isValidFeatures(sample.features())) {
                    continue;
                }
                grouped.computeIfAbsent(sample.playerId(), ignored -> new ArrayList<>())
                        .add(sample);
            }
        }

        Set<UUID> cheatPlayers = new HashSet<>();
        Set<UUID> legitPlayers = new HashSet<>();
        for (Map.Entry<UUID, List<Sample>> entry : grouped.entrySet()) {
            for (Sample sample : entry.getValue()) {
                if (sample.cheat()) {
                    cheatPlayers.add(entry.getKey());
                } else {
                    legitPlayers.add(entry.getKey());
                }
            }
        }

        List<UUID> orderedPlayers = new ArrayList<>(grouped.keySet());
        orderedPlayers.sort(Comparator.comparing(AimAiValidation::stableKey));

        if (cheatPlayers.size() < 2 || legitPlayers.size() < 2) {
            return new Split(false,
                    "Для независимой проверки нужны минимум два разных CHEAT-игрока "
                            + "и два разных LEGIT-игрока.",
                    flatten(grouped, orderedPlayers), List.of());
        }

        Set<UUID> heldOut = new LinkedHashSet<>();
        for (UUID playerId : orderedPlayers) {
            if (cheatPlayers.contains(playerId) && legitPlayers.contains(playerId)) {
                heldOut.add(playerId);
                break;
            }
        }

        if (heldOut.isEmpty()) {
            for (UUID playerId : orderedPlayers) {
                if (cheatPlayers.contains(playerId)) {
                    heldOut.add(playerId);
                    break;
                }
            }
            for (UUID playerId : orderedPlayers) {
                if (legitPlayers.contains(playerId)) {
                    heldOut.add(playerId);
                    break;
                }
            }
        }

        int boundedPercent = Math.max(5, Math.min(40, holdoutPercent));
        int desiredHoldoutPlayers = Math.max(heldOut.size(),
                (int) Math.ceil(orderedPlayers.size() * boundedPercent / 100.0));

        int remainingCheatPlayers = cheatPlayers.size()
                - countIntersection(heldOut, cheatPlayers);
        int remainingLegitPlayers = legitPlayers.size()
                - countIntersection(heldOut, legitPlayers);

        for (UUID playerId : orderedPlayers) {
            if (heldOut.size() >= desiredHoldoutPlayers) {
                break;
            }
            if (heldOut.contains(playerId)) {
                continue;
            }

            boolean hasCheat = cheatPlayers.contains(playerId);
            boolean hasLegit = legitPlayers.contains(playerId);
            if ((hasCheat && remainingCheatPlayers <= 1)
                    || (hasLegit && remainingLegitPlayers <= 1)) {
                continue;
            }

            heldOut.add(playerId);
            if (hasCheat) {
                remainingCheatPlayers--;
            }
            if (hasLegit) {
                remainingLegitPlayers--;
            }
        }

        List<Sample> training = new ArrayList<>();
        List<Sample> validation = new ArrayList<>();
        for (UUID playerId : orderedPlayers) {
            List<Sample> destination = heldOut.contains(playerId) ? validation : training;
            destination.addAll(grouped.get(playerId));
        }

        boolean bothClassesInTraining = containsClass(training, true)
                && containsClass(training, false);
        boolean bothClassesInValidation = containsClass(validation, true)
                && containsClass(validation, false);
        if (!bothClassesInTraining || !bothClassesInValidation) {
            return new Split(false,
                    "Не удалось сформировать независимые группы с обоими классами.",
                    flatten(grouped, orderedPlayers), List.of());
        }

        return new Split(true, "",
                List.copyOf(training), List.copyOf(validation));
    }

    public static Result evaluate(AimAiMath.Model model, Split split, int scoreThreshold) {
        if (model == null || split == null || !split.available()) {
            String reason = split == null ? "Проверка не сформирована."
                    : split.reason();
            return unavailable(reason, split, scoreThreshold);
        }

        int truePositives = 0;
        int falsePositives = 0;
        int trueNegatives = 0;
        int falseNegatives = 0;

        int threshold = Math.max(0, Math.min(100, scoreThreshold));
        for (Sample sample : split.validation()) {
            boolean predictedCheat = model.scoreCheat(sample.features()) >= threshold;
            if (sample.cheat() && predictedCheat) {
                truePositives++;
            } else if (sample.cheat()) {
                falseNegatives++;
            } else if (predictedCheat) {
                falsePositives++;
            } else {
                trueNegatives++;
            }
        }

        int total = truePositives + falsePositives + trueNegatives + falseNegatives;
        double accuracy = ratio(truePositives + trueNegatives, total);
        double precision = ratio(truePositives, truePositives + falsePositives);
        double recall = ratio(truePositives, truePositives + falseNegatives);
        double f1 = precision + recall == 0.0
                ? 0.0 : 2.0 * precision * recall / (precision + recall);
        double falsePositiveRate = ratio(falsePositives,
                falsePositives + trueNegatives);

        return new Result(true, "", threshold,
                split.trainingPlayers(), split.validationPlayers(),
                split.trainingCheatSamples(), split.trainingLegitSamples(),
                split.validationCheatSamples(), split.validationLegitSamples(),
                truePositives, falsePositives, trueNegatives, falseNegatives,
                accuracy, precision, recall, f1, falsePositiveRate);
    }

    public static Result unavailable(String reason, Split split, int scoreThreshold) {
        if (split == null) {
            return new Result(false, reason, scoreThreshold,
                    0, 0, 0, 0, 0, 0,
                    0, 0, 0, 0, 0.0, 0.0, 0.0, 0.0, 0.0);
        }
        return new Result(false, reason, scoreThreshold,
                split.trainingPlayers(), split.validationPlayers(),
                split.trainingCheatSamples(), split.trainingLegitSamples(),
                split.validationCheatSamples(), split.validationLegitSamples(),
                0, 0, 0, 0, 0.0, 0.0, 0.0, 0.0, 0.0);
    }

    private static int countIntersection(Set<UUID> left, Set<UUID> right) {
        int count = 0;
        for (UUID value : left) {
            if (right.contains(value)) {
                count++;
            }
        }
        return count;
    }

    private static boolean containsClass(List<Sample> samples, boolean cheat) {
        for (Sample sample : samples) {
            if (sample.cheat() == cheat) {
                return true;
            }
        }
        return false;
    }

    private static List<Sample> flatten(Map<UUID, List<Sample>> grouped,
                                        List<UUID> orderedPlayers) {
        List<Sample> all = new ArrayList<>();
        for (UUID playerId : orderedPlayers) {
            all.addAll(grouped.get(playerId));
        }
        return List.copyOf(all);
    }

    private static boolean isValidFeatures(double[] features) {
        if (features == null || features.length != AimAiMath.FEATURE_COUNT) {
            return false;
        }
        for (double value : features) {
            if (!Double.isFinite(value)) {
                return false;
            }
        }
        return true;
    }

    private static String stableKey(UUID playerId) {
        return UUID.nameUUIDFromBytes(
                ("CWguard-AimAI-validation-v1:" + playerId)
                        .getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static double ratio(int numerator, int denominator) {
        return denominator == 0 ? 0.0 : (double) numerator / denominator;
    }

    public record Sample(UUID playerId, double[] features, boolean cheat) {
        public Sample {
            if (playerId == null) {
                throw new IllegalArgumentException("playerId cannot be null");
            }
            features = features == null ? new double[0] : features.clone();
        }

        @Override
        public double[] features() {
            return features.clone();
        }
    }

    public record Split(boolean available, String reason,
                        List<Sample> training, List<Sample> validation) {
        public Split {
            reason = reason == null ? "" : reason;
            training = List.copyOf(training);
            validation = List.copyOf(validation);
        }

        public int trainingPlayers() {
            return distinctPlayers(training);
        }

        public int validationPlayers() {
            return distinctPlayers(validation);
        }

        public int trainingCheatSamples() {
            return countSamples(training, true);
        }

        public int trainingLegitSamples() {
            return countSamples(training, false);
        }

        public int validationCheatSamples() {
            return countSamples(validation, true);
        }

        public int validationLegitSamples() {
            return countSamples(validation, false);
        }

        private static int distinctPlayers(List<Sample> samples) {
            Set<UUID> players = new HashSet<>();
            for (Sample sample : samples) {
                players.add(sample.playerId());
            }
            return players.size();
        }

        private static int countSamples(List<Sample> samples, boolean cheat) {
            int count = 0;
            for (Sample sample : samples) {
                if (sample.cheat() == cheat) {
                    count++;
                }
            }
            return count;
        }
    }

    public record Result(boolean available, String reason, int scoreThreshold,
                         int trainingPlayers, int validationPlayers,
                         int trainingCheatSamples, int trainingLegitSamples,
                         int validationCheatSamples, int validationLegitSamples,
                         int truePositives, int falsePositives,
                         int trueNegatives, int falseNegatives,
                         double accuracy, double precision, double recall,
                         double f1, double falsePositiveRate) {
        public Result {
            reason = reason == null ? "" : reason;
        }
    }
}
