package dev.cwguard.checks.offhandswap;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OffhandSwapPacketClassifierTest {
    @Test
    void recognizesTheDedicatedSwapItemWithOffhandAction() {
        assertTrue(OffhandSwapPacketClassifier.isDiggingSwap("SWAP_ITEM_WITH_OFFHAND"));
        assertFalse(OffhandSwapPacketClassifier.isDiggingSwap("START_DIGGING"));
    }

    @Test
    void recognizesSwapClickUsingOffhandButtonForty() {
        assertTrue(OffhandSwapPacketClassifier.isClickWindowOffhandChange(
                0, 10, 40, "SWAP", Set.of()));
    }

    @Test
    void recognizesDirectOffhandSlotClickInPlayerInventory() {
        assertTrue(OffhandSwapPacketClassifier.isClickWindowOffhandChange(
                0, 45, 0, "PICKUP", Set.of()));
    }

    @Test
    void recognizesOffhandEntryInChangedSlotMap() {
        assertTrue(OffhandSwapPacketClassifier.isClickWindowOffhandChange(
                0, 10, 0, "PICKUP", Set.of(10, 45)));
    }

    @Test
    void recognizesCreativeInventoryChangeForOffhandSlot() {
        assertTrue(OffhandSwapPacketClassifier.isCreativeOffhandChange(45));
        assertFalse(OffhandSwapPacketClassifier.isCreativeOffhandChange(36));
    }

    @Test
    void ignoresUnrelatedPlayerInventoryClick() {
        assertFalse(OffhandSwapPacketClassifier.isClickWindowOffhandChange(
                0, 10, 0, "PICKUP", Set.of(10, 11)));
    }

    @Test
    void doesNotTreatSlotFortyFiveInAnotherContainerAsPlayerOffhand() {
        assertFalse(OffhandSwapPacketClassifier.isClickWindowOffhandChange(
                2, 45, 0, "PICKUP", Set.of(45)));
    }

    @Test
    void recognizesExplicitOffhandSwapButtonInOtherContainer() {
        assertTrue(OffhandSwapPacketClassifier.isClickWindowOffhandChange(
                2, 10, 40, "SWAP", Set.of()));
    }
}
