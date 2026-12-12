package dev.cwguard.checks.clickpearl;

/**
 * Time-window policy used by ClickPearl to identify transient pearl selection.
 */
public final class ClickPearlMath {

    private ClickPearlMath() {
    }

    public static boolean isSelectionStable(long heldForNanos, long minimumHeldNanos) {
        return heldForNanos >= 0L && heldForNanos >= Math.max(0L, minimumHeldNanos);
    }

    /**
     * A pearl use is valid when the event stack and authoritative server-side
     * stack both confirm an ender pearl in the hand being used. No artificial
     * slot-switch delay is imposed on legitimate players.
     */
    public static boolean isAllowedHandUse(
            boolean eventHandHasPearl,
            boolean serverHandHasPearl,
            boolean offhand,
            boolean allowOffhand
    ) {
        if (!eventHandHasPearl || !serverHandHasPearl) {
            return false;
        }
        return !offhand || allowOffhand;
    }

    /**
     * Returns true when a new alert may be emitted. A null last timestamp
     * represents the first violation; subsequent attempts are suppressed
     * until the per-player cooldown has elapsed.
     */
    public static boolean isAlertCooldownElapsed(
            long nowNanos,
            Long lastAlertNanos,
            long cooldownNanos
    ) {
        if (lastAlertNanos == null || nowNanos < lastAlertNanos) {
            return true;
        }
        return cooldownNanos <= 0L || nowNanos - lastAlertNanos >= cooldownNanos;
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
