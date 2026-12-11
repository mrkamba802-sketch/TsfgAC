package dev.cwguard.checks.scaffold;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Requires a consecutive series of suspicious placements within a bounded
 * time window. A normal placement breaks the sequence instead of adding VL.
 */
final class ScaffoldEvidenceTracker {
    private final Deque<Long> candidates = new ArrayDeque<>();

    boolean observe(boolean candidate, long nowNanos, int requiredCandidates, long windowNanos) {
        if (!candidate || nowNanos <= 0L || requiredCandidates < 2 || windowNanos <= 0L) {
            reset();
            return false;
        }
        if (!candidates.isEmpty() && nowNanos < candidates.peekLast()) {
            reset();
        }
        candidates.addLast(nowNanos);
        pruneExpired(nowNanos, windowNanos);
        return candidates.size() >= requiredCandidates;
    }

    void prune(long nowNanos, long windowNanos) {
        if (nowNanos <= 0L || windowNanos <= 0L) {
            reset();
            return;
        }
        pruneExpired(nowNanos, windowNanos);
    }

    int size() {
        return candidates.size();
    }

    void reset() {
        candidates.clear();
    }

    private void pruneExpired(long nowNanos, long windowNanos) {
        while (!candidates.isEmpty()
                && nowNanos - candidates.peekFirst() > windowNanos) {
            candidates.removeFirst();
        }
    }
}
