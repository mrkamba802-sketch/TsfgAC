package dev.cwguard.checks.offhandswap;

import java.util.Set;

/**
 * Normalizes PacketEvents inventory actions that can mutate the offhand.
 * Kept separate from packet decoding so protocol cases can be unit tested.
 */
final class OffhandSwapPacketClassifier {
    private static final int OFFHAND_SLOT = 45;
    private static final int OFFHAND_SWAP_BUTTON = 40;

    private OffhandSwapPacketClassifier() {
    }

    static boolean isDiggingSwap(String actionName) {
        return "SWAP_ITEM_WITH_OFFHAND".equals(actionName);
    }

    static boolean isCreativeOffhandChange(int slot) {
        return slot == OFFHAND_SLOT;
    }

    static boolean isClickWindowOffhandChange(
            int windowId,
            int clickedSlot,
            int button,
            String clickType,
            Set<Integer> changedSlots
    ) {
        boolean explicitOffhandSwap = "SWAP".equals(clickType)
                && button == OFFHAND_SWAP_BUTTON;
        boolean playerInventoryWindow = windowId == 0;
        boolean directOffhandClick = playerInventoryWindow && clickedSlot == OFFHAND_SLOT;
        boolean changedOffhand = playerInventoryWindow && changedSlots != null
                && changedSlots.contains(OFFHAND_SLOT);
        return explicitOffhandSwap || directOffhandClick || changedOffhand;
    }
}
