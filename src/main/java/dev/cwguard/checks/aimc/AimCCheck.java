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
 * PacketEvents-backed short-window aim-correction check.
 * Packet samples are copied on the packet thread; target lookups occur on the
 * Bukkit thread during Paper's pre-attack event.
 */
public final class AimCCheck implements PacketCheck, Listener {
    private static final int MAX_ROTATION_SAMPLES = 32;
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
    private final double maximumSingleStep;
    private final double minimumStartError;
    private final double maximumFinalError;
    private final double minimumImprovement;
    private final double minimumMonotonicRatio;
    private final double maximumTargetDistanceSquared;
    private final long evidenceWindowNanos;
    private final int requiredEvents;
    private final int minimumDistinctTargets;
    private final long minimumEventIntervalNanos;
    private final boolean debug;

    private final ConcurrentHashMap<UUID, AimState> states = new ConcurrentHashMap<>();

    public AimCCheck(JavaPlugin plugin, ConfigurationSection config, AlertManager alerts) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Aim-C");
        this.analysisWindowNanos = millisToNanos(clamp(integer(config, "analysis-window-ms", 280), 120, 600));
        this.minimumWindowNanos = millisToNanos(clamp(integer(config, "minimum-window-ms", 50), 20, 250));
        this.maximumWindowNanos = millisToNanos(clamp(integer(config, "maximum-window-ms", 260), 80, 550));
        this.minimumSamples = clamp(integer(config, "minimum-samples", 4), 3, 16);
        this.minimumTotalRotation = clamp(decimal(config, "minimum-total-rotation", 5.0), 1.0, 25.0);
        this.maximumTotalRotation = clamp(decimal(config, "maximum-total-rotation", 35.0), 8.0, 90.0);
        this.maximumSingleStep = clamp(decimal(config, "maximum-single-step", 12.0), 2.0, 30.0);
        this.minimumStartError = clamp(decimal(config, "minimum-start-error", 7.0), 2.0, 45.0);
        this.maximumFinalError = clamp(decimal(config, "maximum-final-error", 1.25), 0.2, 6.0);
        this.minimumImprovement = clamp(decimal(config, "minimum-improvement", 6.0), 1.0, 40.0);
        this.minimumMonotonicRatio = clamp(decimal(config, "minimum-monotonic-ratio", 0.90), 0.55, 1.0);
        double maximumTargetDistance = clamp(decimal(config, "maximum-target-distance", 6.0), 2.0, 12.0);
        this.maximumTargetDistanceSquared = maximumTargetDistance * maximumTargetDistance;
        this.evidenceWindowNanos = millisToNanos(clamp(integer(config, "evidence-window-ms", 8000), 2000, 30_000));
        this.requiredEvents = clamp(integer(config, "required-events", 3), 2, 10);
        this.minimumDistinctTargets = clamp(integer(config, "minimum-distinct-targets", 2), 1, 8);
        this.minimumEventIntervalNanos = millisToNanos(
                clamp(integer(config, "minimum-event-interval-ms", 300), 100, 3000));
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

        WrapperPlayClientInteractEntity packet = new WrapperPlayClientInteractEntity(event);
        if (packet.getAction() != WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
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
                    || now - state.samples.peekLast().timestampNanos() > 120_000_000L) {
                return;
            }
            state.pendingAttacks.addLast(new PendingAttack(packet.getEntityId(),
                    new ArrayList<>(state.samples), now));
            while (state.pendingAttacks.size() > 6) {
                state.pendingAttacks.removeFirst();
            }
        }
    }

    private void handleRotationPacket(PacketReceiveEvent event) {
        WrapperPlayClientPlayerFlying packet = new WrapperPlayClientPlayerFlying(event);
        if (!packet.hasRotationChanged()) {
            return;
        }
        com.github.retrooper.packetevents.protocol.world.Location location = packet.getLocation();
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
            if (Math.hypot(yawDelta, pitchDelta) >= 0.001) {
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
        if (pending != null && evaluateAttack(player, target, state,
                pending.samples(), pending.attackNanos())) {
            event.setCancelled(true);
        }
    }

    private boolean evaluateAttack(Player player, LivingEntity target, AimState state,
                                   List<AimCMath.RotationSample> samples, long attackNanos) {
        UUID playerId = player.getUniqueId();
        if (states.get(playerId) != state || samples.size() < minimumSamples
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
                || metrics.maximumStep() > maximumSingleStep
                || metrics.startError() < minimumStartError
                || metrics.finalError() > maximumFinalError
                || metrics.improvement() < minimumImprovement
                || metrics.monotonicRatio() < minimumMonotonicRatio) {
            return false;
        }

        int eventCount;
        int distinctTargets;
        boolean confirmed = false;
        synchronized (state) {
            if (states.get(playerId) != state) {
                return false;
            }
            while (!state.events.isEmpty()
                    && attackNanos - state.events.peekFirst().timestampNanos() > evidenceWindowNanos) {
                state.events.removeFirst();
            }
            if (state.lastEvidenceNanos == 0L
                    || attackNanos - state.lastEvidenceNanos >= minimumEventIntervalNanos) {
                state.events.addLast(new AimEvent(attackNanos, target.getEntityId()));
                state.lastEvidenceNanos = attackNanos;
            }
            while (state.events.size() > 16) {
                state.events.removeFirst();
            }
            eventCount = state.events.size();
            Set<Integer> targets = new HashSet<>();
            for (AimEvent evidence : state.events) {
                targets.add(evidence.targetEntityId());
            }
            distinctTargets = targets.size();
            if (eventCount >= requiredEvents && distinctTargets >= minimumDistinctTargets) {
                state.events.clear();
                state.lastEvidenceNanos = 0L;
                confirmed = true;
            }
        }

        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + player.getName()
                    + " check=" + checkName
                    + " samples=" + metrics.sampleCount()
                    + " duration-ms=" + round(metrics.durationNanos() / 1_000_000.0)
                    + " rotation=" + round(metrics.totalRotation())
                    + " max-step=" + round(metrics.maximumStep())
                    + " start=" + round(metrics.startError())
                    + " end=" + round(metrics.finalError())
                    + " monotonic=" + round(metrics.monotonicRatio())
                    + " events=" + eventCount + " targets=" + distinctTargets);
        }
        if (confirmed) {
            alerts.recordViolation(player, checkName,
                    "&7duration=&e" + round(metrics.durationNanos() / 1_000_000.0) + "ms"
                            + " &7rotation=&e" + round(metrics.totalRotation()) + "°"
                            + " &7start=&f" + round(metrics.startError()) + "°"
                            + " &7end=&f" + round(metrics.finalError()) + "°"
                            + " &7monotonic=&e" + round(metrics.monotonicRatio())
                            + " &7events=&e" + eventCount + "/" + requiredEvents
                            + " &7targets=&f" + distinctTargets);
            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName + " result=attack-cancelled");
            }
        }
        return confirmed;
    }

    private void pruneRotationSamples(AimState state, long now) {
        while (!state.samples.isEmpty() && now >= state.samples.peekFirst().timestampNanos()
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
        return Math.round(value * 1000.0) / 1000.0;
    }

    private record AimEvent(long timestampNanos, int targetEntityId) {
    }

    private record PendingAttack(int targetEntityId, List<AimCMath.RotationSample> samples,
                                 long attackNanos) {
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
