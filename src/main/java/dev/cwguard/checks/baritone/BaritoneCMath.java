package dev.cwguard.checks.baritone;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Baritone-C analyses successful Bukkit block-break events rather than
 * relying on a client START/STOP packet pair. It looks for a long, highly
 * repeatable route through one block type with almost no camera adjustment.
 */
final class BaritoneCMath {
    private BaritoneCMath() {
    }

    static Analysis analyze(
            List<Cycle> cycles,
            int requiredBlocks,
            double maximumIntervalCv,
            double minimumStraightPathRatio,
            double maximumCameraDeltaDegrees,
            double minimumStableCameraRatio,
            long maximumAverageIntervalNanos,
            int maximumTargetStep
    ) {
        if (cycles == null || requiredBlocks < 6 || cycles.size() < requiredBlocks) {
            return Analysis.insufficient();
        }

        List<Cycle> window = cycles.subList(cycles.size() - requiredBlocks, cycles.size());
        Set<BlockKey> uniqueBlocks = new HashSet<>();
        List<Double> intervals = new ArrayList<>(requiredBlocks - 1);
        int stableCameraTransitions = 0;
        int straightTransitions = 0;
        Direction previousDirection = null;
        Cycle first = window.get(0);
        if (first == null || first.worldId() == null || first.material() == null
                || first.material().isBlank()) {
            return Analysis.invalid(requiredBlocks - 1);
        }

        long intervalSum = 0L;
        for (int i = 0; i < window.size(); i++) {
            Cycle current = window.get(i);
            if (current == null || current.worldId() == null
                    || !current.worldId().equals(first.worldId())
                    || !first.material().equals(current.material())
                    || !Float.isFinite(current.yaw())
                    || !Float.isFinite(current.pitch())
                    || current.pitch() < -90.0f || current.pitch() > 90.0f
                    || current.brokenAtNanos() <= 0L) {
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
            long interval = current.brokenAtNanos() - previous.brokenAtNanos();
            if (interval <= 0L || interval > maximumAverageIntervalNanos) {
                return Analysis.invalid(requiredBlocks - 1);
            }
            intervals.add((double) interval);
            intervalSum += interval;

            double yawDelta = Math.abs(wrapDegrees(current.yaw() - previous.yaw()));
            double pitchDelta = Math.abs(current.pitch() - previous.pitch());
            if (Math.hypot(yawDelta, pitchDelta) <= maximumCameraDeltaDegrees) {
                stableCameraTransitions++;
            }

            int dx = current.x() - previous.x();
            int dy = current.y() - previous.y();
            int dz = current.z() - previous.z();
            int step = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
            if (step < 1 || step > maximumTargetStep) {
                return Analysis.invalid(requiredBlocks - 1);
            }

            Direction direction = Direction.normalized(dx, dy, dz);
            if (previousDirection != null && previousDirection.equals(direction)) {
                straightTransitions++;
            }
            previousDirection = direction;
        }

        int transitions = requiredBlocks - 1;
        int directionComparisons = Math.max(1, transitions - 1);
        double intervalCv = coefficientOfVariation(intervals);
        double straightRatio = (double) straightTransitions / directionComparisons;
        double stableCameraRatio = (double) stableCameraTransitions / transitions;
        double averageIntervalMillis = intervalSum
                / (double) transitions / 1_000_000.0;

        boolean repeatableTiming = intervalCv <= maximumIntervalCv;
        boolean straightRoute = straightRatio >= minimumStraightPathRatio;
        boolean stableCamera = stableCameraRatio >= minimumStableCameraRatio;
        boolean fastEnough = averageIntervalMillis * 1_000_000.0
                <= maximumAverageIntervalNanos;
        boolean suspicious = repeatableTiming && straightRoute
                && stableCamera && fastEnough;

        return new Analysis(suspicious, requiredBlocks, first.material(),
                intervalCv, straightRatio, stableCameraRatio, averageIntervalMillis);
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
            UUID worldId,
            int x,
            int y,
            int z,
            String material,
            float yaw,
            float pitch,
            long brokenAtNanos
    ) {
    }

    record Analysis(
            boolean suspicious,
            int blocks,
            String material,
            double intervalCv,
            double straightPathRatio,
            double stableCameraRatio,
            double averageIntervalMillis
    ) {
        private static Analysis insufficient() {
            return new Analysis(false, 0, "", Double.POSITIVE_INFINITY,
                    0.0, 0.0, Double.POSITIVE_INFINITY);
        }

        private static Analysis invalid(int transitions) {
            return new Analysis(false, transitions, "", Double.POSITIVE_INFINITY,
                    0.0, 0.0, Double.POSITIVE_INFINITY);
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
