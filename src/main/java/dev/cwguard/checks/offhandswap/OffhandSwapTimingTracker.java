package dev.cwguard.checks.offhandswap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Correlates client-bound damage/totem packets with client-originated
 * offhand-swap packets. A single manual swap is never sufficient evidence.
 */
final class OffhandSwapTimingTracker {
    private final int requiredSamples;
    private final double fastDelayMillis;
    private final double maximumStableSpreadMillis;
    private final long maximumCorrelationNanos;
    private final long evidenceWindowNanos;
    private final ArrayDeque<Trigger> triggers = new ArrayDeque<>();
    private final ArrayDeque<SwapSample> samples = new ArrayDeque<>();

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
        this.evidenceWindowNanos = Math.max(
                this.maximumCorrelationNanos, evidenceWindowNanos);
    }

    void markTrigger(long timestampNanos, String reason) {
        if (timestampNanos <= 0L) {
            return;
        }

        // UPDATE_HEALTH can follow the entity-status totem-pop packet. Keep the
        // more accurate totem timestamp rather than counting both as triggers.
        Trigger latest = triggers.peekLast();
        if (latest != null
                && "TOTEM_POP".equals(latest.reason())
                && "HEALTH_DROP".equals(reason)
                && timestampNanos >= latest.timestampNanos()
                && timestampNanos - latest.timestampNanos() <= 250_000_000L) {
            return;
        }

        triggers.addLast(new Trigger(timestampNanos,
                reason == null || reason.isBlank() ? "UNKNOWN" : reason));
        while (triggers.size() > 8) {
            triggers.removeFirst();
        }
    }

    Outcome recordSwap(long timestampNanos, String source) {
        if (timestampNanos <= 0L) {
            return Outcome.notCorrelated();
        }
        prune(timestampNanos);

        Trigger trigger = null;
        Iterator<Trigger> iterator = triggers.descendingIterator();
        while (iterator.hasNext()) {
            Trigger candidate = iterator.next();
            long age = timestampNanos - candidate.timestampNanos();
            if (age >= 0L && age <= maximumCorrelationNanos) {
                trigger = candidate;
                iterator.remove();
                break;
            }
        }
        if (trigger == null) {
            return Outcome.notCorrelated();
        }

        double delayMillis = (timestampNanos - trigger.timestampNanos()) / 1_000_000.0;
        samples.addLast(new SwapSample(
                timestampNanos, delayMillis,
                source == null || source.isBlank() ? "UNKNOWN" : source,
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
            allFast &= sample.delayMillis() <= fastDelayMillis;
        }

        boolean stable = maximum - minimum <= maximumStableSpreadMillis;
        String pattern = allFast ? "FAST" : stable ? "STABLE" : "NONE";
        return new Outcome(true, allFast || stable, pattern, delayMillis,
                trigger.reason(), sampleDescriptions());
    }

    void clear() {
        triggers.clear();
        samples.clear();
    }

    int sampleCount() {
        return samples.size();
    }

    private void prune(long nowNanos) {
        while (!triggers.isEmpty()
                && nowNanos - triggers.peekFirst().timestampNanos() > maximumCorrelationNanos) {
            triggers.removeFirst();
        }
        while (!samples.isEmpty()
                && nowNanos - samples.peekFirst().timestampNanos() > evidenceWindowNanos) {
            samples.removeFirst();
        }
    }

    private List<String> sampleDescriptions() {
        List<String> result = new ArrayList<>(samples.size());
        for (SwapSample sample : samples) {
            result.add(String.format(java.util.Locale.ROOT, "%.1fms:%s",
                    sample.delayMillis(), sample.source()));
        }
        return List.copyOf(result);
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
            String source,
            String triggerReason
    ) {
    }
}
