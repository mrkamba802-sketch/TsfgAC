package dev.cwguard.checks.offhandswap;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityStatus;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateHealth;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
import org.bukkit.entity.Player;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OffhandSwap uses PacketEvents on both directions:
 * - outgoing UPDATE_HEALTH / ENTITY_STATUS establish damage and totem triggers;
 * - incoming PLAYER_DIGGING / CLICK_WINDOW identify actual offhand swap actions.
 *
 * It does not depend on the held item, Bukkit inventory events or the player
 * opening a visible inventory screen.
 */
public final class OffhandSwapCheck implements PacketCheck {
    private static final int OFFHAND_CONTAINER_SLOT = 45;
    private static final int TOTEM_ENTITY_STATUS = 35;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final double fastDelayMillis;
    private final double stableSpreadMillis;
    private final int requiredSamples;
    private final long maximumCorrelationNanos;
    private final long evidenceWindowNanos;
    private final long alertCooldownNanos;

    private final Map<UUID, PlayerState> players = new ConcurrentHashMap<>();
    private volatile boolean active = true;

    public OffhandSwapCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "OffhandSwap");
        this.fastDelayMillis = bounded(config, "fast-delay-ms", 80.0, 20.0, 250.0);
        this.stableSpreadMillis = bounded(
                config, "stable-max-spread-ms", 3.0, 0.5, 20.0);
        this.requiredSamples = clamp(config.getInt("required-pattern-samples", 3), 3, 6);
        this.maximumCorrelationNanos = millis(
                config, "maximum-correlation-ms", 1500L);
        this.evidenceWindowNanos = millis(
                config, "evidence-window-ms", 20_000L);
        this.alertCooldownNanos = millis(
                config, "alert-cooldown-ms", 6000L);
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (!active) {
            return;
        }
        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        long now = System.nanoTime();
        PlayerState state = stateFor(playerId, now);

        if (event.getPacketType() == PacketType.Play.Server.ENTITY_STATUS) {
            WrapperPlayServerEntityStatus status =
                    new WrapperPlayServerEntityStatus(event);
            // Status 35 is the clientbound totem-pop event. Compare entity ids:
            // the connection also receives status packets for nearby entities.
            if (status.getStatus() == TOTEM_ENTITY_STATUS
                    && status.getEntityId() == event.getUser().getEntityId()) {
                synchronized (state) {
                    state.tracker.markTrigger(now, "TOTEM_POP");
                }
            }
            return;
        }

        if (event.getPacketType() == PacketType.Play.Server.UPDATE_HEALTH) {
            WrapperPlayServerUpdateHealth health =
                    new WrapperPlayServerUpdateHealth(event);
            float currentHealth = health.getHealth();
            if (!Float.isFinite(currentHealth) || currentHealth < 0.0f) {
                return;
            }

            synchronized (state) {
                if (state.hasHealth
                        && currentHealth < state.lastHealth - 0.05f) {
                    state.tracker.markTrigger(now, "HEALTH_DROP");
                }
                state.lastHealth = currentHealth;
                state.hasHealth = true;
            }
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!active) {
            return;
        }
        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        long now = System.nanoTime();
        PlayerState state = stateFor(playerId, now);

        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            WrapperPlayClientHeldItemChange held =
                    new WrapperPlayClientHeldItemChange(event);
            synchronized (state) {
                state.lastHeldSlot = held.getSlot();
                state.lastHeldChangeNanos = now;
            }
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING) {
            WrapperPlayClientPlayerDigging digging =
                    new WrapperPlayClientPlayerDigging(event);
            if (digging.getAction() != null
                    && "SWAP_ITEM_WITH_OFFHAND".equals(digging.getAction().name())) {
                processSwap(playerId, state, now,
                        "PLAYER_DIGGING/SWAP_ITEM_WITH_OFFHAND", event);
            }
            return;
        }

        if (event.getPacketType() != PacketType.Play.Client.CLICK_WINDOW) {
            return;
        }

        WrapperPlayClientClickWindow click =
                new WrapperPlayClientClickWindow(event);
        if (!isOffhandSwap(click)) {
            return;
        }

        String source = "CLICK_WINDOW("
                + click.getWindowClickType().name()
                + ",window=" + click.getWindowId()
                + ",slot=" + click.getSlot()
                + ",button=" + click.getButton()
                + ")";

        synchronized (state) {
            if (state.lastHeldChangeNanos > 0L
                    && now >= state.lastHeldChangeNanos
                    && now - state.lastHeldChangeNanos <= 300_000_000L) {
                source += "+HELD_ITEM_CHANGE(" + state.lastHeldSlot + ")";
            }
        }
        processSwap(playerId, state, now, source, event);
    }

    private boolean isOffhandSwap(WrapperPlayClientClickWindow click) {
        boolean inventoryOffhandHotkey = "SWAP".equals(
                click.getWindowClickType().name()) && click.getButton() == 40;

        // Container slot 45 is the offhand slot in the player's inventory.
        // A non-zero container window has a different slot layout.
        boolean playerInventoryWindow = click.getWindowId() == 0;
        boolean directOffhandSlot = playerInventoryWindow
                && click.getSlot() == OFFHAND_CONTAINER_SLOT;
        boolean changedOffhandSlot = playerInventoryWindow && click.getSlots()
                .map(slots -> slots.containsKey(OFFHAND_CONTAINER_SLOT))
                .orElse(false);

        return inventoryOffhandHotkey || directOffhandSlot || changedOffhandSlot;
    }

    private void processSwap(
            UUID playerId,
            PlayerState state,
            long timestampNanos,
            String source,
            PacketReceiveEvent event
    ) {
        OffhandSwapTimingTracker.Outcome outcome;
        boolean shouldAlert = false;
        synchronized (state) {
            outcome = state.tracker.recordSwap(timestampNanos, source);
            if (!outcome.correlated() || !outcome.suspicious()) {
                return;
            }

            // This is the packet that completes the suspicious repeated pattern.
            // Cancel before the server processes its inventory mutation.
            event.setCancelled(true);

            if (state.lastAlertNanos == 0L
                    || timestampNanos - state.lastAlertNanos >= alertCooldownNanos) {
                state.lastAlertNanos = timestampNanos;
                shouldAlert = true;
            }
        }

        if (shouldAlert) {
            String evidence = "pattern=" + outcome.pattern()
                    + " &7| trigger=" + outcome.triggerReason()
                    + " &7| delay=" + round(outcome.delayMillis()) + "ms"
                    + " &7| samples=[" + String.join(", ", outcome.samples()) + "]"
                    + " &7| source=" + source;
            report(playerId, evidence);
        }
    }

    private void report(UUID playerId, String evidence) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            Player player = plugin.getServer().getPlayer(playerId);
            if (player != null && player.isOnline()) {
                alerts.recordViolation(player, checkName, evidence);
            }
        });
    }

    private PlayerState stateFor(UUID playerId, long now) {
        if (players.size() > 1024) {
            players.entrySet().removeIf(entry ->
                    now - entry.getValue().lastSeenNanos > 180_000_000_000L);
        }
        PlayerState state = players.computeIfAbsent(playerId,
                ignored -> new PlayerState(requiredSamples, fastDelayMillis,
                        stableSpreadMillis, maximumCorrelationNanos, evidenceWindowNanos));
        state.lastSeenNanos = now;
        return state;
    }

    public void clear() {
        active = false;
        players.clear();
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static double bounded(
            ConfigurationSection config,
            String path,
            double fallback,
            double minimum,
            double maximum
    ) {
        double value = config.getDouble(path, fallback);
        return Double.isFinite(value)
                ? Math.max(minimum, Math.min(maximum, value))
                : fallback;
    }

    private static long millis(ConfigurationSection config, String path, long fallback) {
        return Math.max(0L, config.getLong(path, fallback)) * 1_000_000L;
    }

    private static double round(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static final class PlayerState {
        private final OffhandSwapTimingTracker tracker;
        private volatile long lastSeenNanos;
        private boolean hasHealth;
        private float lastHealth;
        private int lastHeldSlot = -1;
        private long lastHeldChangeNanos;
        private long lastAlertNanos;

        private PlayerState(
                int requiredSamples,
                double fastDelayMillis,
                double stableSpreadMillis,
                long maximumCorrelationNanos,
                long evidenceWindowNanos
        ) {
            this.tracker = new OffhandSwapTimingTracker(
                    requiredSamples,
                    fastDelayMillis,
                    stableSpreadMillis,
                    maximumCorrelationNanos,
                    evidenceWindowNanos
            );
        }
    }
}
