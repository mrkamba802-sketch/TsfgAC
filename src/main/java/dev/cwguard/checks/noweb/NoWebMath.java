package dev.cwguard.checks.noweb;

/**
 * Pure movement-budget calculations for NoWeb.
 */
public final class NoWebMath {
    private static final double VANILLA_SPEED_TO_BLOCKS_PER_TICK = 2.16;
    private static final double NORMAL_WEB_FACTOR = 0.25;
    private static final double WEAVING_WEB_FACTOR = 0.50;
    private static final double SPRINT_MULTIPLIER = 1.30;

    private NoWebMath() {
    }

    public static double maximumHorizontalInWeb(
            double movementSpeedAttribute,
            boolean sprinting,
            boolean weaving,
            boolean jumping,
            double horizontalImpulse,
            double toleranceMultiplier,
            double horizontalAllowance,
            double jumpAllowance
    ) {
        double movementSpeed = finiteNonNegative(movementSpeedAttribute, 0.1);
        double tolerance = finiteNonNegative(toleranceMultiplier, 1.0);
        double allowance = finiteNonNegative(horizontalAllowance, 0.0);
        double jump = finiteNonNegative(jumpAllowance, 0.0);
        double impulse = finiteNonNegative(horizontalImpulse, 0.0);

        double webFactor = weaving ? WEAVING_WEB_FACTOR : NORMAL_WEB_FACTOR;
        double sprintMultiplier = sprinting ? SPRINT_MULTIPLIER : 1.0;
        double movementBudget = movementSpeed
                * VANILLA_SPEED_TO_BLOCKS_PER_TICK
                * sprintMultiplier
                * webFactor
                * tolerance;

        return movementBudget + allowance
                + (jumping ? jump * (weaving ? 2.0 : 1.0) : 0.0)
                + impulse * webFactor;
    }

    public static double maximumVerticalInWeb(
            double baseLimit,
            int jumpBoostAmplifier,
            boolean weaving
    ) {
        double base = finiteNonNegative(baseLimit, 0.0);
        double jumpBoost = jumpBoostAmplifier < 0
                ? 0.0
                : 0.025 * (jumpBoostAmplifier + 1.0);
        return (base + jumpBoost) * (weaving ? 2.0 : 1.0);
    }

    public static double decayedImpulse(
            double initialImpulse,
            double elapsedTicks,
            double decayPerTick
    ) {
        double impulse = finiteNonNegative(initialImpulse, 0.0);
        double ticks = finiteNonNegative(elapsedTicks, 0.0);
        double decay = Math.min(1.0, finiteNonNegative(decayPerTick, 0.0));
        return impulse * Math.pow(decay, ticks);
    }

    private static double finiteNonNegative(double value, double fallback) {
        return Double.isFinite(value) && value >= 0.0 ? value : fallback;
    }
}
