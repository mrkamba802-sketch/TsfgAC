package dev.cwguard.checks.aimai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AimAiAlertFormatTest {
    private static final String FORMAT =
            "&b[CWAC] &8—> &c[AIM-AI] &8| &f{player} &8| {percent}%";

    @Test
    void formatsCompactAlertWithGreenLowScore() {
        String actual = AimAiCheck.formatAlertMessage(FORMAT, "AIM-AI", "Steve", 40, "&a");
        assertEquals("§b[CWAC] §8—> §c[AIM-AI] §8| §fSteve §8| §a40%", actual);
    }

    @Test
    void formatsAlertWithYellowMediumScore() {
        String actual = AimAiCheck.formatAlertMessage(FORMAT, "AIM-AI", "Steve", 76, "&e");
        assertEquals("§b[CWAC] §8—> §c[AIM-AI] §8| §fSteve §8| §e76%", actual);
    }

    @Test
    void formatsAlertWithRedHighScore() {
        String actual = AimAiCheck.formatAlertMessage(FORMAT, "AIM-AI", "Alex", 94, "&c");
        assertEquals("§b[CWAC] §8—> §c[AIM-AI] §8| §fAlex §8| §c94%", actual);
    }

    @Test
    void switchesPercentColorAtFortyAndHighThreshold() {
        assertEquals("&a", AimAiCheck.resolveAlertPercentColor(40, 85, "&a", "&e", "&c"));
        assertEquals("&e", AimAiCheck.resolveAlertPercentColor(41, 85, "&a", "&e", "&c"));
        assertEquals("&c", AimAiCheck.resolveAlertPercentColor(85, 85, "&a", "&e", "&c"));
    }

    @Test
    void clampsSuspicionScoreToPercentageRange() {
        String actual = AimAiCheck.formatAlertMessage(FORMAT, "AIM-AI", "Alex", 145, "&c");
        assertEquals("§b[CWAC] §8—> §c[AIM-AI] §8| §fAlex §8| §c100%", actual);
    }

    @Test
    void usesDefaultFormatForBlankTemplate() {
        String actual = AimAiCheck.formatAlertMessage(" ", "AIM-AI", "Steve", 74, "&e");
        assertEquals("§b[CWAC] §8—> §c[AIM-AI] §8| §fSteve §8| §e74%", actual);
    }
}
