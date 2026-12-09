package dev.cwguard.checks.baritone;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PacketEvents-based Baritone/AutoMine mining-pattern heuristic.
 *
 * START_DIGGING, FINISHED_DIGGING and CANCELLED_DIGGING are captured directly
 * from the client connection. A Bukkit BlockBreakEvent is used only as the
 * server-authoritative confirmation that the requested block really broke.
 */
public final class BaritoneMiningCheck implements PacketCheck, Listener {
    private static final long MAX_UNCONFIRMED_BREAK_NANOS = 1_500_000_000L;
    private static final int MAX_PENDING_BREAKS = 4;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final int requiredBlocks;
    private final double angleToleranceDegrees;
    private final double minimumQuarterTurnRatio;
    private final double maximumStartIntervalCv;
    private final double minimumStraightPathRatio;
    private final int maximumTargetStep;
    private final long maximumTransitionDelayNanos;
    private final long maximumStraightHandoffNanos;
    private final long suspicionCancelDurationNanos;
    private final long minimumBlockDurationNanos;
    private final long maximumBlockDurationNanos;
    private final long evidenceWindowNanos;
    private final long alertCooldownNanos;

    // Packet callbacks run off-thread; Bukkit block-break/lifecycle callbacks
    // run on the server thread. Every access to a player state is synchronized.
    private final Map<UUID, MiningState> states = new ConcurrentHashMap<>();
    private volatile boolean active = true;

    public BaritoneMiningCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Baritone / AutoMine");
        this.requiredBlocks = clamp(config.getInt("required-blocks", 4), 3, 12);
        this.angleToleranceDegrees = bounded(
                config, "angle-tolerance-degrees", 3.0, 0.5, 15.0);
        this.minimumQuarterTurnRatio = bounded(
                config, "minimum-quarter-turn-ratio", 0.90, 0.5, 1.0);
        this.maximumStartIntervalCv = bounded(
                config, "maximum-start-interval-cv", 0.14, 0.01, 0.50);
        this.minimumStraightPathRatio = bounded(
                config, "minimum-straight-path-ratio", 0.67, 0.50, 1.0);
        this.maximumTargetStep = clamp(config.getInt("maximum-target-step", 4), 1, 12);
        this.maximumTransitionDelayNanos = millis(
                config, "maximum-transition-delay-ms", 600L);
        this.maximumStraightHandoffNanos = millis(
                config, "maximum-straight-handoff-average-ms", 400L);
        this.suspicionCancelDurationNanos = millis(
                config, "suspicion-cancel-duration-ms", 3000L);
        this.minimumBlockDurationNanos = millis(
                config, "minimum-block-duration-ms", 0L);
        this.maximumBlockDurationNanos = millis(
                config, "maximum-block-duration-ms", 8000L);
        this.evidenceWindowNanos = millis(
                config, "evidence-window-ms", 20_000L);
        this.alertCooldownNanos = millis(
                config, "alert-cooldown-ms", 6000L);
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
        if (digging.getBlockPosition() == null || digging.getAction() == null) {
            return;
        }

        var position = digging.getBlockPosition();
        int x = position.getX();
        int y = position.getY();
        int z = position.getZ();
        String action = digging.getAction().name();

