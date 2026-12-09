package dev.cwguard.checks.offhandswap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Correlates a recent damage/totem trigger with a confirmed offhand swap.
 * A single quick manual swap never raises a violation: three responses must
 * either all be fast or form a tightly repeatable millisecond pattern.
 */
final class OffhandSwapTimingTracker {
    private final int requiredSamples;
    private final double fastDelayMillis;
    private final double maximumStableSpreadMillis;
    private final long maximumCorrelationNanos;
    private final long evidenceWindowNanos;
    private final ArrayDeque<SwapSample> samples = new ArrayDeque<>();

    private Trigger pendingTrigger;

    OffhandSwapTimingTracker(
            int requiredSamples,
            double fastDelayMillis,
            double maximumStableSpreadMillis,
            long maximumCorrelationNanos,
            long evidenceWindowNanos
    ) {
        this.requiredSamples = Math.max(3, requiredSamples);
        this.fastDelayMillis = Math.max(1.0, fastDelayMillis);
        this.maximumStableSpreadMillis = Math.max(0.1, maximumStableSpreadMillis);
        this.maximumCorrelationNanos = Math.max(1L, maximumCorrelationNanos);
        this.evidenceWindowNanos = Math.max(maximumCorrelationNanos, evidenceWindowNanos);
    }

    void markTrigger(long timestampNanos, String reason) {
        if (timestampNanos <= 0L) {
            return;
        }

        // A totem-pop event is more precise than the damage event that caused it.
        // Do not let a same-tick damage callback replace that totem timestamp.
        if (pendingTrigger != null
                && "TOTEM_POP".equals(pendingTrigger.reason())
                && "HEALTH_DROP".equals(reason)
                && timestampNanos - pendingTrigger.timestampNanos() >= 0L
                && timestampNanos - pendingTrigger.timestampNanos() <= 250_000_000L) {
            return;
        }

        pendingTrigger = new Trigger(timestampNanos,
                reason == null ? "DAMAGE" : reason);
    }

    Outcome recordSwap(long packetTimestampNanos, String itemType, String source) {
        if (pendingTrigger == null) {
            return Outcome.notCorrelated();
        }

        Trigger trigger = pendingTrigger;
        pendingTrigger = null;
        long delayNanos = packetTimestampNanos - trigger.timestampNanos();
        if (delayNanos < 0L || delayNanos > maximumCorrelationNanos) {
            return Outcome.notCorrelated();
        }

        prune(packetTimestampNanos);
        double delayMillis = delayNanos / 1_000_000.0;
        samples.addLast(new SwapSample(
                packetTimestampNanos,
                delayMillis,
                normalizeItem(itemType),
                source == null ? "UNKNOWN" : source,
                trigger.reason()
        ));

        while (samples.size() > requiredSamples) {
            samples.removeFirst();
        }

        if (samples.size() < requiredSamples) {
            return new Outcome(true, false, "COLLECTING", delayMillis,
                    trigger.reason(), sampleDescriptions());
        }

        double minimum = Double.POSITIVE_INFINITY;
        double maximum = Double.NEGATIVE_INFINITY;
        boolean allFast = true;
        for (SwapSample sample : samples) {
            minimum = Math.min(minimum, sample.delayMillis());
            maximum = Math.max(maximum, sample.delayMillis());
            if (sample.delayMillis() > fastDelayMillis) {
                allFast = false;
            }
        }

        boolean stable = maximum - minimum <= maximumStableSpreadMillis;
        String pattern = allFast ? "FAST" : stable ? "STABLE" : "NONE";
        return new Outcome(true, allFast || stable, pattern, delayMillis,
                trigger.reason(), sampleDescriptions());
    }

    void clear() {
        pendingTrigger = null;
        samples.clear();
    }

    int sampleCount() {
        return samples.size();
    }

    private void prune(long nowNanos) {
        while (!samples.isEmpty()
                && nowNanos - samples.peekFirst().timestampNanos() > evidenceWindowNanos) {
            samples.removeFirst();
        }
    }

    private List<String> sampleDescriptions() {
        List<String> result = new ArrayList<>(samples.size());
        for (SwapSample sample : samples) {
            result.add(String.format(java.util.Locale.ROOT, "%.1fms:%s",
                    sample.delayMillis(), sample.itemType()));
        }
        return List.copyOf(result);
    }

    private static String normalizeItem(String itemType) {
        return itemType == null || itemType.isBlank() ? "UNKNOWN" : itemType;
    }

    record Outcome(
            boolean correlated,
            boolean suspicious,
            String pattern,
            double delayMillis,
            String triggerReason,
            List<String> samples
    ) {
        private static Outcome notCorrelated() {
            return new Outcome(false, false, "NONE", 0.0, "", List.of());
        }
    }

    private record Trigger(long timestampNanos, String reason) {
    }

    private record SwapSample(
            long timestampNanos,
            double delayMillis,
            String itemType,
            String source,
            String triggerReason
    ) {
    }
}
