package dev.cwguard.checks.invhit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InvHitWindowTrackerTest {
    @Test
    void serverOpenedContainerStaysActiveUntilClosed() {
        InvHitWindowTracker tracker = new InvHitWindowTracker();
        tracker.onServerOpen(7);
        assertTrue(tracker.isOpen());
        assertEquals(7, tracker.activeWindowId());
        tracker.onClientClose(7);
        assertFalse(tracker.isOpen());
        assertEquals(-1, tracker.activeWindowId());
    }

    @Test
    void ownInventoryIsTrackedFromFirstWindowZeroClickUntilClose() {
        InvHitWindowTracker tracker = new InvHitWindowTracker();
        assertFalse(tracker.isOpen());
        tracker.onClientClick(0);
        assertTrue(tracker.isOpen());
        assertEquals(0, tracker.activeWindowId());
        tracker.onClientClose(0);
        assertFalse(tracker.isOpen());
    }

    @Test
    void windowZeroClicksDoNotReplaceAnOpenContainer() {
        InvHitWindowTracker tracker = new InvHitWindowTracker();
        tracker.onServerOpen(3);
        tracker.onClientClick(0);
        assertTrue(tracker.isOpen());
        assertEquals(3, tracker.activeWindowId());
    }

    @Test
    void serverCloseClearsMatchingContainer() {
        InvHitWindowTracker tracker = new InvHitWindowTracker();
        tracker.onServerOpen(4);
        tracker.onServerClose(4);
        assertFalse(tracker.isOpen());
    }
}
