package dev.cwguard.checks;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;

/**
 * Contract for all packet-based checks.
 *
 * PacketEvents invokes this method on its packet-processing thread.
 * Implementations must not access Bukkit world/player state here. Parse the
 * packet and enqueue immutable data; consume it later on the server thread.
 */
public interface PacketCheck {

    void onPacketReceive(PacketReceiveEvent event);

    /** Optional handler for server-to-client packets. */
    default void onPacketSend(PacketSendEvent event) {
    }
}
