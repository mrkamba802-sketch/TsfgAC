package dev.cwguard.checks.aimc;

import java.util.ArrayList;
import java.util.List;

/**
 * Time-series heuristics for aim patterns.
 *
 * The analysis runs on PacketEvents rotation samples copied before the
 * attack. It measures periodic target-relative error, rapid direction
 * reversals, and motion that starts at near-constant speed with no ramp-up.
 */
final class AimCMath {
    static final int PATTERN_SINUSOIDAL = 1;
    static final int PATTERN_JITTER = 1 << 1;
    static final int PATTERN_NO_ACCELERATION = 1 << 2;

    private AimCMath() {
    }

    static Metrics analyze(
            List<RotationSample> samples,
            double targetYaw,
            double targetPitch
    ) {
        if (samples == null || samples.size() < 5
                || !Double.isFinite(targetYaw) || !Double.isFinite(targetPitch)) {
            return invalidMetrics();
        }

        int count = samples.size();
        double[] yawErrors = new double[count];
        double[] pitchErrors = new double[count];
        double[] axisErrors = new double[count];
        double[] axisSteps = new double[count - 1];
        double[] speeds = new double[count - 1];
        long[] intervals = new long[count - 1];

        RotationSample first = samples.get(0);
        RotationSample last = samples.get(count - 1);
        if (!validSample(first) || !validSample(last)) {
            return invalidMetrics();
        }

        double totalYawVariation = 0.0;
        double totalPitchVariation = 0.0;
        double totalRotation = 0.0;
        double maximumStep = 0.0;

        for (int i = 0; i < count; i++) {
            RotationSample sample = samples.get(i);
            if (!validSample(sample) || (i > 0
                    && sample.timestampNanos() <= samples.get(i - 1).timestampNanos())) {
                return invalidMetrics();
            }

            yawErrors[i] = wrapDegrees(sample.yaw() - targetYaw)
                    * Math.cos(Math.toRadians(targetPitch));
            pitchErrors[i] = sample.pitch() - targetPitch;
        }

        for (int i = 1; i < count; i++) {
            RotationSample previous = samples.get(i - 1);
            RotationSample current = samples.get(i);
            long interval = current.timestampNanos() - previous.timestampNanos();
            if (interval < 2_000_000L || interval > 300_000_000L) {
                return invalidMetrics();
            }

            double yawDelta = wrapDegrees(current.yaw() - previous.yaw());
            double pitchDelta = current.pitch() - previous.pitch();
            double step = Math.hypot(yawDelta, pitchDelta);
            if (!Double.isFinite(step) || step > 45.0) {
                return invalidMetrics();
            }

            axisSteps[i - 1] = Math.abs(yawDelta) >= Math.abs(pitchDelta)
                    ? yawDelta : pitchDelta;
            intervals[i - 1] = interval;
            speeds[i - 1] = step / (interval / 1_000_000_000.0);
            totalYawVariation += Math.abs(yawDelta);
            totalPitchVariation += Math.abs(pitchDelta);
            totalRotation += step;
            maximumStep = Math.max(maximumStep, step);
        }

        boolean useYawAxis = totalYawVariation >= totalPitchVariation;
        for (int i = 0; i < count; i++) {
            axisErrors[i] = useYawAxis ? yawErrors[i] : pitchErrors[i];
        }

        double startError = angularError(first.yaw(), first.pitch(), targetYaw, targetPitch);
        double finalError = angularError(last.yaw(), last.pitch(), targetYaw, targetPitch);
        double improvement = startError - finalError;
        long duration = last.timestampNanos() - first.timestampNanos();

        PeriodicMetrics periodic = analysePeriodicity(axisErrors);
        JitterMetrics jitter = analyseJitter(axisSteps, intervals);
        AccelerationMetrics acceleration = analyseAcceleration(speeds);

        int patternMask = 0;
        if (periodic.detected()) {
            patternMask |= PATTERN_SINUSOIDAL;
        }
        if (jitter.detected()) {
            patternMask |= PATTERN_JITTER;
        }
        if (acceleration.detected()) {
            patternMask |= PATTERN_NO_ACCELERATION;
        }

        return new Metrics(
                count,
                duration,
                totalRotation,
                maximumStep,
                startError,
                finalError,
                improvement,
                patternMask,
                periodic.correlation(),
                periodic.cycles(),
                periodic.zeroCrossings(),
                jitter.reversals(),
                jitter.ratio(),
                acceleration.initialSpeedRatio(),
                acceleration.speedCv()
        );
    }

