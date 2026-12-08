package dev.cwguard.checks.aima;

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
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Aim-A rotation analysis.
 *
 * Packet callbacks only parse immutable rotation/attack data. Entity lookup,
 * angle-to-target checks, and AlertManager calls run on the Bukkit thread.
 */
public final class AimACheck implements PacketCheck, Listener {

    private static final int MAX_ROTATION_SAMPLES = 96;
    private static final long GCD_ALERT_COOLDOWN_NANOS = 10_000_000_000L;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final boolean gcdEnabled;
    private final int gcdMinimumSamples;
    private final int gcdEvaluateEverySamples;
    private final int gcdRequiredFailedWindows;
    private final double gcdMinimumFitRatio;

    private final boolean snapEnabled;
    private final double snapMinimumAngle;
    private final long snapAttackWindowNanos;
    private final long snapEvidenceWindowNanos;
    private final int snapRequiredEvents;
    private final int snapMinimumDistinctTargets;
    private final double snapMinimumPreAimError;
    private final double snapMaximumFinalError;
    private final double snapMinimumImprovement;

    private final boolean debug;

    private final ConcurrentHashMap<UUID, AimState> states =
            new ConcurrentHashMap<>();

    public AimACheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Aim-A");

        ConfigurationSection gcd = config.getConfigurationSection("gcd");
        this.gcdEnabled = bool(gcd, "enabled", true);
        this.gcdMinimumSamples = clamp(
                integer(gcd, "minimum-samples", 36), 24, MAX_ROTATION_SAMPLES
        );
        this.gcdEvaluateEverySamples = clamp(
                integer(gcd, "evaluate-every-samples", 8), 4, 64
        );
        this.gcdRequiredFailedWindows = clamp(
                integer(gcd, "required-failed-windows", 2), 2, 8
        );
        this.gcdMinimumFitRatio = clamp(
                decimal(gcd, "minimum-fit-ratio", 0.78), 0.30, 0.99
        );

