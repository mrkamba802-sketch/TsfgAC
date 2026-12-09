package dev.cwguard.checks.aimc;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Aim-C is a PacketEvents rotation-pattern check.
 *
 * It searches short target-relative yaw/pitch time series for repeated
 * sinusoidal corrections, rapid direction reversals (jitter), and movement
 * that begins at almost full speed rather than accelerating into the turn.
 * Target resolution and attack cancellation occur on Paper's pre-attack event.
 */
public final class AimCCheck implements PacketCheck, Listener {
    private static final int MAX_ROTATION_SAMPLES = 48;
    private static final long MAX_PENDING_ATTACK_AGE_NANOS = 1_000_000_000L;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final long analysisWindowNanos;
    private final long minimumWindowNanos;
    private final long maximumWindowNanos;
    private final int minimumSamples;
    private final double minimumTotalRotation;
    private final double maximumTotalRotation;
    private final double minimumStartError;
    private final double maximumFinalError;
    private final double minimumImprovement;
    private final double maximumTargetDistanceSquared;
    private final int minimumPatternsPerAttack;
    private final int requiredEvents;
    private final int minimumDistinctTargets;
    private final int minimumPatternEvidenceHits;
    private final long evidenceWindowNanos;
    private final long minimumEventIntervalNanos;
    private final boolean debug;

    private final ConcurrentHashMap<UUID, AimState> states = new ConcurrentHashMap<>();

    public AimCCheck(JavaPlugin plugin, ConfigurationSection config, AlertManager alerts) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Aim-C");

        this.analysisWindowNanos = millisToNanos(
                clamp(integer(config, "analysis-window-ms", 450), 180, 900));
        this.minimumWindowNanos = millisToNanos(
                clamp(integer(config, "minimum-window-ms", 90), 40, 350));
        this.maximumWindowNanos = millisToNanos(
                clamp(integer(config, "maximum-window-ms", 480), 150, 850));
        this.minimumSamples = clamp(integer(config, "minimum-samples", 8), 5, 24);
        this.minimumTotalRotation = clamp(
                decimal(config, "minimum-total-rotation", 2.5), 1.0, 30.0);
        this.maximumTotalRotation = clamp(
                decimal(config, "maximum-total-rotation", 75.0), 15.0, 140.0);
        this.minimumStartError = clamp(
                decimal(config, "minimum-start-error", 5.0), 2.0, 45.0);
        this.maximumFinalError = clamp(
                decimal(config, "maximum-final-error", 8.0), 1.0, 25.0);
        this.minimumImprovement = clamp(
                decimal(config, "minimum-improvement", 1.5), 0.5, 30.0);
        double maximumTargetDistance = clamp(
                decimal(config, "maximum-target-distance", 7.0), 2.0, 16.0);
        this.maximumTargetDistanceSquared = maximumTargetDistance * maximumTargetDistance;

