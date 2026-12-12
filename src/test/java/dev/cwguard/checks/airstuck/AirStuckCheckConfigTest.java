package dev.cwguard.checks.airstuck;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AirStuckCheckConfigTest {

    @Test
    void missingOptionalSectionUsesFallbackValue() {
        assertEquals(
                0.01,
                AirStuckCheck.nonNegative(null, "maximum-vertical-delta", 0.01),
                0.0
        );
    }
}
