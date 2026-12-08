package dev.tsfgac.checks.clickpearl;

/**
 * Time-window policy used by ClickPearl to identify transient hand selection.
 */
public final class ClickPearlMath {

    private ClickPearlMath() {
    }

    public static boolean isSelectionStable(long heldForNanos, long minimumHeldNanos) {
        return heldForNanos >= 0L && heldForNanos >= Math.max(0L, minimumHeldNanos);
    }

    /**
     * Checks whether a packet action happened inside a monotonic time window.
     * A zero timestamp means no such action has been observed.
     */
    public static boolean isRecent(long nowNanos, long actionNanos, long windowNanos) {
        return actionNanos > 0L
                && nowNanos >= actionNanos
                && windowNanos >= 0L
                && nowNanos - actionNanos <= windowNanos;
    }
}