        this.minimumPatternsPerAttack = clamp(
                integer(config, "minimum-patterns-per-attack", 2), 1, 3);
        this.evidenceWindowNanos = millisToNanos(
                clamp(integer(config, "evidence-window-ms", 9000), 2000, 30_000));
        this.requiredEvents = clamp(integer(config, "required-events", 3), 2, 10);
        this.minimumDistinctTargets = clamp(
                integer(config, "minimum-distinct-targets", 2), 1, 8);
        this.minimumPatternEvidenceHits = clamp(
                integer(config, "minimum-pattern-evidence-hits", 4), 2, 12);
        this.minimumEventIntervalNanos = millisToNanos(
                clamp(integer(config, "minimum-event-interval-ms", 200), 80, 3000));

        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = debugSection != null && debugSection.getBoolean("enabled", false);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            handleRotationPacket(event);
            return;
        }

        if (event.getPacketType() != PacketType.Play.Client.INTERACT_ENTITY) {
            return;
        }

        WrapperPlayClientInteractEntity packet =
                new WrapperPlayClientInteractEntity(event);
        if (packet.getAction()
                != WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
            return;
        }

        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        AimState state = states.get(playerId);
        if (state == null) {
            return;
        }

        long now = System.nanoTime();
        synchronized (state) {
            pruneRotationSamples(state, now);
            if (state.samples.size() < minimumSamples || state.samples.isEmpty()
                    || now < state.samples.peekLast().timestampNanos()
                    || now - state.samples.peekLast().timestampNanos() > 180_000_000L) {
                return;
            }

            state.pendingAttacks.addLast(new PendingAttack(
                    packet.getEntityId(), new ArrayList<>(state.samples), now));
            while (state.pendingAttacks.size() > 8) {
                state.pendingAttacks.removeFirst();
            }
        }
    }

    private void handleRotationPacket(PacketReceiveEvent event) {
        WrapperPlayClientPlayerFlying packet =
                new WrapperPlayClientPlayerFlying(event);
        if (!packet.hasRotationChanged()) {
            return;
        }

        com.github.retrooper.packetevents.protocol.world.Location location =
                packet.getLocation();
        if (location == null || !Float.isFinite(location.getYaw())
                || !Float.isFinite(location.getPitch())
                || location.getPitch() < -90.0f || location.getPitch() > 90.0f) {
            return;
        }

        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        float yaw = location.getYaw();
        float pitch = location.getPitch();
        long now = System.nanoTime();
        AimState state = states.computeIfAbsent(playerId, ignored -> new AimState());

        synchronized (state) {
            if (!state.hasRotation) {
                state.hasRotation = true;
                state.lastYaw = yaw;
                state.lastPitch = pitch;
                state.samples.addLast(new AimCMath.RotationSample(yaw, pitch, now));
                return;
            }

            double yawDelta = AimCMath.wrapDegrees(yaw - state.lastYaw);
            double pitchDelta = pitch - state.lastPitch;
            if (Math.hypot(yawDelta, pitchDelta) >= 0.015) {
                state.samples.addLast(new AimCMath.RotationSample(yaw, pitch, now));
                pruneRotationSamples(state, now);
            }

            state.lastYaw = yaw;
            state.lastPitch = pitch;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPrePlayerAttack(PrePlayerAttackEntityEvent event) {
        if (!event.willAttack() || !(event.getAttacked() instanceof LivingEntity target)) {
            return;
        }

        Player player = event.getPlayer();
        if (target.getUniqueId().equals(player.getUniqueId())) {
            return;
        }

        AimState state = states.get(player.getUniqueId());
        if (state == null) {
            return;
        }

        long now = System.nanoTime();
        PendingAttack pending = null;
        synchronized (state) {
            Iterator<PendingAttack> iterator = state.pendingAttacks.iterator();
            while (iterator.hasNext()) {
                PendingAttack candidate = iterator.next();
                if (now < candidate.attackNanos()
                        || now - candidate.attackNanos() > MAX_PENDING_ATTACK_AGE_NANOS) {
                    iterator.remove();
                    continue;
                }
                if (candidate.targetEntityId() == target.getEntityId()) {
                    pending = candidate;
                    iterator.remove();
                    break;
                }
            }
        }

        if (pending != null && evaluateAttack(
                player, target, state, pending.samples(), pending.attackNanos())) {
            event.setCancelled(true);
        }
    }

    private boolean evaluateAttack(
            Player player,
            LivingEntity target,
            AimState state,
            List<AimCMath.RotationSample> samples,
            long attackNanos
    ) {
        UUID playerId = player.getUniqueId();
        if (states.get(playerId) != state
                || samples.size() < minimumSamples
                || !player.getWorld().equals(target.getWorld())) {
            return false;
        }

        Location eye = player.getEyeLocation();
        var box = target.getBoundingBox();
        double dx = box.getCenterX() - eye.getX();
        double dy = box.getCenterY() - eye.getY();
        double dz = box.getCenterZ() - eye.getZ();
        double distanceSquared = dx * dx + dy * dy + dz * dz;
        if (distanceSquared < 0.25 || distanceSquared > maximumTargetDistanceSquared) {
            return false;
        }

        double horizontalDistance = Math.hypot(dx, dz);
        double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double targetPitch = -Math.toDegrees(Math.atan2(dy, horizontalDistance));
        AimCMath.Metrics metrics = AimCMath.analyze(samples, targetYaw, targetPitch);

        if (metrics.sampleCount() < minimumSamples
                || metrics.durationNanos() < minimumWindowNanos
                || metrics.durationNanos() > maximumWindowNanos
                || metrics.totalRotation() < minimumTotalRotation
                || metrics.totalRotation() > maximumTotalRotation
                || metrics.startError() < minimumStartError
                || metrics.finalError() > maximumFinalError
                || metrics.improvement() < minimumImprovement) {
            return false;
        }

        boolean enoughPatterns = metrics.patternCount() >= minimumPatternsPerAttack;
        boolean strongSinglePattern = metrics.strongSinusoidal()
                || metrics.strongJitter()
                || metrics.strongNoAcceleration();
        if (!enoughPatterns && !strongSinglePattern) {
            return false;
        }

        int eventCount;
        int distinctTargets;
        int patternEvidenceHits;
        boolean confirmed = false;

        synchronized (state) {
            if (states.get(playerId) != state) {
                return false;
            }

            while (!state.events.isEmpty()
                    && attackNanos - state.events.peekFirst().timestampNanos()
                    > evidenceWindowNanos) {
                state.events.removeFirst();
            }

            if (state.lastEvidenceNanos == 0L
                    || attackNanos - state.lastEvidenceNanos >= minimumEventIntervalNanos) {
                state.events.addLast(new AimEvent(
                        attackNanos, target.getEntityId(), metrics.patternMask()));
                state.lastEvidenceNanos = attackNanos;
            }

            while (state.events.size() > 24) {
                state.events.removeFirst();
            }

            eventCount = state.events.size();
            Set<Integer> targets = new HashSet<>();
            patternEvidenceHits = 0;
            for (AimEvent evidence : state.events) {
                targets.add(evidence.targetEntityId());
                patternEvidenceHits += Integer.bitCount(evidence.patternMask());
            }
            distinctTargets = targets.size();

            if (eventCount >= requiredEvents
                    && distinctTargets >= minimumDistinctTargets
                    && patternEvidenceHits >= minimumPatternEvidenceHits) {
                state.events.clear();
                state.lastEvidenceNanos = 0L;
                confirmed = true;
            }
        }

        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + player.getName()
                    + " check=" + checkName
                    + " patterns=" + patternNames(metrics.patternMask())
                    + " sine-corr=" + round(metrics.sinusoidalCorrelation())
                    + " sine-cycles=" + round(metrics.sinusoidalCycles())
                    + " jitter-reversals=" + metrics.jitterReversals()
                    + " jitter-ratio=" + round(metrics.jitterRatio())
                    + " initial-speed-ratio=" + round(metrics.initialSpeedRatio())
                    + " speed-cv=" + round(metrics.speedCoefficientOfVariation())
                    + " start-error=" + round(metrics.startError())
                    + " end-error=" + round(metrics.finalError())
                    + " events=" + eventCount + "/" + requiredEvents
                    + " targets=" + distinctTargets);
        }

        if (confirmed) {
            String evidence = "patterns=" + patternNames(metrics.patternMask())
                    + " &7| sine-corr=" + round(metrics.sinusoidalCorrelation())
                    + " &7| sine-cycles=" + round(metrics.sinusoidalCycles())
                    + " &7| jitter=" + metrics.jitterReversals()
                    + "/" + round(metrics.jitterRatio())
                    + " &7| initial-speed-ratio=" + round(metrics.initialSpeedRatio())
                    + " &7| speed-CV=" + round(metrics.speedCoefficientOfVariation())
                    + " &7| start/end=" + round(metrics.startError())
                    + "°/" + round(metrics.finalError()) + "°"
                    + " &7| events=" + eventCount + "/" + requiredEvents
                    + " &7| targets=" + distinctTargets;
            alerts.recordViolation(player, checkName, evidence);
            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName + " result=attack-cancelled");
            }
        }
        return confirmed;
    }

    private void pruneRotationSamples(AimState state, long now) {
        while (!state.samples.isEmpty()
                && now >= state.samples.peekFirst().timestampNanos()
                && now - state.samples.peekFirst().timestampNanos() > analysisWindowNanos) {
            state.samples.removeFirst();
        }
        while (state.samples.size() > MAX_ROTATION_SAMPLES) {
            state.samples.removeFirst();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        states.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        states.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        states.remove(event.getPlayer().getUniqueId());
    }

    public void clear() {
        states.clear();
    }

    private static String patternNames(int mask) {
        List<String> names = new ArrayList<>();
        if ((mask & AimCMath.PATTERN_SINUSOIDAL) != 0) {
            names.add("SINUSOIDAL");
        }
        if ((mask & AimCMath.PATTERN_JITTER) != 0) {
            names.add("JITTER");
        }
        if ((mask & AimCMath.PATTERN_NO_ACCELERATION) != 0) {
            names.add("NO_ACCELERATION");
        }
        return names.isEmpty() ? "NONE" : String.join("+", names);
    }

    private static int integer(ConfigurationSection section, String path, int fallback) {
        return section == null ? fallback : section.getInt(path, fallback);
    }

    private static double decimal(ConfigurationSection section, String path, double fallback) {
        double value = section == null ? fallback : section.getDouble(path, fallback);
        return Double.isFinite(value) ? value : fallback;
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static double clamp(double value, double minimum, double maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static long millisToNanos(int milliseconds) {
        return milliseconds * 1_000_000L;
    }

    private static double round(double value) {
        if (!Double.isFinite(value)) {
            return value;
        }
        return Math.round(value * 1000.0) / 1000.0;
    }

    private record AimEvent(long timestampNanos, int targetEntityId, int patternMask) {
    }

    private record PendingAttack(
            int targetEntityId,
            List<AimCMath.RotationSample> samples,
            long attackNanos
    ) {
    }

    private static final class AimState {
        private final ArrayDeque<AimCMath.RotationSample> samples = new ArrayDeque<>();
        private final ArrayDeque<PendingAttack> pendingAttacks = new ArrayDeque<>();
        private final ArrayDeque<AimEvent> events = new ArrayDeque<>();
        private boolean hasRotation;
        private float lastYaw;
        private float lastPitch;
        private long lastEvidenceNanos;
    }
}
