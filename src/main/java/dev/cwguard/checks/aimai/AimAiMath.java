package dev.cwguard.checks.aimai;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Supervised k-nearest-neighbours model for attack-synchronised PvP aim features. */
final class AimAiMath {
    static final int FEATURE_COUNT = 16;
    private static final int CLASSIFICATION_FEATURE_COUNT = 12;

    private AimAiMath() {
    }

    static double[] extractFeatures(List<RotationSample> samples,
                                    double targetYaw, double targetPitch) {
        return extractFeatures(samples, targetYaw, targetPitch,
                new TargetMotionFeatures(0.0, 0.0, 0.0, false));
    }

    static double[] extractFeatures(List<RotationSample> samples,
                                    double targetYaw, double targetPitch,
                                    TargetMotionFeatures targetMotion) {
        if (samples == null || samples.isEmpty()
                || !Double.isFinite(targetYaw) || !Double.isFinite(targetPitch)) {
            return new double[FEATURE_COUNT];
        }

        TargetMotionFeatures motion = targetMotion == null
                ? new TargetMotionFeatures(0.0, 0.0, 0.0, false)
                : targetMotion;

        RotationSample first = samples.get(0);
        RotationSample last = samples.get(samples.size() - 1);
        double startError = angularError(first.yaw(), first.pitch(), targetYaw, targetPitch);
        double previousError = startError;
        double totalRotation = 0.0;
        double stepSum = 0.0;
        double stepSquaredSum = 0.0;
        int improvingSteps = 0;
        int stepCount = 0;

        List<Double> angularSpeeds = new ArrayList<>();
        List<Double> packetIntervalsMillis = new ArrayList<>();
        List<Long> angularSpeedTimestamps = new ArrayList<>();

        for (int i = 1; i < samples.size(); i++) {
            RotationSample previous = samples.get(i - 1);
            RotationSample current = samples.get(i);
            double yawDelta = wrapDegrees(current.yaw() - previous.yaw());
            double pitchDelta = current.pitch() - previous.pitch();
            double step = Math.hypot(yawDelta, pitchDelta);
            double currentError = angularError(current.yaw(), current.pitch(),
                    targetYaw, targetPitch);
            if (!Double.isFinite(step) || !Double.isFinite(currentError)) {
                return new double[FEATURE_COUNT];
            }

            totalRotation += step;
            stepSum += step;
            stepSquaredSum += step * step;
            stepCount++;
            if (previousError - currentError > 0.02) {
                improvingSteps++;
            }
            previousError = currentError;

            long intervalNanos = current.timestampNanos() - previous.timestampNanos();
            // Ignore duplicate/out-of-order timestamps and long packet gaps. They
            // are not reliable measurements of the player's input rate.
            if (intervalNanos > 0L && intervalNanos <= 250_000_000L) {
                double intervalSeconds = intervalNanos / 1_000_000_000.0;
                double speed = step / intervalSeconds;
                if (Double.isFinite(speed)) {
                    angularSpeeds.add(Math.min(7200.0, speed));
                    packetIntervalsMillis.add(intervalNanos / 1_000_000.0);
                    angularSpeedTimestamps.add(current.timestampNanos());
                }
            }
        }

        double averageStep = stepCount == 0 ? 0.0 : stepSum / stepCount;
        double variance = stepCount == 0 ? 0.0
                : Math.max(0.0, stepSquaredSum / stepCount - averageStep * averageStep);
        double coefficientOfVariation = averageStep < 0.001
                ? 0.0 : Math.sqrt(variance) / averageStep;
        double directionConsistency = stepCount == 0
                ? 0.0 : (double) improvingSteps / stepCount;
        double finalError = angularError(last.yaw(), last.pitch(), targetYaw, targetPitch);

        double averageAngularSpeed = mean(angularSpeeds);
        double maximumAngularSpeed = maximum(angularSpeeds);
        double speedCoefficientOfVariation = coefficientOfVariation(angularSpeeds);
        double meanAbsoluteAngularAcceleration = meanAbsoluteAcceleration(
                angularSpeeds, angularSpeedTimestamps);
        double averagePacketInterval = mean(packetIntervalsMillis);

        return new double[]{
                finiteOrZero(averageStep),                                      // 0
                finiteOrZero(coefficientOfVariation),                            // 1
                finiteOrZero(directionConsistency),                              // 2
                finiteOrZero(totalRotation),                                     // 3
                finiteOrZero(finalError),                                        // 4
                finiteOrZero(startError - finalError),                           // 5
                Math.min(20, samples.size()),                                    // 6
                finiteOrZero(averageAngularSpeed),                               // 7: deg/s
                finiteOrZero(maximumAngularSpeed),                               // 8: deg/s
                finiteOrZero(speedCoefficientOfVariation),                      // 9
                finiteOrZero(meanAbsoluteAngularAcceleration),                  // 10: deg/s^2
                finiteOrZero(averagePacketInterval),                            // 11: ms
                finiteOrZero(clamp(motion.targetAngularSpeed(), 0.0, 7200.0)),   // 12: deg/s
                finiteOrZero(clamp(motion.trackingAlignment(), -1.0, 1.0)),      // 13
                finiteOrZero(clamp(motion.aimErrorChangePerSecond(), -7200.0, 7200.0)), // 14
                motion.available() ? 1.0 : 0.0                                  // 15
        };
    }

