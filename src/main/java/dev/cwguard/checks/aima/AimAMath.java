package dev.cwguard.checks.aima;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Small, allocation-bounded math helpers for Aim-A.
 *
 * GCD fit estimates whether observed mouse rotations share a plausible
 * Minecraft sensitivity quantum. It is an evidence signal, not proof by itself.
 */
final class AimAMath {

    private static final double MIN_MOUSE_STEP = 0.0096;
    private static final double MAX_MOUSE_STEP = 1.2;
    private static final double STEP_KEY_SCALE = 100_000.0;
    private static final double GCD_ABSOLUTE_TOLERANCE = 0.0010;
    private static final double GCD_RELATIVE_TOLERANCE = 0.025;

    private AimAMath() {
    }

    static GcdFit bestGcdFit(List<RotationDelta> rotations) {
        List<Double> values = new ArrayList<>(rotations.size() * 2);
        for (RotationDelta rotation : rotations) {
            addDelta(values, rotation.yaw());
            addDelta(values, rotation.pitch());
        }
        if (values.isEmpty()) {
            return new GcdFit(0.0, 0.0, 0);
        }

        values.sort(Comparator.naturalOrder());
        int sourceCount = Math.min(16, values.size());
        Set<Long> candidateKeys = new HashSet<>();

        // A real mouse quantum is a divisor of observed angle changes.
        // Generate candidates from the smallest deltas to keep this bounded.
        for (int i = 0; i < sourceCount; i++) {
            double value = values.get(i);
            int maximumDivisor = Math.min(
                    512,
                    (int) Math.ceil(value / MIN_MOUSE_STEP)
            );
            for (int divisor = 1; divisor <= maximumDivisor; divisor++) {
                double candidate = value / divisor;
                if (candidate < MIN_MOUSE_STEP || candidate > MAX_MOUSE_STEP) {
                    continue;
                }
                candidateKeys.add(Math.round(candidate * STEP_KEY_SCALE));
            }
        }

        double bestRatio = 0.0;
        double bestStep = 0.0;
        for (long key : candidateKeys) {
            double step = key / STEP_KEY_SCALE;
            if (step < MIN_MOUSE_STEP || step > MAX_MOUSE_STEP) {
                continue;
            }

            double tolerance = Math.max(
                    GCD_ABSOLUTE_TOLERANCE,
                    step * GCD_RELATIVE_TOLERANCE
            );
            int matches = 0;
            for (double value : values) {
                double units = value / step;
                double remainder = Math.abs(units - Math.rint(units)) * step;
                if (remainder <= tolerance) {
                    matches++;
                }
            }

            double ratio = (double) matches / values.size();
            if (ratio > bestRatio || (ratio == bestRatio && step > bestStep)) {
                bestRatio = ratio;
                bestStep = step;
            }
        }

        return new GcdFit(bestStep, bestRatio, values.size());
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

    private static void addDelta(List<Double> values, double delta) {
        double absolute = Math.abs(delta);
        if (Double.isFinite(absolute) && absolute >= 0.001
                && absolute <= 180.0) {
            values.add(absolute);
        }
    }

    record RotationDelta(double yaw, double pitch) {
    }

    record GcdFit(double step, double ratio, int valueCount) {
    }
}
