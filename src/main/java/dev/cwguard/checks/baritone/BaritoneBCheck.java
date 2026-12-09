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
 * Baritone-B PacketEvents heuristic based on extremely repeatable mining
 * durations, start cadence and stationary camera over a horizontal route.
 * Unlike Baritone-A, this check is alert-only and never cancels mining packets.
 */
public final class BaritoneBCheck implements PacketCheck, Listener {
    private static final int MAX_PENDING = 8;
    private static final int MAX_CYCLES = 24;
    private static final long FALLBACK_BREAK_DURATION_NANOS = 50_000_000L;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final int requiredBlocks;
    private final double maximumStartIntervalCv;
    private final double maximumBreakDurationCv;
    private final double maximumCameraDeltaDegrees;
    private final double minimumStableCameraRatio;
    private final int maximumTargetStep;
    private final long maximumAverageStartIntervalNanos;
    private final long maximumAverageBreakDurationNanos;
    private final long evidenceWindowNanos;
    private final long alertCooldownNanos;

    private final Map<UUID, MiningState> states = new ConcurrentHashMap<>();
    private volatile boolean active = true;

    public BaritoneBCheck(JavaPlugin plugin, ConfigurationSection config, AlertManager alerts) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Baritone-B");
        this.requiredBlocks = clamp(config.getInt("required-blocks", 8), 6, 16);
        this.maximumStartIntervalCv = bounded(
                config, "maximum-start-interval-cv", 0.08, 0.01, 0.40);
        this.maximumBreakDurationCv = bounded(
                config, "maximum-break-duration-cv", 0.15, 0.01, 0.50);
        this.maximumCameraDeltaDegrees = bounded(
                config, "maximum-camera-delta-degrees", 0.35, 0.05, 2.0);
        this.minimumStableCameraRatio = bounded(
                config, "minimum-stable-camera-ratio", 0.875, 0.60, 1.0);
        this.maximumTargetStep = clamp(config.getInt("maximum-target-step", 3), 1, 8);
        this.maximumAverageStartIntervalNanos = millis(
                config, "maximum-average-start-interval-ms", 1250L);
        this.maximumAverageBreakDurationNanos = millis(
                config, "maximum-average-break-duration-ms", 1250L);
        this.evidenceWindowNanos = millis(config, "evidence-window-ms", 20_000L);
        this.alertCooldownNanos = millis(config, "alert-cooldown-ms", 6000L);

        // Stationary clients often send no rotation packet until they look
        // around. Seed yaw/pitch from Bukkit so mining evidence is still usable.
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

        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
            if (!flying.hasRotationChanged()) {
                return;
            }
            var location = flying.getLocation();
            if (location == null || !Float.isFinite(location.getYaw())
                    || !Float.isFinite(location.getPitch())
                    || location.getPitch() < -90.0f || location.getPitch() > 90.0f) {
                return;
            }
            synchronized (state) {
                state.lastYaw = location.getYaw();
                state.lastPitch = location.getPitch();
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
            if ("START_DIGGING".equals(action)) {
                state.pending.addLast(new PendingStart(
                        x, y, z, state.lastYaw, state.lastPitch, now));
                while (state.pending.size() > MAX_PENDING) {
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
            if (start == null) {
                // Some clients omit START_DIGGING but still send a valid
                // FINISHED_DIGGING for every completed target. Keep the STOP
                // cadence observable instead of discarding the whole route.
                start = new PendingStart(
                        x, y, z, state.lastYaw, state.lastPitch,
                        Math.max(1L, now - FALLBACK_BREAK_DURATION_NANOS));
            }
            long duration = now - start.startedAtNanos();
            if (duration <= 0L || duration > maximumAverageBreakDurationNanos) {
                return;
            }

            state.cycles.addLast(new BaritoneBMath.Cycle(
                    x, y, z, start.yaw(), start.pitch(), start.startedAtNanos(), now));
            prune(state, now);
            if (state.cycles.size() < requiredBlocks) {
                return;
            }

            BaritoneBMath.Analysis analysis = BaritoneBMath.analyze(
                    new ArrayList<>(state.cycles),
                    requiredBlocks,
                    maximumStartIntervalCv,
                    maximumBreakDurationCv,
                    maximumCameraDeltaDegrees,
                    minimumStableCameraRatio,
                    maximumAverageStartIntervalNanos,
                    maximumAverageBreakDurationNanos,
                    maximumTargetStep
            );
            if (!analysis.suspicious()) {
                return;
            }

            boolean shouldAlert = state.lastAlertNanos == 0L
                    || now - state.lastAlertNanos >= alertCooldownNanos;
            state.cycles.clear();
            state.pending.clear();
            if (shouldAlert) {
                state.lastAlertNanos = now;
                String evidence = "blocks=" + analysis.blocks()
                        + " &7| start-CV=" + round(analysis.startIntervalCv())
                        + " &7| break-CV=" + round(analysis.breakDurationCv())
                        + " &7| stable-camera=" + round(analysis.stableCameraRatio())
                        + " &7| average-start=" + round(analysis.averageStartMillis()) + "ms"
                        + " &7| average-break=" + round(analysis.averageBreakMillis()) + "ms"
                        + " &7| horizontal/vertical="
                        + analysis.horizontalDistance() + "/" + analysis.verticalDistance();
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

    private void prune(MiningState state, long now) {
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
    public void onTeleport(PlayerTeleportEvent event) {
        seedPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        seedPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        MiningState state = states.computeIfAbsent(
                event.getPlayer().getUniqueId(), ignored -> new MiningState());
        synchronized (state) {
            state.creativeOrSpectator = event.getNewGameMode() != GameMode.SURVIVAL;
            state.lastYaw = event.getPlayer().getLocation().getYaw();
            state.lastPitch = event.getPlayer().getLocation().getPitch();
            state.hasRotation = true;
            resetEvidence(state);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        states.remove(event.getPlayer().getUniqueId());
    }

    private void seedPlayer(Player player) {
        MiningState state = states.computeIfAbsent(
                player.getUniqueId(), ignored -> new MiningState());
        synchronized (state) {
            state.creativeOrSpectator = player.getGameMode() != GameMode.SURVIVAL;
            state.lastYaw = player.getLocation().getYaw();
            state.lastPitch = player.getLocation().getPitch();
            state.hasRotation = true;
            resetEvidence(state);
        }
    }

    private static void resetEvidence(MiningState state) {
        state.pending.clear();
        state.cycles.clear();
    }

    public void clear() {
        active = false;
        states.clear();
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static double bounded(
            ConfigurationSection config, String path, double fallback,
            double minimum, double maximum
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
        private final ArrayDeque<BaritoneBMath.Cycle> cycles = new ArrayDeque<>();
        private float lastYaw;
        private float lastPitch;
        private boolean hasRotation;
        private boolean creativeOrSpectator;
        private long lastAlertNanos;
    }

    private record PendingStart(
            int x, int y, int z, float yaw, float pitch, long startedAtNanos
    ) {
        private boolean matches(int bx, int by, int bz) {
            return x == bx && y == by && z == bz;
        }
    }
}