    private static double mean(List<Double> values) {
        if (values.isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        for (double value : values) {
            sum += value;
        }
        return sum / values.size();
    }

    private static double maximum(List<Double> values) {
        double maximum = 0.0;
        for (double value : values) {
            maximum = Math.max(maximum, value);
        }
        return maximum;
    }

    private static double coefficientOfVariation(List<Double> values) {
        if (values.size() < 2) {
            return 0.0;
        }
        double average = mean(values);
        if (average < 0.001) {
            return 0.0;
        }
        double squaredDeviation = 0.0;
        for (double value : values) {
            double delta = value - average;
            squaredDeviation += delta * delta;
        }
        return Math.sqrt(squaredDeviation / values.size()) / average;
    }

    private static double meanAbsoluteAcceleration(List<Double> speeds,
                                                   List<Long> timestampsNanos) {
        if (speeds.size() < 2 || speeds.size() != timestampsNanos.size()) {
            return 0.0;
        }
        double sum = 0.0;
        int count = 0;
        for (int i = 1; i < speeds.size(); i++) {
            long elapsedNanos = timestampsNanos.get(i) - timestampsNanos.get(i - 1);
            // Do not infer acceleration across a long network/packet gap.
            if (elapsedNanos <= 0L || elapsedNanos > 250_000_000L) {
                continue;
            }
            double elapsedSeconds = elapsedNanos / 1_000_000_000.0;
            double acceleration = Math.abs(speeds.get(i) - speeds.get(i - 1))
                    / elapsedSeconds;
            if (Double.isFinite(acceleration)) {
                sum += Math.min(100_000.0, acceleration);
                count++;
            }
        }
        return count == 0 ? 0.0 : sum / count;
    }

    static double angularError(float yaw, float pitch, double targetYaw, double targetPitch) {
        double yawError = wrapDegrees(yaw - targetYaw)
                * Math.cos(Math.toRadians(targetPitch));
        return Math.hypot(yawError, pitch - targetPitch);
    }

    static double wrapDegrees(double angle) {
        double wrapped = angle % 360.0;
        if (wrapped >= 180.0) {
            wrapped -= 360.0;
        } else if (wrapped < -180.0) {
            wrapped += 360.0;
        }
        return wrapped;
    }

    private static double finiteOrZero(double value) {
        return Double.isFinite(value) ? value : 0.0;
    }

    private static double clamp(double value, double minimum, double maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static void addSamples(List<RawSample> destination,
                                   List<double[]> samples, boolean cheat) {
        for (double[] sample : samples) {
            if (sample == null || sample.length != FEATURE_COUNT) {
                continue;
            }
            boolean valid = true;
            for (double value : sample) {
                if (!Double.isFinite(value)) {
                    valid = false;
                    break;
                }
            }
            if (valid) {
                // Keep the full persisted vector compatible, but classify only
                // the attacker's rotation/aim behaviour. Target-motion fields
                // change when an opponent stops to eat/drink or is knocked back.
                double[] aimFeatures = new double[CLASSIFICATION_FEATURE_COUNT];
                System.arraycopy(sample, 0, aimFeatures, 0, CLASSIFICATION_FEATURE_COUNT);
                destination.add(new RawSample(aimFeatures, cheat));
            }
        }
    }

    record RotationSample(float yaw, float pitch, long timestampNanos) {
    }

    record TargetMotionFeatures(double targetAngularSpeed,
                                double trackingAlignment,
                                double aimErrorChangePerSecond,
                                boolean available) {
    }

    private record RawSample(double[] features, boolean cheat) {
    }

    private record TrainingPoint(double[] normalizedFeatures, boolean cheat) {
    }

    static Model train(List<double[]> cheatSamples, List<double[]> legitSamples, int neighbors) {
        if (cheatSamples == null || legitSamples == null
                || cheatSamples.isEmpty() || legitSamples.isEmpty()) {
            return null;
        }
        List<RawSample> rawSamples = new ArrayList<>();
        addSamples(rawSamples, cheatSamples, true);
        addSamples(rawSamples, legitSamples, false);
        if (rawSamples.size() < 2) {
            return null;
        }

        double[] means = new double[CLASSIFICATION_FEATURE_COUNT];
        double[] scales = new double[CLASSIFICATION_FEATURE_COUNT];
        for (RawSample sample : rawSamples) {
            for (int i = 0; i < CLASSIFICATION_FEATURE_COUNT; i++) {
                means[i] += sample.features()[i];
            }
        }
        for (int i = 0; i < CLASSIFICATION_FEATURE_COUNT; i++) {
            means[i] /= rawSamples.size();
        }
        for (RawSample sample : rawSamples) {
            for (int i = 0; i < CLASSIFICATION_FEATURE_COUNT; i++) {
                double delta = sample.features()[i] - means[i];
                scales[i] += delta * delta;
            }
        }
        for (int i = 0; i < CLASSIFICATION_FEATURE_COUNT; i++) {
            scales[i] = Math.sqrt(scales[i] / rawSamples.size());
            if (!Double.isFinite(scales[i]) || scales[i] < 0.0001) {
                scales[i] = 1.0;
            }
        }

        List<TrainingPoint> normalized = new ArrayList<>(rawSamples.size());
        for (RawSample sample : rawSamples) {
            double[] values = new double[CLASSIFICATION_FEATURE_COUNT];
            for (int i = 0; i < CLASSIFICATION_FEATURE_COUNT; i++) {
                values[i] = (sample.features()[i] - means[i]) / scales[i];
            }
            normalized.add(new TrainingPoint(values, sample.cheat()));
        }
        return new Model(means, scales, List.copyOf(normalized),
                Math.max(1, Math.min(neighbors, normalized.size())));
    }

    private record Neighbor(double distanceSquared, boolean cheat) {
    }

    static final class Model {
        private final double[] means;
        private final double[] scales;
        private final List<TrainingPoint> samples;
        private final int neighbors;

        private Model(double[] means, double[] scales,
                      List<TrainingPoint> samples, int neighbors) {
            this.means = means;
            this.scales = scales;
            this.samples = samples;
            this.neighbors = neighbors;
        }

        int scoreCheat(double[] features) {
            if (features == null || features.length != FEATURE_COUNT) {
                return 0;
            }
            double[] normalized = new double[CLASSIFICATION_FEATURE_COUNT];
            for (int i = 0; i < CLASSIFICATION_FEATURE_COUNT; i++) {
                if (!Double.isFinite(features[i])) {
                    return 0;
                }
                normalized[i] = (features[i] - means[i]) / scales[i];
            }

            List<Neighbor> nearest = new ArrayList<>(samples.size());
            for (TrainingPoint sample : samples) {
                double distanceSquared = 0.0;
                for (int i = 0; i < CLASSIFICATION_FEATURE_COUNT; i++) {
                    double delta = normalized[i] - sample.normalizedFeatures()[i];
                    distanceSquared += delta * delta;
                }
                nearest.add(new Neighbor(distanceSquared, sample.cheat()));
            }
            nearest.sort(Comparator.comparingDouble(Neighbor::distanceSquared));

            int cheatVotes = 0;
            int used = Math.min(neighbors, nearest.size());
            for (int i = 0; i < used; i++) {
                if (nearest.get(i).cheat()) {
                    cheatVotes++;
                }
            }
            return used == 0 ? 0 : (int) Math.round(100.0 * cheatVotes / used);
        }
    }
}