        ConfigurationSection snap = config.getConfigurationSection("snap");
        this.snapEnabled = bool(snap, "enabled", true);
        this.snapMinimumAngle = clamp(
                decimal(snap, "minimum-angle", 35.0), 15.0, 120.0
        );
        this.snapAttackWindowNanos = millisToNanos(
                clamp(integer(snap, "attack-window-ms", 120), 20, 500)
        );
        this.snapEvidenceWindowNanos = millisToNanos(
                clamp(integer(snap, "evidence-window-ms", 6000), 1000, 30_000)
        );
        this.snapRequiredEvents = clamp(
                integer(snap, "required-events", 3), 2, 8
        );
        this.snapMinimumDistinctTargets = clamp(
                integer(snap, "minimum-distinct-targets", 2), 1, 8
        );
        this.snapMinimumPreAimError = clamp(
                decimal(snap, "minimum-pre-aim-error", 18.0), 5.0, 90.0
        );
        this.snapMaximumFinalError = clamp(
                decimal(snap, "maximum-final-error", 4.0), 0.5, 15.0
        );
        this.snapMinimumImprovement = clamp(
                decimal(snap, "minimum-improvement", 15.0), 5.0, 90.0
        );

        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = bool(debugSection, "enabled", false);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            handleRotationPacket(event);
            return;
        }

        if (event.getPacketType() != PacketType.Play.Client.INTERACT_ENTITY
                || !snapEnabled) {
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
            SnapRotation candidate = state.pendingSnap;
            state.pendingSnap = null;
            state.pendingSnapAttack = null;
            if (candidate == null
                    || now < candidate.timestampNanos()
                    || now - candidate.timestampNanos() > snapAttackWindowNanos) {
                return;
            }

            state.pendingSnapAttack = new PendingSnapAttack(
                    packet.getEntityId(), candidate, now
            );
        }
    }

    private void handleRotationPacket(PacketReceiveEvent event) {
        if (!gcdEnabled && !snapEnabled) {
            return;
        }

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
        boolean gcdFlag = false;
        double gcdRatio = 1.0;
        double gcdStep = 0.0;

        synchronized (state) {
            if (!state.hasRotation) {
                state.hasRotation = true;
                state.lastYaw = yaw;
                state.lastPitch = pitch;
                state.lastRotationNanos = now;
                return;
            }

            double yawDelta = AimAMath.wrapDegrees(yaw - state.lastYaw);
            double pitchDelta = pitch - state.lastPitch;
            double magnitude = Math.hypot(yawDelta, pitchDelta);

            if (gcdEnabled && magnitude >= 0.001) {
                pruneRotationSamples(state, now);
                state.rotationSamples.addLast(
                        new AimAMath.RotationDelta(yawDelta, pitchDelta)
                );
                while (state.rotationSamples.size() > MAX_ROTATION_SAMPLES) {
                    state.rotationSamples.removeFirst();
                }
                state.samplesSinceGcdEvaluation++;

                if (state.rotationSamples.size() >= gcdMinimumSamples
                        && state.samplesSinceGcdEvaluation >= gcdEvaluateEverySamples) {
                    state.samplesSinceGcdEvaluation = 0;
                    AimAMath.GcdFit fit = AimAMath.bestGcdFit(
                            new ArrayList<>(state.rotationSamples)
                    );
                    gcdRatio = fit.ratio();
                    gcdStep = fit.step();

                    if (fit.valueCount() >= gcdMinimumSamples
                            && fit.ratio() < gcdMinimumFitRatio) {
                        state.gcdBadWindows++;
                        state.gcdCleanWindows = 0;
                    } else {
                        state.gcdBadWindows = 0;
                        state.gcdCleanWindows++;
                    }

                    if (state.gcdBadWindows >= gcdRequiredFailedWindows
                            && now - state.lastGcdAlertNanos >= GCD_ALERT_COOLDOWN_NANOS) {
                        state.gcdBadWindows = 0;
                        state.lastGcdAlertNanos = now;
                        state.cancelNextAttack = true;
                        state.cancelNextAttackUntilNanos = now + 2_000_000_000L;
                        gcdFlag = true;
                    }
                }
            }

            if (snapEnabled) {
                SnapRotation pending = state.pendingSnap;
                if (pending != null
                        && now >= pending.timestampNanos()
                        && now - pending.timestampNanos() <= snapAttackWindowNanos) {
                    // Preserve the original snap start but advance its endpoint
                    // through small correction packets before the attack.
                    double totalYaw = AimAMath.wrapDegrees(yaw - pending.fromYaw());
                    double totalPitch = pitch - pending.fromPitch();
                    double totalMagnitude = Math.hypot(totalYaw, totalPitch);
                    if (totalMagnitude >= snapMinimumAngle) {
                        state.pendingSnap = new SnapRotation(
                                pending.fromYaw(),
                                pending.fromPitch(),
                                yaw,
                                pitch,
                                totalMagnitude,
                                pending.timestampNanos()
                        );
                    } else {
                        state.pendingSnap = null;
                    }
                } else if (magnitude >= snapMinimumAngle) {
                    state.pendingSnap = new SnapRotation(
                            state.lastYaw,
                            state.lastPitch,
                            yaw,
                            pitch,
                            magnitude,
                            now
                    );
                }
            }

            state.lastYaw = yaw;
            state.lastPitch = pitch;
            state.lastRotationNanos = now;
        }

        if (gcdFlag) {
            double reportedRatio = gcdRatio;
            double reportedStep = gcdStep;
            flag(playerId, "GCD", "fit=" + round(reportedRatio)
                    + ", step=" + round(reportedStep));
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
        boolean cancelGcd;
        PendingSnapAttack pendingSnap = null;
        synchronized (state) {
            cancelGcd = state.cancelNextAttack
                    && now <= state.cancelNextAttackUntilNanos;
            state.cancelNextAttack = false;
            state.cancelNextAttackUntilNanos = 0L;

            PendingSnapAttack candidate = state.pendingSnapAttack;
            state.pendingSnapAttack = null;
            if (candidate != null
                    && candidate.targetEntityId() == target.getEntityId()
                    && now >= candidate.attackNanos()
                    && now - candidate.attackNanos()
                            <= snapAttackWindowNanos + 250_000_000L) {
                pendingSnap = candidate;
            }
        }

        if (cancelGcd) {
            event.setCancelled(true);
            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " subcheck=GCD"
                        + " result=attack-cancelled");
            }
            return;
        }

        if (pendingSnap != null && evaluateSnapAttack(
                player, target, state, pendingSnap.rotation(), pendingSnap.attackNanos()
        )) {
            event.setCancelled(true);
        }
    }

    private boolean evaluateSnapAttack(
            Player player,
            LivingEntity target,
            AimState state,
            SnapRotation snap,
            long attackNanos
    ) {
        UUID playerId = player.getUniqueId();
        if (states.get(playerId) != state
                || target.getUniqueId().equals(playerId)
                || !player.getWorld().equals(target.getWorld())) {
            return false;
        }

        Location eye = player.getEyeLocation();
        var box = target.getBoundingBox();
        double dx = box.getCenterX() - eye.getX();
        double dy = box.getCenterY() - eye.getY();
        double dz = box.getCenterZ() - eye.getZ();
        double horizontalDistance = Math.hypot(dx, dz);
        if (horizontalDistance < 0.05) {
            return false;
        }

        double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double targetPitch = -Math.toDegrees(
                Math.atan2(dy, horizontalDistance)
        );

        double beforeError = AimAMath.angularError(
                snap.fromYaw(), snap.fromPitch(), targetYaw, targetPitch
        );
        double afterError = AimAMath.angularError(
                snap.toYaw(), snap.toPitch(), targetYaw, targetPitch
        );

        if (beforeError < snapMinimumPreAimError
                || afterError > snapMaximumFinalError
                || beforeError - afterError < snapMinimumImprovement
                || snap.magnitude() < snapMinimumAngle) {
            return false;
        }

        int targetEntityId = target.getEntityId();
        boolean confirmed = false;
        int eventCount = 0;
        int distinctTargets = 0;
        synchronized (state) {
            if (states.get(playerId) != state) {
                return false;
            }
            while (!state.snapEvents.isEmpty()
                    && attackNanos - state.snapEvents.peekFirst().timestampNanos()
                    > snapEvidenceWindowNanos) {
                state.snapEvents.removeFirst();
            }

            state.snapEvents.addLast(new SnapEvent(attackNanos, targetEntityId));
            while (state.snapEvents.size() > 32) {
                state.snapEvents.removeFirst();
            }
            eventCount = state.snapEvents.size();

            Set<Integer> targets = new HashSet<>();
            for (SnapEvent snapEvent : state.snapEvents) {
                targets.add(snapEvent.targetEntityId());
            }
            distinctTargets = targets.size();

            if (eventCount >= snapRequiredEvents
                    && distinctTargets >= snapMinimumDistinctTargets) {
                state.snapEvents.clear();
                confirmed = true;
            }
        }

        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + player.getName()
                    + " check=" + checkName
                    + " subcheck=SNAP"
                    + " before=" + round(beforeError)
                    + " after=" + round(afterError)
                    + " angle=" + round(snap.magnitude())
                    + " events=" + eventCount
                    + " targets=" + distinctTargets);
        }

        if (confirmed) {
            alerts.recordViolation(player, checkName + " (SNAP)",
                    "&7angle=&e" + round(snap.magnitude()) + "°"
                            + " &7before=&f" + round(beforeError) + "°"
                            + " &7after=&f" + round(afterError) + "°"
                            + " &7events=&e" + eventCount + "/" + snapRequiredEvents
                            + " &7targets=&f" + distinctTargets);
            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " subcheck=SNAP"
                        + " result=attack-cancelled");
            }
        }
        return confirmed;
    }

    private void pruneRotationSamples(AimState state, long now) {
        // Rotation samples are kept for at most four seconds. The timestamp
        // accompanies the packet so stale history cannot carry into a new fight.
        while (!state.rotationSampleTimes.isEmpty()
                && now - state.rotationSampleTimes.peekFirst() > 4_000_000_000L) {
            state.rotationSampleTimes.removeFirst();
            if (!state.rotationSamples.isEmpty()) {
                state.rotationSamples.removeFirst();
            }
        }
        state.rotationSampleTimes.addLast(now);
    }

    private void flag(UUID playerId, String subcheck, String details) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            Player player = plugin.getServer().getPlayer(playerId);
            if (player == null || !player.isOnline()) {
                return;
            }

            String alertDetails = details
                    .replace("fit=", "&7fit=&e")
                    .replace(", step=", " &7step=&e");
            alerts.recordViolation(player, checkName + " (" + subcheck + ")", alertDetails);
            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " subcheck=" + subcheck
                        + " result=flagged"
                        + " " + details);
            }
        });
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

    private static boolean bool(
            ConfigurationSection section,
            String path,
            boolean fallback
    ) {
        return section == null ? fallback : section.getBoolean(path, fallback);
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

    private record SnapRotation(
            float fromYaw,
            float fromPitch,
            float toYaw,
            float toPitch,
            double magnitude,
            long timestampNanos
    ) {
    }

    private record SnapEvent(long timestampNanos, int targetEntityId) {
    }

    private record PendingSnapAttack(
            int targetEntityId,
            SnapRotation rotation,
            long attackNanos
    ) {
    }

    private static final class AimState {
        private final ArrayDeque<AimAMath.RotationDelta> rotationSamples =
                new ArrayDeque<>();
        private final ArrayDeque<Long> rotationSampleTimes = new ArrayDeque<>();
        private final ArrayDeque<SnapEvent> snapEvents = new ArrayDeque<>();

        private boolean hasRotation;
        private float lastYaw;
        private float lastPitch;
        private long lastRotationNanos;
        private int samplesSinceGcdEvaluation;
        private int gcdBadWindows;
        private int gcdCleanWindows;
        private long lastGcdAlertNanos;
        private SnapRotation pendingSnap;
        private PendingSnapAttack pendingSnapAttack;
        private boolean cancelNextAttack;
        private long cancelNextAttackUntilNanos;
    }
}
