package dev.cwguard.checks.noslow;

/**
 * Tick-based timing helpers for food consumption.
 *
 * The interaction event is the earliest reliable server-side indication that
 * a player started using food; the periodic movement sampler is a fallback.
 */
final class NoSlowUseTiming {

    private NoSlowUseTiming() {
    }

    static long startIfAbsent(long startedAtTick, long currentTick) {
        return startedAtTick >= 0L ? startedAtTick : Math.max(0L, currentTick);
    }

    static long elapsedTicks(long startedAtTick, long currentTick) {
        if (startedAtTick < 0L || currentTick < 0L) {
            return -1L;
        }
        return Math.max(0L, currentTick - startedAtTick);
    }

    static boolean completedTooQuickly(
            long startedAtTick,
            long currentTick,
            int minimumTicks
    ) {
        if (minimumTicks <= 0) {
            return false;
        }
        long elapsed = elapsedTicks(startedAtTick, currentTick);
        return elapsed >= 0L && elapsed < minimumTicks;
    }
}
