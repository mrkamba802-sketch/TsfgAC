package dev.cwguard.checks.baritone;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Statistical analysis for uninterrupted, repeated block-mining cycles.
 *
 * Detects both repeatable right-angle mining routes and highly regular
 * straight-line mining. A single turn or fast block break is never sufficient.
 */
final class BaritoneMiningMath {
    private BaritoneMiningMath() {
    }

    static Analysis analyze(
            List<Cycle> cycles,
            int requiredBlocks,
            double angleToleranceDegrees,
            double minimumQuarterTurnRatio,
            double maximumStartIntervalCv,
            long maximumTransitionDelayNanos,
            long minimumBlockDurationNanos,
            long maximumBlockDurationNanos,
            int maximumTargetStep,
            double minimumStraightPathRatio,
            long maximumStraightHandoffNanos
    ) {
        if (cycles == null || requiredBlocks < 3 || cycles.size() < requiredBlocks) {
            return Analysis.insufficient();
        }

        List<Cycle> window = cycles.subList(cycles.size() - requiredBlocks, cycles.size());
        List<Double> startIntervals = new ArrayList<>(requiredBlocks - 1);
        Set<BlockKey> seenBlocks = new HashSet<>();
        int quarterTurns = 0;
        int stableYawTransitions = 0;
        int straightContinuations = 0;
        int directionComparisons = 0;
        Direction previousDirection = null;
        long transitionDelaySum = 0L;

        for (int i = 0; i < window.size(); i++) {
            Cycle current = window.get(i);
            if (current == null || current.worldId() == null
                    || !Float.isFinite(current.yaw())
                    || current.startedAtNanos() <= 0L
                    || current.completedAtNanos() <= current.startedAtNanos()) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            long blockDuration = current.completedAtNanos() - current.startedAtNanos();
            if (blockDuration < minimumBlockDurationNanos
                    || blockDuration > maximumBlockDurationNanos) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            if (!seenBlocks.add(new BlockKey(
                    current.worldId(), current.x(), current.y(), current.z()))) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            if (i == 0) {
                continue;
            }

            Cycle previous = window.get(i - 1);
            if (!previous.worldId().equals(current.worldId())) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            int dx = current.x() - previous.x();
            int dy = current.y() - previous.y();
            int dz = current.z() - previous.z();
            int blockStep = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
            if (blockStep < 1 || blockStep > maximumTargetStep) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            Direction direction = Direction.normalized(dx, dy, dz);
            if (previousDirection != null) {
                directionComparisons++;
                if (previousDirection.equals(direction)) {
                    straightContinuations++;
                }
            }
            previousDirection = direction;

            long handoffDelay = current.startedAtNanos() - previous.completedAtNanos();
            long startInterval = current.startedAtNanos() - previous.startedAtNanos();
            if (handoffDelay < 0L || handoffDelay > maximumTransitionDelayNanos
                    || startInterval <= 0L) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            transitionDelaySum += handoffDelay;
            startIntervals.add((double) startInterval);

            double yawDelta = Math.abs(wrapDegrees(current.yaw() - previous.yaw()));
            if (Math.abs(yawDelta - 90.0) <= angleToleranceDegrees) {
                quarterTurns++;
            }
            if (yawDelta <= angleToleranceDegrees) {
                stableYawTransitions++;
            }
        }

        int transitions = requiredBlocks - 1;
        double quarterTurnRatio = (double) quarterTurns / transitions;
        double straightPathRatio = directionComparisons == 0
                ? 0.0 : (double) straightContinuations / directionComparisons;
        double stableYawRatio = (double) stableYawTransitions / transitions;
        double intervalCv = coefficientOfVariation(startIntervals);
        double averageHandoffNanos = transitionDelaySum / (double) transitions;
        double averageHandoffMillis = averageHandoffNanos / 1_000_000.0;

        boolean regularTiming = intervalCv <= maximumStartIntervalCv;
        boolean repeatedTurnPattern = quarterTurnRatio >= minimumQuarterTurnRatio;
        boolean straightMiningPattern = straightPathRatio >= minimumStraightPathRatio
                && stableYawRatio >= minimumStraightPathRatio
                && averageHandoffNanos <= maximumStraightHandoffNanos;

        boolean suspicious = regularTiming
                && (repeatedTurnPattern || straightMiningPattern);
        return new Analysis(suspicious, quarterTurns, transitions,
                quarterTurnRatio, straightPathRatio, stableYawRatio,
                intervalCv, averageHandoffMillis);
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

    private static double coefficientOfVariation(List<Double> values) {
        if (values == null || values.size() < 2) {
            return 0.0;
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
            double delta = value - mean;
            squaredDeviation += delta * delta;
        }
        double result = Math.sqrt(squaredDeviation / values.size()) / mean;
        return Double.isFinite(result) ? result : Double.POSITIVE_INFINITY;
    }

    record Cycle(
            UUID worldId,
            int x,
            int y,
            int z,
            float yaw,
            long startedAtNanos,
            long completedAtNanos
    ) {
    }

    record Analysis(
            boolean suspicious,
            int quarterTurns,
            int transitions,
            double quarterTurnRatio,
            double straightPathRatio,
            double stableYawRatio,
            double startIntervalCv,
            double averageHandoffMillis
    ) {
        private static Analysis insufficient() {
            return new Analysis(false, 0, 0, 0.0, 0.0, 0.0, 0.0, 0.0);
        }

        private static Analysis invalid(int transitions) {
            return new Analysis(false, 0, Math.max(0, transitions),
                    0.0, 0.0, 0.0,
                    Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
        }
    }

    private record BlockKey(UUID worldId, int x, int y, int z) {
    }

    private record Direction(int x, int y, int z) {
        private static Direction normalized(int x, int y, int z) {
            int divisor = gcd(gcd(Math.abs(x), Math.abs(y)), Math.abs(z));
            if (divisor == 0) {
                divisor = 1;
            }
            return new Direction(x / divisor, y / divisor, z / divisor);
        }

        private static int gcd(int first, int second) {
            int a = Math.abs(first);
            int b = Math.abs(second);
            while (b != 0) {
                int remainder = a % b;
                a = b;
                b = remainder;
            }
            return a;
        }
    }
}
