package dev.cwguard.checks.aimai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AimAiAttackPacketTest {

    @Test
    void cancelsAttackPacketWhileThreeSecondBlockIsActive() {
        long now = 10_000_000_000L;
        long blockedUntil = now + 3_000_000_000L;

        assertTrue(AimAiCheck.shouldCancelAttackPacket(true, blockedUntil, now));
        assertTrue(AimAiCheck.shouldCancelAttackPacket(
                true, blockedUntil, now + 2_999_000_000L));
    }

    @Test
    void allowsAttackPacketAtOrAfterBlockExpiry() {
        long now = 10_000_000_000L;
        long blockedUntil = now + 3_000_000_000L;

        assertFalse(AimAiCheck.shouldCancelAttackPacket(
                true, blockedUntil, blockedUntil));
        assertFalse(AimAiCheck.shouldCancelAttackPacket(
                true, blockedUntil, blockedUntil + 1L));
    }

    @Test
    void doesNotCancelRightClickInteraction() {
        long now = 10_000_000_000L;
        long blockedUntil = now + 3_000_000_000L;

        assertFalse(AimAiCheck.shouldCancelAttackPacket(false, blockedUntil, now));
    }

    @Test
    void doesNotCancelWhenNoBlockIsActive() {
        assertFalse(AimAiCheck.shouldCancelAttackPacket(
                true, null, 10_000_000_000L));
    }
}
