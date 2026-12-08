package dev.cwguard.checks.invhit;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientCloseWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCloseWindow;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenHorseWindow;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenWindow;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cancels melee attack packets while server-opened containers are active and
 * while an own-inventory session is observable through window id 0.
 */
public final class InvHitCheck implements PacketCheck, Listener {
    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final long alertCooldownNanos;
    private final boolean debug;
    private final ConcurrentHashMap<UUID, Session> sessions = new ConcurrentHashMap<>();

    public InvHitCheck(JavaPlugin plugin, ConfigurationSection config, AlertManager alerts) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "InvHit");
        this.alertCooldownNanos = Math.max(0L,
                Math.min(30_000L, config.getLong("alert-cooldown-ms", 1500L))) * 1_000_000L;
        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = debugSection != null && debugSection.getBoolean("enabled", false);
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.OPEN_WINDOW) {
            WrapperPlayServerOpenWindow packet = new WrapperPlayServerOpenWindow(event);
            session(playerId).windows.onServerOpen(packet.getContainerId());
        } else if (type == PacketType.Play.Server.OPEN_HORSE_WINDOW) {
            WrapperPlayServerOpenHorseWindow packet = new WrapperPlayServerOpenHorseWindow(event);
            session(playerId).windows.onServerOpen(packet.getWindowId());
        } else if (type == PacketType.Play.Server.CLOSE_WINDOW) {
            WrapperPlayServerCloseWindow packet = new WrapperPlayServerCloseWindow(event);
            Session session = sessions.get(playerId);
            if (session != null) {
                session.windows.onServerClose(packet.getWindowId());
            }
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Client.CLICK_WINDOW) {
            WrapperPlayClientClickWindow packet = new WrapperPlayClientClickWindow(event);
            session(playerId).windows.onClientClick(packet.getWindowId());
            return;
        }
        if (type == PacketType.Play.Client.CLOSE_WINDOW) {
            WrapperPlayClientCloseWindow packet = new WrapperPlayClientCloseWindow(event);
            Session session = sessions.get(playerId);
            if (session != null) {
                session.windows.onClientClose(packet.getWindowId());
            }
            return;
        }
        if (type != PacketType.Play.Client.INTERACT_ENTITY) {
            return;
        }

        WrapperPlayClientInteractEntity packet = new WrapperPlayClientInteractEntity(event);
        if (packet.getAction() != WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
            return;
        }
        Session session = sessions.get(playerId);
        if (session == null || !session.windows.isOpen()) {
            return;
        }

        int windowId = session.windows.activeWindowId();
        event.setCancelled(true);
        if (session.shouldAlert(System.nanoTime(), alertCooldownNanos)) {
            queueAlert(playerId, windowId);
        }
    }

    private void queueAlert(UUID playerId, int windowId) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            Player player = plugin.getServer().getPlayer(playerId);
            if (player == null || !player.isOnline()) {
                return;
            }
            String window = windowId == 0 ? "player-inventory" : "container-" + windowId;
            alerts.recordViolation(player, checkName,
                    "&7window=&e" + window + " &7action=&ccancelled-attack");
            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName + " window=" + window
                        + " result=attack-cancelled");
            }
        });
    }

    private Session session(UUID playerId) {
        return sessions.computeIfAbsent(playerId, ignored -> new Session());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        sessions.remove(event.getPlayer().getUniqueId());
    }

    public void clear() {
        sessions.clear();
    }

    private static final class Session {
        private final InvHitWindowTracker windows = new InvHitWindowTracker();
        private long lastAlertNanos;

        private synchronized boolean shouldAlert(long now, long cooldownNanos) {
            if (lastAlertNanos != 0L && now - lastAlertNanos < cooldownNanos) {
                return false;
            }
            lastAlertNanos = now;
            return true;
        }
    }
}
