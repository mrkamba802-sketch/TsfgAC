package dev.cwguard.checks.baritone;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BaritoneMiningMathTest {
    private static final UUID WORLD =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Test
    void detectsFourBlocksMinedInARegularStraightLine() {
        List<BaritoneMiningMath.Cycle> cycles = straightCycles(
                new long[]{300, 301, 299}, 250, 0.0f);

        assertTrue(analyze(cycles).suspicious());
    }

    @Test
    void detectsRepeatedRightAngleMiningRoute() {
        long base = 1_000_000_000L;
        int[][] coordinates = {{0, 64, 0}, {1, 64, 0}, {1, 64, 1}, {0, 64, 1}};
        List<BaritoneMiningMath.Cycle> cycles = new ArrayList<>();
        for (int i = 0; i < coordinates.length; i++) {
            long start = base + i * 350_000_000L;
            cycles.add(new BaritoneMiningMath.Cycle(
                    WORLD, coordinates[i][0], coordinates[i][1], coordinates[i][2],
                    i * 90.0f, start, start + 300_000_000L
            ));
        }

        assertTrue(analyze(cycles).suspicious());
    }

    @Test
    void ignoresRegularStraightDownMining() {
        long base = 1_000_000_000L;
        List<BaritoneMiningMath.Cycle> cycles = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            long start = base + i * 350_000_000L;
            cycles.add(new BaritoneMiningMath.Cycle(
                    WORLD, 0, 64 - i, 0, 0.0f,
                    start, start + 250_000_000L
            ));
        }

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void ignoresPredominantlyVerticalMiningWithOneHorizontalOffset() {
        long base = 1_000_000_000L;
        int[][] coordinates = {
                {0, 64, 0}, {0, 63, 0}, {0, 62, 0}, {1, 61, 0}
        };
        List<BaritoneMiningMath.Cycle> cycles = new ArrayList<>();
        for (int i = 0; i < coordinates.length; i++) {
            long start = base + i * 350_000_000L;
            cycles.add(new BaritoneMiningMath.Cycle(
                    WORLD, coordinates[i][0], coordinates[i][1], coordinates[i][2],
                    0.0f, start, start + 250_000_000L
            ));
        }

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void ignoresIrregularStraightMiningCadence() {
        long base = 1_000_000_000L;
        long[] intervals = {180, 950, 240};
        List<BaritoneMiningMath.Cycle> cycles = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            if (i > 0) {
                base += intervals[i - 1] * 1_000_000L;
            }
            cycles.add(new BaritoneMiningMath.Cycle(
                    WORLD, i, 64, 0, 0.0f, base, base + 100_000_000L
            ));
        }

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void ignoresStraightPathWhenCameraKeepsChangingDirection() {
        List<BaritoneMiningMath.Cycle> cycles = straightCycles(
                new long[]{300, 300, 300}, 250, 40.0f);

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void ignoresMiningWithLongTargetHandoffs() {
        long base = 1_000_000_000L;
        List<BaritoneMiningMath.Cycle> cycles = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            long start = base + i * 1_400_000_000L;
            cycles.add(new BaritoneMiningMath.Cycle(
                    WORLD, i, 64, 0, 0.0f, start, start + 250_000_000L
            ));
        }

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void rejectsDuplicateBlockCoordinates() {
        List<BaritoneMiningMath.Cycle> cycles = straightCycles(
                new long[]{300, 300, 300}, 250, 0.0f);
        BaritoneMiningMath.Cycle first = cycles.get(0);
        BaritoneMiningMath.Cycle duplicate = cycles.get(1);
        cycles.set(1, new BaritoneMiningMath.Cycle(
                WORLD, first.x(), first.y(), first.z(), duplicate.yaw(),
                duplicate.startedAtNanos(), duplicate.completedAtNanos()
        ));

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void requiresFourCompletedMiningPackets() {
        List<BaritoneMiningMath.Cycle> cycles = straightCycles(
                new long[]{300, 300}, 250, 0.0f);

        assertFalse(analyze(cycles).suspicious());
    }

    private static List<BaritoneMiningMath.Cycle> straightCycles(
            long[] intervals,
            long durationMillis,
            float yaw
    ) {
        long start = 1_000_000_000L;
        List<BaritoneMiningMath.Cycle> cycles = new ArrayList<>();
        for (int i = 0; i < intervals.length + 1; i++) {
            if (i > 0) {
                start += intervals[i - 1] * 1_000_000L;
            }
            cycles.add(new BaritoneMiningMath.Cycle(
                    WORLD, i, 64, 0, i * yaw,
                    start, start + durationMillis * 1_000_000L
            ));
        }
        return cycles;
    }

    private static BaritoneMiningMath.Analysis analyze(
            List<BaritoneMiningMath.Cycle> cycles
    ) {
        return BaritoneMiningMath.analyze(
                cycles,
                4,
                0.20,
                0.67,
                0.67,
                0.67,
                650_000_000L,
                1_200_000_000L,
                4
        );
    }
}
