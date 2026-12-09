package dev.cwguard.checks.baritone;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Packet-only statistics for repeated mining routes.
 *
 * The detector requires repeatable cadence and a horizontally dominant
 * spatial / yaw pattern. Vertical shafts and predominantly vertical routes
 * are deliberately excluded because ordinary downward mining is common.
 */
final class BaritoneMiningMath {
    private BaritoneMiningMath() {
    }

    static Analysis analyze(
            List<Cycle> cycles,
            int requiredBlocks,
            double maximumStartIntervalCv,
            double minimumStraightPathRatio,
            double minimumStableYawRatio,
            double minimumQuarterTurnRatio,
            long maximumTransitionDelayNanos,
            long maximumAverageCycleNanos,
            int maximumTargetStep
    ) {
        if (cycles == null || requiredBlocks < 4 || cycles.size() < requiredBlocks) {
            return Analysis.insufficient();
        }

        List<Cycle> window = cycles.subList(cycles.size() - requiredBlocks, cycles.size());
        Set<BlockKey> uniqueBlocks = new HashSet<>();
        List<Double> startIntervals = new ArrayList<>(requiredBlocks - 1);
        int straightTransitions = 0;
        int directionComparisons = 0;
        int stableYawTransitions = 0;
        int quarterTurns = 0;
        int horizontalTransitions = 0;
        int horizontalStepDistance = 0;
        int verticalStepDistance = 0;
        long handoffSum = 0L;
        long cycleIntervalSum = 0L;
        Direction previousDirection = null;

        for (int i = 0; i < window.size(); i++) {
            Cycle current = window.get(i);
            if (current == null || current.worldId() == null
                    || !Float.isFinite(current.yaw())
                    || current.startedAtNanos() <= 0L
                    || current.completedAtNanos() < current.startedAtNanos()) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            if (!uniqueBlocks.add(new BlockKey(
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

            long startInterval = current.startedAtNanos() - previous.startedAtNanos();
            long handoff = current.startedAtNanos() - previous.completedAtNanos();
            if (startInterval <= 0L || handoff < 0L
                    || handoff > maximumTransitionDelayNanos
                    || startInterval > maximumAverageCycleNanos) {
                return Analysis.invalid(requiredBlocks - 1);
            }
            startIntervals.add((double) startInterval);
            cycleIntervalSum += startInterval;
            handoffSum += handoff;

            int dx = current.x() - previous.x();
            int dy = current.y() - previous.y();
            int dz = current.z() - previous.z();
            int horizontalStep = Math.abs(dx) + Math.abs(dz);
            int verticalStep = Math.abs(dy);
            int step = horizontalStep + verticalStep;
            if (step < 1 || step > maximumTargetStep) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            if (horizontalStep > 0) {
                horizontalTransitions++;
            }
            horizontalStepDistance += horizontalStep;
            verticalStepDistance += verticalStep;

            Direction direction = Direction.normalized(dx, dy, dz);
            if (previousDirection != null) {
                directionComparisons++;
                if (previousDirection.equals(direction)) {
                    straightTransitions++;
                }
            }
            previousDirection = direction;

            double yawDelta = Math.abs(wrapDegrees(current.yaw() - previous.yaw()));
            if (yawDelta <= 4.0) {
                stableYawTransitions++;
            }
            if (Math.abs(yawDelta - 90.0) <= 8.0) {
                quarterTurns++;
            }
        }

        int transitions = requiredBlocks - 1;
        double straightRatio = directionComparisons == 0
                ? 0.0 : (double) straightTransitions / directionComparisons;
        double stableYawRatio = (double) stableYawTransitions / transitions;
        double quarterTurnRatio = (double) quarterTurns / transitions;
        double timingCv = coefficientOfVariation(startIntervals);
        double averageCycleMillis = cycleIntervalSum / (double) transitions / 1_000_000.0;
        double averageHandoffMillis = handoffSum / (double) transitions / 1_000_000.0;

        boolean regularCadence = timingCv <= maximumStartIntervalCv;
        boolean fastEnough = averageCycleMillis * 1_000_000.0 <= maximumAverageCycleNanos;
        int minimumHorizontalTransitions = Math.max(2,
                (int) Math.ceil(transitions * 0.67));
        boolean horizontalRoute = horizontalTransitions >= minimumHorizontalTransitions
                && horizontalStepDistance > verticalStepDistance;
        boolean straightRoute = horizontalRoute
                && straightRatio >= minimumStraightPathRatio
                && stableYawRatio >= minimumStableYawRatio;
        boolean repeatedTurnRoute = horizontalRoute
                && quarterTurnRatio >= minimumQuarterTurnRatio;

        boolean suspicious = regularCadence && fastEnough
                && (straightRoute || repeatedTurnRoute);

        return new Analysis(suspicious, transitions, straightRatio, stableYawRatio,
                quarterTurnRatio, timingCv, averageCycleMillis, averageHandoffMillis);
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
            int transitions,
            double straightPathRatio,
            double stableYawRatio,
            double quarterTurnRatio,
            double startIntervalCv,
            double averageCycleMillis,
            double averageHandoffMillis
    ) {
        private static Analysis insufficient() {
            return new Analysis(false, 0, 0.0, 0.0, 0.0,
                    Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
                    Double.POSITIVE_INFINITY);
        }

        private static Analysis invalid(int transitions) {
            return new Analysis(false, transitions, 0.0, 0.0, 0.0,
                    Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
                    Double.POSITIVE_INFINITY);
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
