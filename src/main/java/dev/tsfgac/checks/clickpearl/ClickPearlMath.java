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
}
