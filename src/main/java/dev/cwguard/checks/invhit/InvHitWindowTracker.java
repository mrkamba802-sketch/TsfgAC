package dev.cwguard.checks.invhit;

/**
 * Thread-safe state for server-opened containers and the observable lifetime
 * of the player's own inventory screen. Opening the local inventory itself is
 * not reported to the server; window id 0 becomes observable on first click.
 */
final class InvHitWindowTracker {
    private int containerWindowId = -1;
    private boolean playerInventoryObserved;

    synchronized void onServerOpen(int windowId) {
        if (windowId > 0) {
            containerWindowId = windowId;
            playerInventoryObserved = false;
        }
    }

    synchronized void onServerClose(int windowId) {
        if (containerWindowId == windowId) {
            containerWindowId = -1;
        }
        if (windowId == 0) {
            playerInventoryObserved = false;
        }
    }

    synchronized void onClientClick(int windowId) {
        if (windowId == 0 && containerWindowId <= 0) {
            playerInventoryObserved = true;
        }
    }

    synchronized void onClientClose(int windowId) {
        if (windowId == containerWindowId) {
            containerWindowId = -1;
        }
        if (windowId == 0) {
            playerInventoryObserved = false;
        }
    }

    synchronized boolean isOpen() {
        return containerWindowId > 0 || playerInventoryObserved;
    }

    synchronized int activeWindowId() {
        if (containerWindowId > 0) {
            return containerWindowId;
        }
        return playerInventoryObserved ? 0 : -1;
    }

    synchronized void clear() {
        containerWindowId = -1;
        playerInventoryObserved = false;
    }
}
