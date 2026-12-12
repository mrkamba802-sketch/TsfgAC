package dev.cwguard.checks.aimb;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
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
 * Aim-B detects repeated, unusually uniform camera tracking during combat.
 *
 * Packet callbacks only copy rotation data. Target lookups, angle calculations,
 * and alert updates are performed later on the Bukkit server thread.
 */
public final class AimBCheck implements PacketCheck, Listener {

    private static final int MAX_ROTATION_SAMPLES = 96;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final long analysisWindowNanos;
    private final long minimumWindowNanos;
    private final int minimumSamples;
    private final double minimumTotalRotation;
    private final double maximumAngularSpeedCv;
    private final double minimumDirectionConsistency;
    private final double minimumImprovement;
    private final double maximumFinalError;
    private final double maximumTargetDistanceSquared;

    private final long evidenceWindowNanos;
    private final int requiredEvents;
    private final int minimumDistinctTargets;
    private final long minimumEventIntervalNanos;
    private final boolean debug;

    private final ConcurrentHashMap<UUID, AimState> states =
            new ConcurrentHashMap<>();

    public AimBCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Aim-B");

        this.analysisWindowNanos = millisToNanos(
                clamp(integer(config, "analysis-window-ms", 1200), 500, 3000)
        );
        this.minimumWindowNanos = millisToNanos(
                clamp(integer(config, "minimum-window-ms", 350), 150, 2000)
        );
        this.minimumSamples = clamp(integer(config, "minimum-samples", 10), 6, 32);
        this.minimumTotalRotation = clamp(
                decimal(config, "minimum-total-rotation", 5.0), 1.0, 45.0
        );
        this.maximumAngularSpeedCv = clamp(
                decimal(config, "maximum-angular-speed-cv", 0.28), 0.05, 1.0
        );
        this.minimumDirectionConsistency = clamp(
                decimal(config, "minimum-direction-consistency", 0.94), 0.50, 0.999
        );
        this.minimumImprovement = clamp(
                decimal(config, "minimum-improvement", 5.0), 1.0, 45.0
        );
        this.maximumFinalError = clamp(
                decimal(config, "maximum-final-error", 10.0), 1.0, 30.0
        );
        double maximumTargetDistance = clamp(
                decimal(config, "maximum-target-distance", 6.0), 2.0, 12.0
        );
        this.maximumTargetDistanceSquared = maximumTargetDistance * maximumTargetDistance;

        this.evidenceWindowNanos = millisToNanos(
                clamp(integer(config, "evidence-window-ms", 10000), 2000, 30_000)
        );
        this.requiredEvents = clamp(integer(config, "required-events", 4), 2, 12);
        this.minimumDistinctTargets = clamp(
                integer(config, "minimum-distinct-targets", 1), 1, 8
        );
        this.minimumEventIntervalNanos = millisToNanos(
                clamp(integer(config, "minimum-event-interval-ms", 300), 100, 3000)
        );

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

