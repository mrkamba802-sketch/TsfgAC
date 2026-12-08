package dev.cwguard.checks.aimc;

import java.util.List;

/**
 * Metrics for short multi-packet aim corrections.
 * Distinct from Aim-A SNAP (one large packet) and Aim-B (long smooth tracking).
 */
final class AimCMath {
    private AimCMath() {
    }

    static Metrics analyze(List<RotationSample> samples, double targetYaw, double targetPitch) {
        if (samples == null || samples.size() < 2
                || !Double.isFinite(targetYaw) || !Double.isFinite(targetPitch)) {
            return invalidMetrics();
        }

        RotationSample first = samples.get(0);
        RotationSample last = samples.get(samples.size() - 1);
        long duration = last.timestampNanos() - first.timestampNanos();
        if (duration <= 0L) {
            return invalidMetrics();
        }

        double previousError = angularError(first.yaw(), first.pitch(), targetYaw, targetPitch);
        double startError = previousError;
        double totalRotation = 0.0;
        double maximumStep = 0.0;
        int improvingSteps = 0;

        for (int i = 1; i < samples.size(); i++) {
            RotationSample previous = samples.get(i - 1);
            RotationSample current = samples.get(i);
            if (current.timestampNanos() <= previous.timestampNanos()) {
                return invalidMetrics();
            }

            double yawDelta = wrapDegrees(current.yaw() - previous.yaw());
            double pitchDelta = current.pitch() - previous.pitch();
            double step = Math.hypot(yawDelta, pitchDelta);
            double currentError = angularError(current.yaw(), current.pitch(), targetYaw, targetPitch);
            if (!Double.isFinite(step) || !Double.isFinite(currentError)) {
                return invalidMetrics();
            }

            totalRotation += step;
            maximumStep = Math.max(maximumStep, step);
            if (previousError - currentError > 0.02) {
                improvingSteps++;
            }
            previousError = currentError;
        }

        double finalError = previousError;
        double monotonicRatio = (double) improvingSteps / (samples.size() - 1);
        return new Metrics(samples.size(), duration, totalRotation, maximumStep,
                startError, finalError, startError - finalError, monotonicRatio);
    }

    static double angularError(float yaw, float pitch, double targetYaw, double targetPitch) {
        double yawError = wrapDegrees(yaw - targetYaw) * Math.cos(Math.toRadians(targetPitch));
        double pitchError = pitch - targetPitch;
        return Math.hypot(yawError, pitchError);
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

    private static Metrics invalidMetrics() {
        return new Metrics(0, 0L, 0.0, Double.POSITIVE_INFINITY,
                Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, 0.0, 0.0);
    }

    record RotationSample(float yaw, float pitch, long timestampNanos) {
    }

    record Metrics(int sampleCount, long durationNanos, double totalRotation,
                   double maximumStep, double startError, double finalError,
                   double improvement, double monotonicRatio) {
    }
}