        synchronized (state) {
            // Once a sequence is confirmed suspicious, stop subsequent mining
            // packets before the server can advance another block break.
            if (now < state.cancelUntilNanos
                    && ("START_DIGGING".equals(action)
                    || "FINISHED_DIGGING".equals(action))) {
                event.setCancelled(true);
                state.pending = null;
                return;
            }

            if ("START_DIGGING".equals(action)) {
                // Keep completed evidence when Baritone aborts one target and
                // immediately starts another. An abort is not a reason to
                // forget the already confirmed blocks.
                if (state.pending != null && !state.pending.matches(x, y, z)) {
                    state.pending = null;
                }
                state.pending = new PendingBlock(
                        x, y, z, state.hasRotation ? state.lastYaw : 0.0f, now
                );
            } else if ("CANCELLED_DIGGING".equals(action)) {
                if (state.pending != null && state.pending.matches(x, y, z)) {
                    state.pending = null;
                }
            } else if ("FINISHED_DIGGING".equals(action)) {
                PendingBlock pending = state.pending;
                if (pending == null || !pending.matches(x, y, z)) {
                    // Some clients/plugins produce a valid server break without
                    // a matching START packet. BlockDamageEvent/BlockBreakEvent
                    // provide the fallback confirmation on the Bukkit thread.
                    return;
                }

                long duration = now - pending.startedAtNanos();
                state.pending = null;
                if (duration < minimumBlockDurationNanos
                        || duration > maximumBlockDurationNanos) {
                    return;
                }

                state.completedPackets.addLast(new CompletedPacket(
                        pending.x(), pending.y(), pending.z(),
                        pending.yaw(), pending.startedAtNanos(), now
                ));
                while (state.completedPackets.size() > MAX_PENDING_BREAKS) {
                    state.completedPackets.removeFirst();
                }
            }
        }
    }

    /**
     * Server-side fallback for mining starts. Bukkit sees a real block-damage
     * attempt even when a client packet sequence cannot be paired reliably.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockDamage(BlockDamageEvent event) {
        Player player = event.getPlayer();
        if (!isEligible(player)) {
            return;
        }

        long now = System.nanoTime();
        MiningState state = states.computeIfAbsent(
                player.getUniqueId(), ignored -> new MiningState());
        synchronized (state) {
            if (now < state.cancelUntilNanos) {
                event.setCancelled(true);
                return;
            }

            var block = event.getBlock();
            if (state.pending == null || !state.pending.matches(
                    block.getX(), block.getY(), block.getZ())) {
                state.pending = new PendingBlock(
                        block.getX(), block.getY(), block.getZ(),
                        state.hasRotation ? state.lastYaw : player.getLocation().getYaw(),
                        now
                );
            }
        }
    }

    /**
     * The server's successful BlockBreakEvent is authoritative. PacketEvents
     * contributes precise start/finish times when available; BlockDamageEvent
     * is the fallback, and a break-event-only sample is retained as a last
     * resort so an unmatched packet cannot silently disable this check.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (!isEligible(player)) {
            MiningState existing = states.get(player.getUniqueId());
            if (existing != null) {
                synchronized (existing) {
                    existing.resetEvidence();
                }
            }
            return;
        }

        long now = System.nanoTime();
        MiningState state = states.computeIfAbsent(
                player.getUniqueId(), ignored -> new MiningState());
        CompletedPacket completed;
        synchronized (state) {
            if (now < state.cancelUntilNanos) {
                event.setCancelled(true);
                state.resetEvidence();
                return;
            }

            while (!state.completedPackets.isEmpty()
                    && now - state.completedPackets.peekFirst().completedAtNanos()
                    > MAX_UNCONFIRMED_BREAK_NANOS) {
                state.completedPackets.removeFirst();
            }

            completed = null;
            var iterator = state.completedPackets.iterator();
            while (iterator.hasNext()) {
                CompletedPacket candidate = iterator.next();
                if (candidate.matches(event.getBlock())) {
                    completed = candidate;
                    iterator.remove();
                    break;
                }
            }

            if (state.pending != null && state.pending.matches(
                    event.getBlock().getX(), event.getBlock().getY(), event.getBlock().getZ())) {
                if (completed == null) {
                    completed = new CompletedPacket(
                            state.pending.x(), state.pending.y(), state.pending.z(),
                            state.pending.yaw(), state.pending.startedAtNanos(), now
                    );
                }
                state.pending = null;
            }

            // Last-resort server event-only fallback. This intentionally uses
            // a tiny synthetic block duration; the interval between confirmed
            // BlockBreakEvents remains the timing signal used by the analyser.
            if (completed == null) {
                long syntheticStart = Math.max(1L, now - 1_000_000L);
                completed = new CompletedPacket(
                        event.getBlock().getX(),
                        event.getBlock().getY(),
                        event.getBlock().getZ(),
                        state.hasRotation ? state.lastYaw : player.getLocation().getYaw(),
                        syntheticStart,
                        now
                );
            }

            long blockDuration = completed.completedAtNanos()
                    - completed.startedAtNanos();
            if (blockDuration < minimumBlockDurationNanos
                    || blockDuration > maximumBlockDurationNanos) {
                return;
            }

            state.cycles.addLast(new BaritoneMiningMath.Cycle(
                    event.getBlock().getWorld().getUID(),
                    completed.x(),
                    completed.y(),
                    completed.z(),
                    completed.yaw(),
                    completed.startedAtNanos(),
                    completed.completedAtNanos()
            ));

            while (state.cycles.size() > requiredBlocks) {
                state.cycles.removeFirst();
            }
            while (!state.cycles.isEmpty()
                    && now - state.cycles.peekFirst().completedAtNanos() > evidenceWindowNanos) {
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
                    maximumTargetStep,
                    minimumStraightPathRatio,
                    maximumStraightHandoffNanos
            );

            if (!analysis.suspicious()) {
                return;
            }

            if (state.lastAlertNanos == 0L
                    || now - state.lastAlertNanos >= alertCooldownNanos) {
                String evidence = "blocks=" + requiredBlocks
                        + " &7| 90° turns=" + analysis.quarterTurns()
                        + "/" + analysis.transitions()
                        + " &7| straight-ratio="
                        + String.format(java.util.Locale.ROOT, "%.2f",
                        analysis.straightPathRatio())
                        + " &7| timing-CV="
                        + String.format(java.util.Locale.ROOT, "%.3f",
                        analysis.startIntervalCv())
                        + " &7| handoff="
                        + String.format(java.util.Locale.ROOT, "%.0f",
                        analysis.averageHandoffMillis()) + "ms";
                alerts.recordViolation(player, checkName, evidence);
                state.lastAlertNanos = now;

                if (plugin.getConfig().getBoolean("general.debug", false)) {
                    plugin.getLogger().info("[CWguard debug] " + player.getName()
                            + " check=" + checkName + " " + evidence);
                }
            }

            // Cancel the current break and lock both digging and placement for
            // a short window; the alert cooldown does not affect enforcement.
            event.setCancelled(true);
            state.cancelUntilNanos = now + suspicionCancelDurationNanos;
            state.pending = null;
            state.completedPackets.clear();
            state.cycles.clear();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        MiningState state = states.get(player.getUniqueId());
        if (state == null || !isEligible(player)) {
            return;
        }

        synchronized (state) {
            if (System.nanoTime() < state.cancelUntilNanos) {
                event.setCancelled(true);
                return;
            }
            state.resetEvidence();
        }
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
        active = false;
        states.clear();
    }

    private boolean isEligible(Player player) {
        GameMode mode = player.getGameMode();
        return player.isOnline()
                && !player.isDead()
                && mode == GameMode.SURVIVAL
                && !player.isInsideVehicle()
                && !player.isFlying();
    }

    private void reset(Player player) {
        MiningState state = states.get(player.getUniqueId());
        if (state != null) {
            synchronized (state) {
                state.resetEvidence();
            }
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
        private final ArrayDeque<CompletedPacket> completedPackets = new ArrayDeque<>();
        private PendingBlock pending;
        private float lastYaw;
        private boolean hasRotation;
        private long lastAlertNanos;
        private long cancelUntilNanos;

        private void resetEvidence() {
            pending = null;
            completedPackets.clear();
            cycles.clear();
        }
    }

    private record PendingBlock(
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

    private record CompletedPacket(
            int x,
            int y,
            int z,
            float yaw,
            long startedAtNanos,
            long completedAtNanos
    ) {
        private boolean matches(org.bukkit.block.Block block) {
            return block.getX() == x && block.getY() == y && block.getZ() == z;
        }
    }
}
