package dev.cwguard.checks.baritone;

import dev.cwguard.alerts.AlertManager;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageAbortEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Alert-only Baritone/AutoMine heuristic.
 *
 * A sample is recorded only for one uninterrupted block-damage start followed
 * by a successful BlockBreakEvent. Aborts, repeated starts, tool changes,
 * cancelled breaks and world changes discard the current evidence window.
 */
public final class BaritoneMiningCheck implements Listener {
    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final int requiredBlocks;
    private final double angleToleranceDegrees;
    private final double minimumQuarterTurnRatio;
    private final double maximumStartIntervalCv;
    private final int maximumTargetStep;
    private final long maximumTransitionDelayNanos;
    private final long minimumBlockDurationNanos;
    private final long maximumBlockDurationNanos;
    private final long evidenceWindowNanos;
    private final long alertCooldownNanos;

    // All Bukkit mining and player events are processed on the server thread.
    private final Map<UUID, MiningState> states = new HashMap<>();

    public BaritoneMiningCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Baritone / AutoMine");
        this.requiredBlocks = clamp(config.getInt("required-blocks", 7), 5, 12);
        this.angleToleranceDegrees = bounded(
                config, "angle-tolerance-degrees", 3.0, 0.5, 15.0);
        this.minimumQuarterTurnRatio = bounded(
                config, "minimum-quarter-turn-ratio", 0.90, 0.5, 1.0);
        this.maximumStartIntervalCv = bounded(
                config, "maximum-start-interval-cv", 0.08, 0.01, 0.50);
        this.maximumTargetStep = clamp(config.getInt("maximum-target-step", 4), 1, 12);
        this.maximumTransitionDelayNanos = millis(
                config, "maximum-transition-delay-ms", 180L);
        this.minimumBlockDurationNanos = millis(
                config, "minimum-block-duration-ms", 35L);
        this.maximumBlockDurationNanos = millis(
                config, "maximum-block-duration-ms", 8000L);
        this.evidenceWindowNanos = millis(
                config, "evidence-window-ms", 20_000L);
        this.alertCooldownNanos = millis(
                config, "alert-cooldown-ms", 6000L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockDamage(BlockDamageEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        MiningState state = states.computeIfAbsent(playerId, ignored -> new MiningState());

        if (event.isCancelled() || !isEligible(player)
                || event.getInstaBreak()
                || !event.getBlock().getWorld().equals(player.getWorld())) {
            state.resetEvidence();
            return;
        }

        // A second START before the previous block was successfully broken
        // means the mining attempt was restarted or another click intervened.
        // Do not count either sequence as a clean one-click mining cycle.
        if (state.pending != null) {
            state.resetEvidence();
        }

        Location location = player.getLocation();
        state.pending = new PendingBlock(
                event.getBlock().getWorld().getUID(),
                event.getBlock().getX(),
                event.getBlock().getY(),
                event.getBlock().getZ(),
                location.getYaw(),
                System.nanoTime()
        );
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockDamageAbort(BlockDamageAbortEvent event) {
        MiningState state = states.get(event.getPlayer().getUniqueId());
        if (state != null && state.pending != null
                && state.pending.matches(event.getBlock())) {
            state.resetEvidence();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        MiningState state = states.get(playerId);
        if (state == null) {
            return;
        }

        if (event.isCancelled() || !isEligible(player)) {
            state.resetEvidence();
            return;
        }

        PendingBlock pending = state.pending;
        if (pending == null || !pending.matches(event.getBlock())) {
            state.resetEvidence();
            return;
        }

        long completedAt = System.nanoTime();
        long blockDuration = completedAt - pending.startedAtNanos();
        state.pending = null;

        if (blockDuration < minimumBlockDurationNanos
                || blockDuration > maximumBlockDurationNanos) {
            state.resetEvidence();
            return;
        }

        state.cycles.addLast(new BaritoneMiningMath.Cycle(
                pending.worldId(),
                pending.x(),
                pending.y(),
                pending.z(),
                pending.yaw(),
                pending.startedAtNanos(),
                completedAt
        ));

        while (state.cycles.size() > requiredBlocks) {
            state.cycles.removeFirst();
        }
        while (!state.cycles.isEmpty()
                && completedAt - state.cycles.peekFirst().startedAtNanos()
                > evidenceWindowNanos) {
            state.cycles.removeFirst();
        }

        if (state.cycles.size() < requiredBlocks) {
            return;
        }

        BaritoneMiningMath.Analysis analysis = BaritoneMiningMath.analyze(
                new ArrayList<>(state.cycles),
                requiredBlocks,
                angleToleranceDegrees,
                minimumQuarterTurnRatio,
                maximumStartIntervalCv,
                maximumTransitionDelayNanos,
                minimumBlockDurationNanos,
                maximumBlockDurationNanos,
                maximumTargetStep
        );

        if (!analysis.suspicious()) {
            return;
        }

        if (completedAt - state.lastAlertNanos >= alertCooldownNanos
                || state.lastAlertNanos == 0L) {
            String evidence = "blocks=" + requiredBlocks
                    + " &7| 90° turns=" + analysis.quarterTurns()
                    + "/" + analysis.transitions()
                    + " &7| timing-CV="
                    + String.format(java.util.Locale.ROOT, "%.3f",
                    analysis.startIntervalCv())
                    + " &7| handoff="
                    + String.format(java.util.Locale.ROOT, "%.0f",
                    analysis.averageHandoffMillis()) + "ms";
            alerts.recordViolation(player, checkName, evidence);
            state.lastAlertNanos = completedAt;

            if (plugin.getConfig().getBoolean("general.debug", false)) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName + " " + evidence);
            }
        }

        // Require a fresh complete sequence before recording another violation.
        state.cycles.clear();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        reset(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onToolChange(PlayerItemHeldEvent event) {
        reset(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        reset(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTeleport(PlayerTeleportEvent event) {
        reset(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        reset(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        states.remove(event.getPlayer().getUniqueId());
    }

    public void clear() {
        states.clear();
    }

    private boolean isEligible(Player player) {
        return player.isOnline()
                && !player.isDead()
                && player.getGameMode() == GameMode.SURVIVAL
                && !player.isInsideVehicle()
                && !player.isFlying();
    }

    private void reset(Player player) {
        MiningState state = states.get(player.getUniqueId());
        if (state != null) {
            state.resetEvidence();
        }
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
        long value = Math.max(0L, config.getLong(path, fallback));
        return value * 1_000_000L;
    }

    private static final class MiningState {
        private final ArrayDeque<BaritoneMiningMath.Cycle> cycles = new ArrayDeque<>();
        private PendingBlock pending;
        private long lastAlertNanos;

        private void resetEvidence() {
            pending = null;
            cycles.clear();
        }
    }

    private record PendingBlock(
            UUID worldId,
            int x,
            int y,
            int z,
            float yaw,
            long startedAtNanos
    ) {
        private boolean matches(org.bukkit.block.Block block) {
            return block.getWorld().getUID().equals(worldId)
                    && block.getX() == x
                    && block.getY() == y
                    && block.getZ() == z;
        }
    }
}
