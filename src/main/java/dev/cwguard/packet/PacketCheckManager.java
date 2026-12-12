package dev.cwguard.packet;

import com.github.retrooper.packetevents.event.PacketListener;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import dev.cwguard.checks.PacketCheck;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;

/**
 * Single PacketEvents listener that dispatches incoming packets to checks.
 * Every future check (NoSlow, NoFall, Criticals, NoWeb, BadDig, VoidClip,
 * Motion, etc.) is registered here and consumes PacketEvents packets.
 */
public final class PacketCheckManager implements PacketListener {

    private final JavaPlugin plugin;
    private final List<PacketCheck> checks = new CopyOnWriteArrayList<>();

    public PacketCheckManager(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public void registerCheck(PacketCheck check) {
        checks.add(check);
    }

    public void unregisterCheck(PacketCheck check) {
        checks.remove(check);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        for (PacketCheck check : checks) {
            try {
                check.onPacketReceive(event);
            } catch (RuntimeException exception) {
                plugin.getLogger().log(
                        Level.SEVERE,
                        "Packet check failed: " + check.getClass().getSimpleName(),
                        exception
                );
            }
        }
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        for (PacketCheck check : checks) {
            try {
                check.onPacketSend(event);
            } catch (RuntimeException exception) {
                plugin.getLogger().log(
                        Level.SEVERE,
                        "Packet check failed while observing an outgoing packet: "
                                + check.getClass().getSimpleName(),
                        exception
                );
            }
        }
    }

    public void clear() {
        checks.clear();
    }
}
