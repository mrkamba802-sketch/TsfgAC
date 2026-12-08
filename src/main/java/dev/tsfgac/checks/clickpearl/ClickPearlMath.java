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
     * A pearl use is valid only when both the event item and the authoritative
     * server-side item stack agree that the requested hand holds an ender pearl.
     * Main-hand use additionally requires a stable slot and no recent pearl swap.
     */
    public static boolean isAllowedHandUse(
            boolean eventHandHasPearl,
            boolean serverHandHasPearl,
            boolean offhand,
            boolean allowOffhand,
            boolean recentPearlInventoryAction,
            boolean selectedSlotStable
    ) {
        if (!eventHandHasPearl || !serverHandHasPearl) {
            return false;
        }
        if (offhand) {
            return allowOffhand;
        }
        return !recentPearlInventoryAction && selectedSlotStable;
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
