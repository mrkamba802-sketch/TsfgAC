package dev.cwguard.checks.baritone;

import dev.cwguard.alerts.AlertManager;
import org.bukkit.GameMode;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Baritone-C is an independent, alert-only mining heuristic. It observes
 * successful Bukkit block breaks, so it remains useful when the client does
 * not provide a pairable START_DIGGING packet for every completed block.
 */
public final class BaritoneCCheck implements Listener {
    private static final int MAX_CYCLES = 24;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final int requiredBlocks;
    private final double maximumIntervalCv;
    private final double minimumStraightPathRatio;
    private final double maximumCameraDeltaDegrees;
    private final double minimumStableCameraRatio;
    private final long maximumAverageIntervalNanos;
    private final long evidenceWindowNanos;
    private final long alertCooldownNanos;
    private final int maximumTargetStep;

    // BlockBreakEvent and lifecycle callbacks are handled on the Bukkit thread.
    private final Map<UUID, MiningState> states = new HashMap<>();

    public BaritoneCCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Baritone-C");
        this.requiredBlocks = clamp(config.getInt("required-blocks", 8), 6, 16);
        this.maximumIntervalCv = bounded(
                config, "maximum-break-interval-cv", 0.12, 0.02, 0.50);
        this.minimumStraightPathRatio = bounded(
                config, "minimum-straight-path-ratio", 0.83, 0.60, 1.0);
        this.maximumCameraDeltaDegrees = bounded(
                config, "maximum-camera-delta-degrees", 1.25, 0.10, 8.0);
        this.minimumStableCameraRatio = bounded(
                config, "minimum-stable-camera-ratio", 0.875, 0.60, 1.0);
        this.maximumAverageIntervalNanos = millis(
                config, "maximum-average-break-interval-ms", 1000L);
        this.evidenceWindowNanos = millis(config, "evidence-window-ms", 20_000L);
        this.alertCooldownNanos = millis(config, "alert-cooldown-ms", 8000L);
        this.maximumTargetStep = clamp(config.getInt("maximum-target-step", 2), 1, 8);

        for (Player player : plugin.getServer().getOnlinePlayers()) {
            seedPlayer(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (player.getGameMode() != GameMode.SURVIVAL || player.isDead()) {
            return;
        }

        UUID playerId = player.getUniqueId();
        long now = System.nanoTime();
        MiningState state = states.computeIfAbsent(playerId, ignored -> new MiningState());
        String material = event.getBlock().getType().name();

        if (state.worldId == null
                || !state.worldId.equals(player.getWorld().getUID())
                || !material.equals(state.lastMaterial)) {
            state.cycles.clear();
            state.worldId = player.getWorld().getUID();
        }
        state.lastMaterial = material;

        prune(state, now);
        var location = player.getLocation();
        state.cycles.addLast(new BaritoneCMath.Cycle(
                player.getWorld().getUID(),
                event.getBlock().getX(),
                event.getBlock().getY(),
                event.getBlock().getZ(),
                material,
                location.getYaw(),
                location.getPitch(),
                now
        ));
        while (state.cycles.size() > MAX_CYCLES) {
            state.cycles.removeFirst();
        }

        if (state.cycles.size() < requiredBlocks) {
            return;
        }

        BaritoneCMath.Analysis analysis = BaritoneCMath.analyze(
                new ArrayList<>(state.cycles),
                requiredBlocks,
                maximumIntervalCv,
                minimumStraightPathRatio,
                maximumCameraDeltaDegrees,
                minimumStableCameraRatio,
                maximumAverageIntervalNanos,
                maximumTargetStep
        );
        if (!analysis.suspicious()) {
            return;
        }

        boolean shouldAlert = state.lastAlertNanos == 0L
                || now < state.lastAlertNanos
                || now - state.lastAlertNanos >= alertCooldownNanos;
        state.cycles.clear();
        if (!shouldAlert) {
            return;
        }

        state.lastAlertNanos = now;
        String evidence = "blocks=" + analysis.blocks()
                + " &7| material=&f" + analysis.material()
                + " &7| interval-CV=" + round(analysis.intervalCv())
                + " &7| straight=" + round(analysis.straightPathRatio())
                + " &7| stable-camera=" + round(analysis.stableCameraRatio())
                + " &7| average-break-interval=" + round(analysis.averageIntervalMillis()) + "ms";
        alerts.recordViolation(player, checkName, evidence);
    }

    private void prune(MiningState state, long now) {
        while (!state.cycles.isEmpty()
                && now >= state.cycles.peekFirst().brokenAtNanos()
                && now - state.cycles.peekFirst().brokenAtNanos() > evidenceWindowNanos) {
            state.cycles.removeFirst();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        seedPlayer(event.getPlayer());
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
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        MiningState state = states.computeIfAbsent(
                event.getPlayer().getUniqueId(), ignored -> new MiningState());
        state.cycles.clear();
        state.worldId = event.getPlayer().getWorld().getUID();
        state.lastMaterial = null;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        states.remove(event.getPlayer().getUniqueId());
    }

    private void seedPlayer(Player player) {
        MiningState state = states.computeIfAbsent(
                player.getUniqueId(), ignored -> new MiningState());
        state.cycles.clear();
        state.worldId = player.getWorld().getUID();
        state.lastMaterial = null;
    }

    private void reset(Player player) {
        MiningState state = states.get(player.getUniqueId());
        if (state != null) {
            state.cycles.clear();
            state.worldId = player.getWorld().getUID();
            state.lastMaterial = null;
        }
    }

    public void clear() {
        states.clear();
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
        return Math.round(value * 1000.0) / 1000.0;
    }

    private static final class MiningState {
        private final ArrayDeque<BaritoneCMath.Cycle> cycles = new ArrayDeque<>();
        private UUID worldId;
        private String lastMaterial;
        private long lastAlertNanos;
    }
}