    private static PeriodicMetrics analysePeriodicity(double[] values) {
        if (values.length < 8) {
            return PeriodicMetrics.none();
        }

        double mean = mean(values);
        double variance = variance(values, mean);
        double deviation = Math.sqrt(variance);
        if (deviation < 0.25) {
            return PeriodicMetrics.none();
        }

        int zeroCrossings = 0;
        int previousSign = 0;
        for (double value : values) {
            int sign = Math.abs(value - mean) < 0.06 ? 0
                    : value > mean ? 1 : -1;
            if (sign != 0 && previousSign != 0 && sign != previousSign) {
                zeroCrossings++;
            }
            if (sign != 0) {
                previousSign = sign;
            }
        }

        double bestCorrelation = Double.NEGATIVE_INFINITY;
        int bestLag = 0;
        int maximumLag = Math.min(10, (values.length - 1) / 2);
        for (int lag = 2; lag <= maximumLag; lag++) {
            double correlation = autocorrelation(values, mean, lag);
            if (correlation > bestCorrelation) {
                bestCorrelation = correlation;
                bestLag = lag;
            }
        }

        double cycles = bestLag == 0 ? 0.0 : (double) (values.length - 1) / bestLag;
        boolean detected = bestCorrelation >= 0.76
                && cycles >= 1.45
                && zeroCrossings >= 3
                && deviation >= 0.35;
        return new PeriodicMetrics(detected, bestCorrelation, cycles, zeroCrossings);
    }

    private static double autocorrelation(double[] values, double mean, int lag) {
        double covariance = 0.0;
        double firstVariance = 0.0;
        double secondVariance = 0.0;
        int pairs = values.length - lag;
        if (pairs < 4) {
            return Double.NEGATIVE_INFINITY;
        }

        for (int i = 0; i < pairs; i++) {
            double first = values[i] - mean;
            double second = values[i + lag] - mean;
            covariance += first * second;
            firstVariance += first * first;
            secondVariance += second * second;
        }
        double denominator = Math.sqrt(firstVariance * secondVariance);
        return denominator <= 1.0E-9
                ? Double.NEGATIVE_INFINITY : covariance / denominator;
    }

    private static JitterMetrics analyseJitter(double[] steps, long[] intervals) {
        if (steps.length < 5) {
            return JitterMetrics.none();
        }

        int meaningfulPairs = 0;
        int reversals = 0;
        for (int i = 1; i < steps.length; i++) {
            double previous = steps[i - 1];
            double current = steps[i];
            if (Math.abs(previous) < 0.12 || Math.abs(current) < 0.12
                    || intervals[i] > 120_000_000L) {
                continue;
            }
            meaningfulPairs++;
            if (Math.signum(previous) != Math.signum(current)) {
                reversals++;
            }
        }

        double ratio = meaningfulPairs == 0
                ? 0.0 : (double) reversals / meaningfulPairs;
        boolean detected = reversals >= 3 && ratio >= 0.48;
        return new JitterMetrics(detected, reversals, ratio);
    }

