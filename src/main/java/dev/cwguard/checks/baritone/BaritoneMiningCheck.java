package dev.cwguard.checks.baritone;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
import org.bukkit.GameMode;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Baritone-A detector driven by incoming PacketEvents packets only.
 *
 * It correlates START/ABORT/STOP digging actions with rotation packets, but
 * does not depend on Bukkit BlockDamageEvent or BlockBreakEvent. ABORT packets
 * discard only their pending target and never erase completed evidence.
 */
public final class BaritoneMiningCheck implements PacketCheck, Listener {
    private static final long DEFAULT_EVIDENCE_WINDOW_NANOS = 20_000_000_000L;
    private static final long FALLBACK_BREAK_DURATION_NANOS = 50_000_000L;
    private static final int MAX_PENDING_STARTS = 8;
    private static final int MAX_CYCLES = 16;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final int requiredBlocks;
    private final double maximumStartIntervalCv;
    private final double minimumStraightPathRatio;
    private final double minimumStableYawRatio;
    private final double minimumQuarterTurnRatio;
    private final int maximumTargetStep;
    private final long maximumTransitionDelayNanos;
    private final long maximumAverageCycleNanos;
    private final long maximumBlockDurationNanos;
    private final long evidenceWindowNanos;
    private final long cancelDurationNanos;
    private final long alertCooldownNanos;

    private final Map<UUID, MiningState> states = new ConcurrentHashMap<>();
    private volatile boolean active = true;

    public BaritoneMiningCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Baritone-A");
        this.requiredBlocks = clamp(config.getInt("required-blocks", 4), 4, 12);
        this.maximumStartIntervalCv = bounded(
                config, "maximum-start-interval-cv", 0.20, 0.03, 0.60);
        this.minimumStraightPathRatio = bounded(
                config, "minimum-straight-path-ratio", 0.67, 0.50, 1.0);
        this.minimumStableYawRatio = bounded(
                config, "minimum-stable-yaw-ratio", 0.67, 0.50, 1.0);
        this.minimumQuarterTurnRatio = bounded(
                config, "minimum-quarter-turn-ratio", 0.67, 0.50, 1.0);
        this.maximumTargetStep = clamp(config.getInt("maximum-target-step", 4), 1, 12);
        this.maximumTransitionDelayNanos = millis(
                config, "maximum-transition-delay-ms", 650L);
        this.maximumAverageCycleNanos = millis(
                config, "maximum-average-cycle-ms", 1200L);
        this.maximumBlockDurationNanos = millis(
                config, "maximum-block-duration-ms", 10_000L);
        this.evidenceWindowNanos = millis(
                config, "evidence-window-ms", 20_000L);
        this.cancelDurationNanos = millis(
                config, "suspicion-cancel-duration-ms", 3000L);
        this.alertCooldownNanos = millis(
                config, "alert-cooldown-ms", 6000L);

        // Seed the initial camera/world state for players already online
        // (for example after /cwguard reload). Stationary clients may not send
        // a rotation update before their first mining packet.
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            seedPlayer(player);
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
        MiningState state = states.computeIfAbsent(playerId, ignored -> new MiningState());

        if (event.getPacketType() == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            synchronized (state) {
                if (now < state.cancelUntilNanos) {
                    event.setCancelled(true);
                }
            }
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            WrapperPlayClientPlayerFlying flying =
                    new WrapperPlayClientPlayerFlying(event);
            if (!flying.hasRotationChanged()) {
                return;
            }

            com.github.retrooper.packetevents.protocol.world.Location location =
                    flying.getLocation();
            if (location == null || !Float.isFinite(location.getYaw())
                    || !Float.isFinite(location.getPitch())
                    || location.getPitch() < -90.0f || location.getPitch() > 90.0f) {
                return;
            }

            synchronized (state) {
                state.lastYaw = location.getYaw();
                state.hasRotation = true;
            }
            return;
        }

        if (event.getPacketType() != PacketType.Play.Client.PLAYER_DIGGING) {
            return;
        }

        WrapperPlayClientPlayerDigging digging =
                new WrapperPlayClientPlayerDigging(event);
        if (digging.getAction() == null || digging.getBlockPosition() == null) {
            return;
        }

        String action = digging.getAction().name();
        var position = digging.getBlockPosition();
        int x = position.getX();
        int y = position.getY();
        int z = position.getZ();

