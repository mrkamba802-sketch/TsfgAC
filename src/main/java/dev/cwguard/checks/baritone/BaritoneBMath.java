package dev.cwguard.checks.baritone;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Independent Baritone-B heuristic: very repeatable block timing combined
 * with a nearly stationary camera while advancing through a horizontal route.
 *
 * It is deliberately conservative and alert-only. A regular mining rhythm
 * alone is not sufficient evidence.
 */
final class BaritoneBMath {
    private BaritoneBMath() {
    }

    static Analysis analyze(
            List<Cycle> cycles,
            int requiredBlocks,
            double maximumStartIntervalCv,
            double maximumBreakDurationCv,
            double maximumCameraDeltaDegrees,
            double minimumStableCameraRatio,
            long maximumAverageStartIntervalNanos,
            long maximumAverageBreakDurationNanos,
            int maximumTargetStep
    ) {
        if (cycles == null || requiredBlocks < 6 || cycles.size() < requiredBlocks) {
            return Analysis.insufficient();
        }

        List<Cycle> window = cycles.subList(cycles.size() - requiredBlocks, cycles.size());
        Set<BlockKey> unique = new HashSet<>();
        List<Double> startIntervals = new ArrayList<>(requiredBlocks - 1);
        List<Double> breakDurations = new ArrayList<>(requiredBlocks);
        int stableCameraTransitions = 0;
        int horizontalTransitions = 0;
        int horizontalDistance = 0;
        int verticalDistance = 0;
        long startIntervalSum = 0L;
        long breakDurationSum = 0L;

        for (int i = 0; i < window.size(); i++) {
            Cycle current = window.get(i);
            if (current == null
                    || !Float.isFinite(current.yaw())
                    || !Float.isFinite(current.pitch())
                    || current.pitch() < -90.0f || current.pitch() > 90.0f
                    || current.startedAtNanos() <= 0L
                    || current.completedAtNanos() <= current.startedAtNanos()) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            if (!unique.add(new BlockKey(current.x(), current.y(), current.z()))) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            long breakDuration = current.completedAtNanos() - current.startedAtNanos();
            if (breakDuration <= 0L
                    || breakDuration > maximumAverageBreakDurationNanos) {
                return Analysis.invalid(requiredBlocks - 1);
            }
            breakDurations.add((double) breakDuration);
            breakDurationSum += breakDuration;

            if (i == 0) {
                continue;
            }

            Cycle previous = window.get(i - 1);
            long startInterval = current.startedAtNanos() - previous.startedAtNanos();
            if (startInterval <= 0L
                    || startInterval > maximumAverageStartIntervalNanos) {
                return Analysis.invalid(requiredBlocks - 1);
            }
            startIntervals.add((double) startInterval);
            startIntervalSum += startInterval;

            int dx = current.x() - previous.x();
            int dy = current.y() - previous.y();
            int dz = current.z() - previous.z();
            int horizontal = Math.abs(dx) + Math.abs(dz);
            int vertical = Math.abs(dy);
            int step = horizontal + vertical;
            if (step < 1 || step > maximumTargetStep) {
                return Analysis.invalid(requiredBlocks - 1);
            }
            if (horizontal > 0) {
                horizontalTransitions++;
            }
            horizontalDistance += horizontal;
            verticalDistance += vertical;

            double yawDelta = Math.abs(wrapDegrees(current.yaw() - previous.yaw()));
            double pitchDelta = Math.abs(current.pitch() - previous.pitch());
            double angularDelta = Math.hypot(yawDelta, pitchDelta);
            if (angularDelta <= maximumCameraDeltaDegrees) {
                stableCameraTransitions++;
            }
        }

        int transitions = requiredBlocks - 1;
        double startCv = coefficientOfVariation(startIntervals);
        double breakCv = coefficientOfVariation(breakDurations);
        double stableCameraRatio = (double) stableCameraTransitions / transitions;
        double averageStartMillis = startIntervalSum
                / (double) transitions / 1_000_000.0;
        double averageBreakMillis = breakDurationSum
                / (double) requiredBlocks / 1_000_000.0;

        int minimumHorizontalTransitions = Math.max(3,
                (int) Math.ceil(transitions * 0.75));
        boolean horizontalRoute = horizontalTransitions >= minimumHorizontalTransitions
                && horizontalDistance > verticalDistance;
        boolean repeatableTiming = startCv <= maximumStartIntervalCv
                && breakCv <= maximumBreakDurationCv;
        boolean stationaryCamera = stableCameraRatio >= minimumStableCameraRatio;
        boolean fastEnough = averageStartMillis * 1_000_000.0
                <= maximumAverageStartIntervalNanos
                && averageBreakMillis * 1_000_000.0
                <= maximumAverageBreakDurationNanos;

        boolean suspicious = horizontalRoute && repeatableTiming
                && stationaryCamera && fastEnough;
        return new Analysis(suspicious, requiredBlocks, startCv, breakCv,
                stableCameraRatio, averageStartMillis, averageBreakMillis,
                horizontalDistance, verticalDistance);
    }

    private static double coefficientOfVariation(List<Double> values) {
        if (values == null || values.size() < 2) {
            return Double.POSITIVE_INFINITY;
        }
        double mean = 0.0;
        for (double value : values) {
            mean += value;
        }
        mean /= values.size();
        if (mean <= 0.0) {
            return Double.POSITIVE_INFINITY;
        }

        double squaredDeviation = 0.0;
        for (double value : values) {
            double difference = value - mean;
            squaredDeviation += difference * difference;
        }
        double cv = Math.sqrt(squaredDeviation / values.size()) / mean;
        return Double.isFinite(cv) ? cv : Double.POSITIVE_INFINITY;
    }

    private static double wrapDegrees(double angle) {
        double wrapped = angle % 360.0;
        if (wrapped >= 180.0) {
            wrapped -= 360.0;
        } else if (wrapped < -180.0) {
            wrapped += 360.0;
        }
        return wrapped;
    }

    record Cycle(
            int x, int y, int z, float yaw, float pitch,
            long startedAtNanos, long completedAtNanos
    ) {
    }

    record Analysis(
            boolean suspicious,
            int blocks,
            double startIntervalCv,
            double breakDurationCv,
            double stableCameraRatio,
            double averageStartMillis,
            double averageBreakMillis,
            int horizontalDistance,
            int verticalDistance
    ) {
        private static Analysis insufficient() {
            return new Analysis(false, 0, Double.POSITIVE_INFINITY,
                    Double.POSITIVE_INFINITY, 0.0, Double.POSITIVE_INFINITY,
                    Double.POSITIVE_INFINITY, 0, 0);
        }

        private static Analysis invalid(int blocks) {
            return new Analysis(false, blocks, Double.POSITIVE_INFINITY,
                    Double.POSITIVE_INFINITY, 0.0, Double.POSITIVE_INFINITY,
                    Double.POSITIVE_INFINITY, 0, 0);
        }
    }

    private record BlockKey(int x, int y, int z) {
    }
}
