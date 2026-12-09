package dev.cwguard.checks.baritone;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BaritoneMiningMathTest {
    private static final UUID WORLD_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final int REQUIRED_BLOCKS = 7;
    private static final double ANGLE_TOLERANCE = 3.0;
    private static final double MIN_TURN_RATIO = 0.90;
    private static final double MAX_INTERVAL_CV = 0.08;
    private static final long MAX_HANDOFF_NANOS = 180_000_000L;
    private static final long MIN_BLOCK_NANOS = 35_000_000L;
    private static final long MAX_BLOCK_NANOS = 8_000_000_000L;
    private static final int MAX_TARGET_STEP = 4;
    private static final double MIN_STRAIGHT_PATH_RATIO = 0.80;
    private static final long MAX_STRAIGHT_HANDOFF_NANOS = 75_000_000L;

    @Test
    void detectsRepeatedExactQuarterTurnsAndStableMiningIntervals() {
        List<BaritoneMiningMath.Cycle> cycles = cycles(
                new long[]{600, 601, 599, 600, 600, 601, 599},
                new long[]{500, 500, 500, 500, 500, 500, 500},
                90.0f
        );

        assertTrue(analyze(cycles).suspicious());
    }

    @Test
    void detectsFourFastStraightBreaksForQuickBaritoneResponse() {
        List<BaritoneMiningMath.Cycle> cycles = new ArrayList<>();
        long base = 1_000_000_000L;
        for (int i = 0; i < 4; i++) {
            long started = base + i * 300_000_000L;
            long completed = started + 1_000_000L;
            cycles.add(new BaritoneMiningMath.Cycle(
                    WORLD_ID, i, 64, 0, 0.0f, started, completed
            ));
        }

        BaritoneMiningMath.Analysis result = analyze(cycles, 4);
        assertTrue(result.suspicious());
        assertTrue(result.straightPathRatio() >= 0.67);
    }

    @Test
    void doesNotFlagFourStraightBreaksWithHighlyIrregularTiming() {
        List<BaritoneMiningMath.Cycle> cycles = new ArrayList<>();
        long base = 1_000_000_000L;
        long[] intervals = {200L, 900L, 250L};
        for (int i = 0; i < 4; i++) {
            if (i > 0) {
                base += intervals[i - 1] * 1_000_000L;
            }
            cycles.add(new BaritoneMiningMath.Cycle(
                    WORLD_ID, i, 64, 0, 0.0f, base, base + 1_000_000L
            ));
        }

        assertFalse(analyze(cycles, 4).suspicious());
    }

    @Test
    void detectsStableStraightLineMiningWithoutQuarterTurns() {
        List<BaritoneMiningMath.Cycle> cycles = new ArrayList<>();
        long base = 1_000_000_000L;
        for (int i = 0; i < REQUIRED_BLOCKS; i++) {
            long started = base + i * 600_000_000L;
            long completed = started + 550_000_000L;
            cycles.add(new BaritoneMiningMath.Cycle(
                    WORLD_ID, i, 64, 0, 0.0f, started, completed
            ));
        }

        BaritoneMiningMath.Analysis result = analyze(cycles);
        assertTrue(result.suspicious());
        assertTrue(result.straightPathRatio() >= MIN_STRAIGHT_PATH_RATIO);
        assertEquals(0.0, result.quarterTurnRatio());
    }

    @Test
    void ignoresStraightMiningWhenTheTargetHandoffIsNotFast() {
        List<BaritoneMiningMath.Cycle> cycles = new ArrayList<>();
        long base = 1_000_000_000L;
        for (int i = 0; i < REQUIRED_BLOCKS; i++) {
            long started = base + i * 600_000_000L;
            long completed = started + 500_000_000L;
            cycles.add(new BaritoneMiningMath.Cycle(
                    WORLD_ID, i, 64, 0, 0.0f, started, completed
            ));
        }

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void ignoresNormalLookingTurnsThatAreNotRepeatedQuarterTurns() {
        List<BaritoneMiningMath.Cycle> cycles = cycles(
                new long[]{600, 600, 600, 600, 600, 600, 600},
                new long[]{500, 500, 500, 500, 500, 500, 500},
                35.0f
        );

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void ignoresIrregularTimingEvenWhenEveryTurnIsNinetyDegrees() {
        List<BaritoneMiningMath.Cycle> cycles = cycles(
                new long[]{600, 950, 620, 1100, 580, 900, 610},
                new long[]{500, 500, 500, 500, 500, 500, 500},
                90.0f
        );

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void ignoresMiningSequencesWithLongHandoffs() {
        List<BaritoneMiningMath.Cycle> cycles = cycles(
                new long[]{900, 900, 900, 900, 900, 900, 900},
                new long[]{500, 500, 500, 500, 500, 500, 500},
                90.0f
        );

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void requiresTheFullSequenceOfCompletedBlocks() {
        List<BaritoneMiningMath.Cycle> cycles = cycles(
                new long[]{600, 600, 600, 600, 600, 600},
                new long[]{500, 500, 500, 500, 500, 500},
                90.0f
        );

        assertFalse(analyze(cycles).suspicious());
    }

    @Test
    void rejectsRepeatedBlockCoordinates() {
        List<BaritoneMiningMath.Cycle> source = cycles(
                new long[]{600, 600, 600, 600, 600, 600, 600},
                new long[]{500, 500, 500, 500, 500, 500, 500},
                90.0f
        );
        List<BaritoneMiningMath.Cycle> repeated = new ArrayList<>(source);
        BaritoneMiningMath.Cycle second = repeated.get(1);
        BaritoneMiningMath.Cycle first = repeated.get(0);
        repeated.set(1, new BaritoneMiningMath.Cycle(
                second.worldId(), first.x(), first.y(), first.z(),
                second.yaw(), second.startedAtNanos(), second.completedAtNanos()
        ));

        assertFalse(analyze(repeated).suspicious());
    }

    private static BaritoneMiningMath.Analysis analyze(
            List<BaritoneMiningMath.Cycle> cycles
    ) {
        return analyze(cycles, REQUIRED_BLOCKS);
    }

    private static BaritoneMiningMath.Analysis analyze(
            List<BaritoneMiningMath.Cycle> cycles,
            int requiredBlocks
    ) {
        return BaritoneMiningMath.analyze(
                cycles,
                requiredBlocks,
                ANGLE_TOLERANCE,
                MIN_TURN_RATIO,
                MAX_INTERVAL_CV,
                MAX_HANDOFF_NANOS,
                MIN_BLOCK_NANOS,
                MAX_BLOCK_NANOS,
                MAX_TARGET_STEP,
                MIN_STRAIGHT_PATH_RATIO,
                MAX_STRAIGHT_HANDOFF_NANOS
        );
    }

    private static List<BaritoneMiningMath.Cycle> cycles(
            long[] startIntervalsMillis,
            long[] durationsMillis,
            float yawStep
    ) {
        List<BaritoneMiningMath.Cycle> result = new ArrayList<>();
        long started = 1_000_000_000L;
        int x = 0;
        int z = 0;
        int directionX = 1;
        int directionZ = 0;
        int stepsInDirection = 0;
        int directionLength = 1;
        int directionChanges = 0;

        for (int i = 0; i < startIntervalsMillis.length; i++) {
            if (i > 0) {
                started += startIntervalsMillis[i - 1] * 1_000_000L;
                x += directionX;
                z += directionZ;
                stepsInDirection++;
                if (stepsInDirection >= directionLength) {
                    stepsInDirection = 0;
                    int oldX = directionX;
                    directionX = -directionZ;
                    directionZ = oldX;
                    directionChanges++;
                    if (directionChanges % 2 == 0) {
                        directionLength++;
                    }
                }
            }

            long completed = started + durationsMillis[i] * 1_000_000L;
            float yaw = (float) ((i * yawStep) % 360.0);
            result.add(new BaritoneMiningMath.Cycle(
                    WORLD_ID, x, 64, z, yaw, started, completed
            ));
        }
        return result;
    }
}
