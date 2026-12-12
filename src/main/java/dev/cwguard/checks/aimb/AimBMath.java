package dev.cwguard.checks.aimb;

import java.util.ArrayList;
import java.util.List;

/**
 * Rotation-path statistics used by Aim-B.
 *
 * The check deliberately combines several weak signals and confirms them
 * against an attack target. Smoothness alone is never treated as proof.
 */
final class AimBMath {

    private AimBMath() {
    }

    static Metrics analyze(List<RotationSample> samples) {
        if (samples == null || samples.size() < 3) {
            long duration = samples == null || samples.size() < 2 ? 0L
                    : samples.get(samples.size() - 1).timestampNanos()
                    - samples.get(0).timestampNanos();
            return new Metrics(0, 0.0, Double.POSITIVE_INFINITY, 0.0, duration);
        }

        List<Double> angularSpeeds = new ArrayList<>();
        double yawPath = 0.0;
        double pitchPath = 0.0;
        double totalRotation = 0.0;

        for (int i = 1; i < samples.size(); i++) {
            RotationSample previous = samples.get(i - 1);
            RotationSample current = samples.get(i);
            long intervalNanos = current.timestampNanos() - previous.timestampNanos();
            if (intervalNanos < 5_000_000L || intervalNanos > 250_000_000L) {
                continue;
            }

            double yawDelta = wrapDegrees(current.yaw() - previous.yaw());
            double pitchDelta = current.pitch() - previous.pitch();
            double magnitude = Math.hypot(yawDelta, pitchDelta);
            if (!Double.isFinite(magnitude) || magnitude < 0.015 || magnitude > 20.0) {
                continue;
            }

            double seconds = intervalNanos / 1_000_000_000.0;
            angularSpeeds.add(magnitude / seconds);
            yawPath += yawDelta;
            pitchPath += pitchDelta;
            totalRotation += magnitude;
        }

        long duration = samples.get(samples.size() - 1).timestampNanos()
                - samples.get(0).timestampNanos();
        if (angularSpeeds.size() < 2) {
            return new Metrics(angularSpeeds.size(), totalRotation,
                    Double.POSITIVE_INFINITY, 0.0, duration);
        }

        double mean = angularSpeeds.stream()
                .mapToDouble(Double::doubleValue)
                .average()
                .orElse(0.0);
        if (mean <= 0.0 || !Double.isFinite(mean)) {
            return new Metrics(angularSpeeds.size(), totalRotation,
                    Double.POSITIVE_INFINITY, 0.0, duration);
        }

        double variance = angularSpeeds.stream()
                .mapToDouble(speed -> {
                    double difference = speed - mean;
                    return difference * difference;
                })
                .average()
                .orElse(Double.POSITIVE_INFINITY);
        double coefficientOfVariation = Math.sqrt(variance) / mean;

        double directionMagnitude = Math.hypot(yawPath, pitchPath);
        double directionConsistency = totalRotation <= 0.0
                ? 0.0
                : Math.min(1.0, directionMagnitude / totalRotation);

        return new Metrics(
                angularSpeeds.size(),
                totalRotation,
                coefficientOfVariation,
                directionConsistency,
                duration
        );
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

    static double angularError(
            float yaw,
            float pitch,
            double targetYaw,
            double targetPitch
    ) {
        double yawError = wrapDegrees(yaw - targetYaw)
                * Math.cos(Math.toRadians(targetPitch));
        double pitchError = pitch - targetPitch;
        return Math.hypot(yawError, pitchError);
    }

    record RotationSample(float yaw, float pitch, long timestampNanos) {
    }

    record Metrics(
            int sampleCount,
            double totalRotation,
            double angularSpeedCoefficientOfVariation,
            double directionConsistency,
            long durationNanos
    ) {
    }
}
