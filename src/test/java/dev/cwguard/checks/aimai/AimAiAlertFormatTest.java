package dev.cwguard.checks.aimai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AimAiAlertFormatTest {
    private static final String FORMAT =
            "&c[AIM-AI] &8—> &f{player} &8| {percent} %";

    @Test
    void formatsCompactAlertWithMediumColor() {
        String actual = AimAiCheck.formatAlertMessage(
                FORMAT, "AIM-AI", "Steve", 76, "&e");
        assertEquals("§c[AIM-AI] §8—> §fSteve §8| §e76 %", actual);
    }

    @Test
    void formatsCompactAlertWithHighColor() {
        String actual = AimAiCheck.formatAlertMessage(
                FORMAT, "AIM-AI", "Alex", 94, "&c");
        assertEquals("§c[AIM-AI] §8—> §fAlex §8| §c94 %", actual);
    }

    @Test
    void switchesPercentColorAtConfiguredHighThreshold() {
        assertEquals("&e", AimAiCheck.resolveAlertPercentColor(84, 85, "&e", "&c"));
        assertEquals("&c", AimAiCheck.resolveAlertPercentColor(85, 85, "&e", "&c"));
    }

    @Test
    void clampsSuspicionScoreToPercentageRange() {
        String actual = AimAiCheck.formatAlertMessage(
                FORMAT, "AIM-AI", "Alex", 145, "&c");
        assertEquals("§c[AIM-AI] §8—> §fAlex §8| §c100 %", actual);
    }

    @Test
    void usesDefaultFormatForBlankTemplate() {
        String actual = AimAiCheck.formatAlertMessage(
                " ", "AIM-AI", "Steve", 74, "&e");
        assertEquals("§c[AIM-AI] §8—> §fSteve §8| §e74 %", actual);
    }
}
