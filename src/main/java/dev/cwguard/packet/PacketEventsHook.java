package dev.cwguard.packet;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Owns registration of CWguard's PacketEvents listener.
 * PacketEvents itself is a hard plugin dependency and is not shaded.
 */
public final class PacketEventsHook {

    private final JavaPlugin plugin;
    private final PacketCheckManager checkManager;

    private PacketListenerCommon registration;

    public PacketEventsHook(JavaPlugin plugin, PacketCheckManager checkManager) {
        this.plugin = plugin;
        this.checkManager = checkManager;
    }

    public void register() {
        if (PacketEvents.getAPI() == null) {
            throw new IllegalStateException(
                    "PacketEvents API is unavailable. Install/enable PacketEvents 2.x."
            );
        }

        registration = PacketEvents.getAPI()
                .getEventManager()
                .registerListener(checkManager, PacketListenerPriority.HIGHEST);

        plugin.getLogger().info("PacketEvents listener registered.");
    }

    public void unregister() {
        if (registration != null && PacketEvents.getAPI() != null) {
            PacketEvents.getAPI().getEventManager().unregisterListener(registration);
            registration = null;
        }
    }
}