        synchronized (state) {
            if (state.creativeOrSpectator) {
                return;
            }

            if (now < state.cancelUntilNanos
                    && ("START_DIGGING".equals(action)
                    || "FINISHED_DIGGING".equals(action))) {
                event.setCancelled(true);
                return;
            }

            if ("START_DIGGING".equals(action)) {
                state.pending.addLast(new PendingStart(
                        x, y, z, state.hasRotation ? state.lastYaw : 0.0f, now));
                while (state.pending.size() > MAX_PENDING_STARTS) {
                    state.pending.removeFirst();
                }
                return;
            }

            if ("CANCELLED_DIGGING".equals(action)) {
                removePending(state, x, y, z);
                return;
            }

            if (!"FINISHED_DIGGING".equals(action)) {
                return;
            }

            PendingStart start = removePending(state, x, y, z);
            long startedAt;
            float yaw;
            if (start != null) {
                startedAt = start.startedAtNanos();
                yaw = start.yaw();
            } else {
                // Some clients omit START while still sending valid STOP packets.
                // Keep those packets useful by using the previous STOP as a
                // cadence anchor, bounded to a short synthetic mining duration.
                // Use a fixed synthetic duration, but keep the absolute packet
                // cadence intact. Clamping to the prior STOP time would turn every
                // stop-only sequence into an artificial 50ms start interval.
                startedAt = Math.max(1L, now - FALLBACK_BREAK_DURATION_NANOS);
                yaw = state.hasRotation ? state.lastYaw : 0.0f;
            }

            long blockDuration = now - startedAt;
            if (blockDuration < 0L || blockDuration > maximumBlockDurationNanos) {
                return;
            }

            state.lastStopNanos = now;
            state.cycles.addLast(new BaritoneMiningMath.Cycle(
                    state.worldId == null ? new UUID(0L, 0L) : state.worldId,
                    x, y, z, yaw, startedAt, now
            ));
            pruneCycles(state, now);

            if (state.cycles.size() < requiredBlocks) {
                return;
            }

            BaritoneMiningMath.Analysis analysis = BaritoneMiningMath.analyze(
                    new ArrayList<>(state.cycles),
                    requiredBlocks,
                    maximumStartIntervalCv,
                    minimumStraightPathRatio,
                    minimumStableYawRatio,
                    minimumQuarterTurnRatio,
                    maximumTransitionDelayNanos,
                    maximumAverageCycleNanos,
                    maximumTargetStep
            );
            if (!analysis.suspicious()) {
                return;
            }

            // Cancel the STOP packet that completed the suspicious sequence.
            event.setCancelled(true);
            state.cancelUntilNanos = now + cancelDurationNanos;
            state.pending.clear();
            state.cycles.clear();

            boolean shouldAlert = state.lastAlertNanos == 0L
                    || now - state.lastAlertNanos >= alertCooldownNanos;
            if (shouldAlert) {
                state.lastAlertNanos = now;
                String evidence = "blocks=" + requiredBlocks
                        + " &7| straight=" + round(analysis.straightPathRatio())
                        + " &7| stable-yaw=" + round(analysis.stableYawRatio())
                        + " &7| 90-turns=" + round(analysis.quarterTurnRatio())
                        + " &7| cadence-CV=" + round(analysis.startIntervalCv())
                        + " &7| cycle=" + round(analysis.averageCycleMillis()) + "ms"
                        + " &7| handoff=" + round(analysis.averageHandoffMillis()) + "ms";
                report(playerId, evidence);
            }
        }
    }

    private static PendingStart removePending(MiningState state, int x, int y, int z) {
        Iterator<PendingStart> iterator = state.pending.descendingIterator();
        while (iterator.hasNext()) {
            PendingStart candidate = iterator.next();
            if (candidate.matches(x, y, z)) {
                iterator.remove();
                return candidate;
            }
        }
        return null;
    }

    private void pruneCycles(MiningState state, long now) {
        while (!state.cycles.isEmpty()
                && now >= state.cycles.peekFirst().completedAtNanos()
                && now - state.cycles.peekFirst().completedAtNanos() > evidenceWindowNanos) {
            state.cycles.removeFirst();
        }
        while (state.cycles.size() > MAX_CYCLES) {
            state.cycles.removeFirst();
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

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        seedPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        MiningState state = states.computeIfAbsent(
                event.getPlayer().getUniqueId(), ignored -> new MiningState());
        synchronized (state) {
            state.creativeOrSpectator = event.getNewGameMode() != GameMode.SURVIVAL;
            state.worldId = event.getPlayer().getWorld().getUID();
            state.lastYaw = event.getPlayer().getLocation().getYaw();
            state.hasRotation = true;
            resetEvidence(state);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTeleport(PlayerTeleportEvent event) {
        seedPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        seedPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        states.remove(event.getPlayer().getUniqueId());
    }

    public void clear() {
        active = false;
        states.clear();
    }

    private void seedPlayer(Player player) {
        MiningState state = states.computeIfAbsent(
                player.getUniqueId(), ignored -> new MiningState());
        synchronized (state) {
            state.creativeOrSpectator = player.getGameMode() != GameMode.SURVIVAL;
            state.worldId = player.getWorld().getUID();
            state.lastYaw = player.getLocation().getYaw();
            state.hasRotation = true;
            resetEvidence(state);
        }
    }

    private static void resetEvidence(MiningState state) {
        state.pending.clear();
        state.cycles.clear();
        state.lastStopNanos = 0L;
        state.cancelUntilNanos = 0L;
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
        private final ArrayDeque<PendingStart> pending = new ArrayDeque<>();
        private final ArrayDeque<BaritoneMiningMath.Cycle> cycles = new ArrayDeque<>();
        private float lastYaw;
        private boolean hasRotation;
        private boolean creativeOrSpectator;
        private long lastStopNanos;
        private long cancelUntilNanos;
        private long lastAlertNanos;
        private UUID worldId = new UUID(0L, 0L);
    }

    private record PendingStart(
            int x,
            int y,
            int z,
            float yaw,
            long startedAtNanos
    ) {
        private boolean matches(int bx, int by, int bz) {
            return x == bx && y == by && z == bz;
        }
    }
}
