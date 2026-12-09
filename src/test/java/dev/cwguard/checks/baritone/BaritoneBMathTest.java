package dev.cwguard.checks.baritone;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BaritoneBMathTest {
    @Test
    void detectsHighlyRepeatableHorizontalMiningWithStationaryCamera() {
        assertTrue(analyze(horizontalCycles(
                new long[]{150, 151, 149, 150, 151, 149, 150, 151},
                new float[]{0, 0, 0, 0, 0, 0, 0, 0}
        )).suspicious());
    }

    @Test
    void ignoresVerticalMining() {
        List<BaritoneBMath.Cycle> cycles = new ArrayList<>();
        long base = 1_000_000_000L;
        for (int i = 0; i < 8; i++) {
            long start = base + i * 350_000_000L;
            cycles.add(new BaritoneBMath.Cycle(
                    0, 64 - i, 0, 0.0f, 60.0f,
                    start, start + 150_000_000L
            ));
        }
        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void ignoresVariableBreakDurations() {
        assertFalse(analyze(horizontalCycles(
                new long[]{100, 300, 120, 310, 110, 290, 130, 305},
                new float[]{0, 0, 0, 0, 0, 0, 0, 0}
        )).suspicious());
    }

    @Test
    void ignoresRepeatedCameraMovement() {
        assertFalse(analyze(horizontalCycles(
                new long[]{150, 151, 149, 150, 151, 149, 150, 151},
                new float[]{0, 2, 4, 6, 8, 10, 12, 14}
        )).suspicious());
    }

    @Test
    void rejectsDuplicateTargets() {
        List<BaritoneBMath.Cycle> cycles = horizontalCycles(
                new long[]{150, 151, 149, 150, 151, 149, 150, 151},
                new float[]{0, 0, 0, 0, 0, 0, 0, 0}
        );
        BaritoneBMath.Cycle first = cycles.get(0);
        BaritoneBMath.Cycle second = cycles.get(1);
        cycles.set(1, new BaritoneBMath.Cycle(
                first.x(), first.y(), first.z(), second.yaw(), second.pitch(),
                second.startedAtNanos(), second.completedAtNanos()
        ));
        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void requiresEightCompletedTargets() {
        List<BaritoneBMath.Cycle> cycles = horizontalCycles(
                new long[]{150, 151, 149, 150, 151, 149},
                new float[]{0, 0, 0, 0, 0, 0}
        );
        assertFalse(analyze(cycles).suspicious());
    }

    private static List<BaritoneBMath.Cycle> horizontalCycles(
            long[] durationsMillis, float[] yaws
    ) {
        long base = 1_000_000_000L;
        List<BaritoneBMath.Cycle> cycles = new ArrayList<>();
        for (int i = 0; i < durationsMillis.length; i++) {
            long start = base + i * 350_000_000L;
            cycles.add(new BaritoneBMath.Cycle(
                    i, 64, 0, yaws[i], 60.0f,
                    start, start + durationsMillis[i] * 1_000_000L
            ));
        }
        return cycles;
    }

    private static BaritoneBMath.Analysis analyze(List<BaritoneBMath.Cycle> cycles) {
        return BaritoneBMath.analyze(
                cycles, 8, 0.08, 0.15, 0.35, 0.875,
                1_250_000_000L, 1_250_000_000L, 3
        );
    }
}
