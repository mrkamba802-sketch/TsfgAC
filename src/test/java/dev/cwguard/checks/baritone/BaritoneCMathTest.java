package dev.cwguard.checks.baritone;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BaritoneCMathTest {
    private static final UUID WORLD =
            UUID.fromString("00000000-0000-0000-0000-000000000003");

    @Test
    void detectsRegularStraightBreaksOfTheSameMaterial() {
        assertTrue(analyze(straightCycles(
                new long[]{300, 301, 299, 300, 301, 299, 300},
                new float[]{0, 0, 0, 0, 0, 0, 0, 0},
                "STONE"
        )).suspicious());
    }

    @Test
    void detectsVerticalMiningAsAnIndependentRoute() {
        List<BaritoneCMath.Cycle> cycles = new ArrayList<>();
        long base = 1_000_000_000L;
        for (int i = 0; i < 8; i++) {
            cycles.add(new BaritoneCMath.Cycle(
                    WORLD, 0, 64 - i, 0, "STONE",
                    0.0f, 60.0f, base + i * 300_000_000L
            ));
        }
        assertTrue(analyze(cycles).suspicious());
    }

    @Test
    void ignoresIrregularBreakIntervals() {
        assertFalse(analyze(straightCycles(
                new long[]{120, 850, 220, 900, 160, 780, 300},
                new float[]{0, 0, 0, 0, 0, 0, 0, 0},
                "STONE"
        )).suspicious());
    }

    @Test
    void ignoresRepeatedCameraMovement() {
        assertFalse(analyze(straightCycles(
                new long[]{300, 301, 299, 300, 301, 299, 300},
                new float[]{0, 4, 8, 12, 16, 20, 24, 28},
                "STONE"
        )).suspicious());
    }

    @Test
    void ignoresMixedBlockMaterials() {
        List<BaritoneCMath.Cycle> cycles = straightCycles(
                new long[]{300, 301, 299, 300, 301, 299, 300},
                new float[]{0, 0, 0, 0, 0, 0, 0, 0},
                "STONE"
        );
        BaritoneCMath.Cycle last = cycles.get(7);
        cycles.set(7, new BaritoneCMath.Cycle(
                WORLD, last.x(), last.y(), last.z(), "DEEPSLATE",
                last.yaw(), last.pitch(), last.brokenAtNanos()
        ));
        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void ignoresChangingMiningDirection() {
        List<BaritoneCMath.Cycle> cycles = new ArrayList<>();
        long base = 1_000_000_000L;
        int[][] coords = {
                {0, 64, 0}, {1, 64, 0}, {1, 64, 1}, {0, 64, 1},
                {0, 64, 2}, {1, 64, 2}, {1, 64, 3}, {0, 64, 3}
        };
        for (int i = 0; i < coords.length; i++) {
            cycles.add(new BaritoneCMath.Cycle(
                    WORLD, coords[i][0], coords[i][1], coords[i][2],
                    "STONE", 0.0f, 45.0f, base + i * 300_000_000L
            ));
        }
        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void requiresEightConfirmedBlockBreaks() {
        assertFalse(analyze(straightCycles(
                new long[]{300, 301, 299, 300, 301},
                new float[]{0, 0, 0, 0, 0, 0},
                "STONE"
        )).suspicious());
    }

    private static List<BaritoneCMath.Cycle> straightCycles(
            long[] intervals,
            float[] yaws,
            String material
    ) {
        long time = 1_000_000_000L;
        List<BaritoneCMath.Cycle> cycles = new ArrayList<>();
        for (int i = 0; i < intervals.length + 1; i++) {
            if (i > 0) {
                time += intervals[i - 1] * 1_000_000L;
            }
            cycles.add(new BaritoneCMath.Cycle(
                    WORLD, i, 64, 0, material, yaws[i], 20.0f, time
            ));
        }
        return cycles;
    }

    private static BaritoneCMath.Analysis analyze(List<BaritoneCMath.Cycle> cycles) {
        return BaritoneCMath.analyze(
                cycles, 8, 0.12, 0.83, 1.25, 0.875,
                1_000_000_000L, 2
        );
    }
}