        long attackNanos = System.nanoTime();
        int targetEntityId = packet.getEntityId();
        synchronized (state) {
            pruneSamples(state, attackNanos);
            if (state.samples.size() < minimumSamples + 1) {
                return;
            }

            state.pendingAttacks.addLast(new PendingAimAttack(
                    targetEntityId,
                    new ArrayList<>(state.samples),
                    attackNanos
            ));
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
        if (location == null
                || !Float.isFinite(location.getYaw())
                || !Float.isFinite(location.getPitch())
                || location.getPitch() < -90.0f
                || location.getPitch() > 90.0f) {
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
                state.samples.addLast(
                        new AimBMath.RotationSample(yaw, pitch, now)
                );
                return;
            }

            double yawDelta = AimBMath.wrapDegrees(yaw - state.lastYaw);
            double pitchDelta = pitch - state.lastPitch;
            if (Math.hypot(yawDelta, pitchDelta) >= 0.001) {
                state.samples.addLast(
                        new AimBMath.RotationSample(yaw, pitch, now)
                );
                pruneSamples(state, now);
            }

            state.lastYaw = yaw;
            state.lastPitch = pitch;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPrePlayerAttack(PrePlayerAttackEntityEvent event) {
        if (!event.willAttack()
                || !(event.getAttacked() instanceof LivingEntity target)) {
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
        PendingAimAttack pending = null;
        synchronized (state) {
            Iterator<PendingAimAttack> iterator = state.pendingAttacks.iterator();
            while (iterator.hasNext()) {
                PendingAimAttack candidate = iterator.next();
                if (now < candidate.attackNanos()
                        || now - candidate.attackNanos() > 1_000_000_000L) {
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
                player, target, state, pending.samples(), pending.attackNanos()
        )) {
            event.setCancelled(true);
        }
    }

    private boolean evaluateAttack(
            Player player,
            LivingEntity target,
            AimState state,
            List<AimBMath.RotationSample> samples,
            long attackNanos
    ) {
        UUID playerId = player.getUniqueId();
        if (states.get(playerId) != state
                || samples.size() < minimumSamples + 1
                || target.getUniqueId().equals(playerId)
                || !player.getWorld().equals(target.getWorld())) {
            return false;
        }

        Location eye = player.getEyeLocation();
        var box = target.getBoundingBox();
        double dx = box.getCenterX() - eye.getX();
        double dy = box.getCenterY() - eye.getY();
        double dz = box.getCenterZ() - eye.getZ();
        double distanceSquared = dx * dx + dy * dy + dz * dz;
        if (distanceSquared < 0.25
                || distanceSquared > maximumTargetDistanceSquared) {
            return false;
        }

        double horizontalDistance = Math.hypot(dx, dz);
        double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double targetPitch = -Math.toDegrees(
                Math.atan2(dy, horizontalDistance)
        );

        AimBMath.Metrics metrics = AimBMath.analyze(samples);
        AimBMath.RotationSample first = samples.get(0);
        AimBMath.RotationSample last = samples.get(samples.size() - 1);

        double beforeError = AimBMath.angularError(
                first.yaw(), first.pitch(), targetYaw, targetPitch
        );
        double afterError = AimBMath.angularError(
                last.yaw(), last.pitch(), targetYaw, targetPitch
        );

        if (metrics.durationNanos() < minimumWindowNanos
                || metrics.sampleCount() < minimumSamples
                || metrics.totalRotation() < minimumTotalRotation
                || metrics.angularSpeedCoefficientOfVariation()
                        > maximumAngularSpeedCv
                || metrics.directionConsistency() < minimumDirectionConsistency
                || beforeError - afterError < minimumImprovement
                || afterError > maximumFinalError) {
            return false;
        }

        boolean confirmed = false;
        int eventCount = 0;
        int distinctTargets = 0;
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
                    || attackNanos - state.lastEvidenceNanos
                    >= minimumEventIntervalNanos) {
                state.events.addLast(new AimEvent(attackNanos, target.getEntityId()));
                state.lastEvidenceNanos = attackNanos;
            }

            while (state.events.size() > 24) {
                state.events.removeFirst();
            }
            eventCount = state.events.size();

            Set<Integer> targets = new HashSet<>();
            for (AimEvent evidence : state.events) {
                targets.add(evidence.targetEntityId());
            }
            distinctTargets = targets.size();

            if (eventCount >= requiredEvents
                    && distinctTargets >= minimumDistinctTargets) {
                state.events.clear();
                state.lastEvidenceNanos = 0L;
                confirmed = true;
            }
        }

        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + player.getName()
                    + " check=" + checkName
                    + " speed-cv=" + round(metrics.angularSpeedCoefficientOfVariation())
                    + " direction=" + round(metrics.directionConsistency())
                    + " rotation=" + round(metrics.totalRotation())
                    + " before=" + round(beforeError)
                    + " after=" + round(afterError)
                    + " events=" + eventCount
                    + " targets=" + distinctTargets);
        }

        if (confirmed) {
            alerts.recordViolation(player, checkName,
                    "&7speed-cv=&e" + round(metrics.angularSpeedCoefficientOfVariation())
                            + " &7direction=&e" + round(metrics.directionConsistency())
                            + " &7rotation=&f" + round(metrics.totalRotation()) + "°"
                            + " &7before=&f" + round(beforeError) + "°"
                            + " &7after=&f" + round(afterError) + "°"
                            + " &7events=&e" + eventCount + "/" + requiredEvents);
            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " result=attack-cancelled");
            }
        }
        return confirmed;
    }

    private void pruneSamples(AimState state, long now) {
        long cutoff = now - analysisWindowNanos;
        while (!state.samples.isEmpty()
                && now >= state.samples.peekFirst().timestampNanos()
                && state.samples.peekFirst().timestampNanos() < cutoff) {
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

    private static int integer(
            ConfigurationSection section,
            String path,
            int fallback
    ) {
        return section == null ? fallback : section.getInt(path, fallback);
    }

    private static double decimal(
            ConfigurationSection section,
            String path,
            double fallback
    ) {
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

    private record PendingAimAttack(
            int targetEntityId,
            List<AimBMath.RotationSample> samples,
            long attackNanos
    ) {
    }

    private static final class AimState {
        private final ArrayDeque<AimBMath.RotationSample> samples =
                new ArrayDeque<>();
        private final ArrayDeque<AimEvent> events = new ArrayDeque<>();
        private final ArrayDeque<PendingAimAttack> pendingAttacks = new ArrayDeque<>();

        private boolean hasRotation;
        private float lastYaw;
        private float lastPitch;
        private long lastEvidenceNanos;
    }
}