    private static AccelerationMetrics analyseAcceleration(double[] speeds) {
        if (speeds.length < 5) {
            return AccelerationMetrics.none();
        }

        double initialMean = (speeds[0] + speeds[1]) / 2.0;
        double[] later = new double[speeds.length - 2];
        System.arraycopy(speeds, 2, later, 0, later.length);
        double laterMedian = median(later);
        double overallMean = mean(speeds);
        double speedCv = overallMean <= 0.0
                ? Double.POSITIVE_INFINITY
                : Math.sqrt(variance(speeds, overallMean)) / overallMean;
        double ratio = laterMedian <= 0.0
                ? Double.POSITIVE_INFINITY : initialMean / laterMedian;

        boolean detected = Double.isFinite(ratio)
                && ratio >= 0.82
                && speedCv <= 0.38
                && initialMean >= 25.0;
        return new AccelerationMetrics(detected, ratio, speedCv);
    }

    private static double median(double[] values) {
        double[] sorted = values.clone();
        java.util.Arrays.sort(sorted);
        int middle = sorted.length / 2;
        return sorted.length % 2 == 0
                ? (sorted[middle - 1] + sorted[middle]) / 2.0
                : sorted[middle];
    }

    private static double mean(double[] values) {
        double sum = 0.0;
        for (double value : values) {
            sum += value;
        }
        return sum / values.length;
    }

    private static double variance(double[] values, double mean) {
        double sum = 0.0;
        for (double value : values) {
            double difference = value - mean;
            sum += difference * difference;
        }
        return sum / values.length;
    }

    private static boolean validSample(RotationSample sample) {
        return sample != null
                && Float.isFinite(sample.yaw())
                && Float.isFinite(sample.pitch())
                && sample.pitch() >= -90.0f
                && sample.pitch() <= 90.0f
                && sample.timestampNanos() > 0L;
    }

    static double angularError(float yaw, float pitch, double targetYaw, double targetPitch) {
        double yawError = wrapDegrees(yaw - targetYaw)
                * Math.cos(Math.toRadians(targetPitch));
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
        return new Metrics(0, 0L, 0.0, 0.0,
                Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
                0.0, 0, 0.0, 0.0, 0, 0, 0.0,
                Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
    }

    record RotationSample(float yaw, float pitch, long timestampNanos) {
    }

    record Metrics(
            int sampleCount,
            long durationNanos,
            double totalRotation,
            double maximumStep,
            double startError,
            double finalError,
            double improvement,
            int patternMask,
            double sinusoidalCorrelation,
            double sinusoidalCycles,
            int sinusoidalZeroCrossings,
            int jitterReversals,
            double jitterRatio,
            double initialSpeedRatio,
            double speedCoefficientOfVariation
    ) {
        int patternCount() {
            return Integer.bitCount(patternMask);
        }

        boolean strongSinusoidal() {
            return (patternMask & PATTERN_SINUSOIDAL) != 0
                    && sinusoidalCorrelation >= 0.90
                    && sinusoidalCycles >= 1.8;
        }

        boolean strongJitter() {
            return (patternMask & PATTERN_JITTER) != 0
                    && jitterReversals >= 5
                    && jitterRatio >= 0.65;
        }

        boolean strongNoAcceleration() {
            return (patternMask & PATTERN_NO_ACCELERATION) != 0
                    && initialSpeedRatio >= 0.95
                    && speedCoefficientOfVariation <= 0.18;
        }
    }

    private record PeriodicMetrics(
            boolean detected,
            double correlation,
            double cycles,
            int zeroCrossings
    ) {
        private static PeriodicMetrics none() {
            return new PeriodicMetrics(false, 0.0, 0.0, 0);
        }
    }

    private record JitterMetrics(
            boolean detected,
            int reversals,
            double ratio
    ) {
        private static JitterMetrics none() {
            return new JitterMetrics(false, 0, 0.0);
        }
    }

    private record AccelerationMetrics(
            boolean detected,
            double initialSpeedRatio,
            double speedCv
    ) {
        private static AccelerationMetrics none() {
            return new AccelerationMetrics(false,
                    Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
        }
    }
}
