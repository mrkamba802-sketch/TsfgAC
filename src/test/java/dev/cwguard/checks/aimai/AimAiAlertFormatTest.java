package dev.cwguard.checks.aimai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AimAiAlertFormatTest {
    @Test
    void formatsCompactAlertAndTranslatesColors() {
        String actual = AimAiCheck.formatAlertMessage(
                "&c[AI] &f{check} &8| &f{player} &8| &c{percent}%",
                "Aim AI",
                "Steve",
                87
        );

        assertEquals("§c[AI] §fAim AI §8| §fSteve §8| §c87%", actual);
    }

    @Test
    void clampsSuspicionScoreToPercentageRange() {
        String actual = AimAiCheck.formatAlertMessage(
                "[AI] {check} | {player} | {percent}%",
                "Aim AI",
                "Alex",
                145
        );

        assertEquals("[AI] Aim AI | Alex | 100%", actual);
    }

    @Test
    void usesDefaultFormatForBlankTemplate() {
        String actual = AimAiCheck.formatAlertMessage(
                " ",
                "Aim AI",
                "Steve",
                74
        );

        assertEquals("§c[AI] §fAim AI §8| §fSteve §8| §c74%", actual);
    }
}
