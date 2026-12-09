package dev.cwguard.checks.velocity;

import dev.cwguard.alerts.AlertManager;
import io.papermc.paper.event.entity.EntityKnockbackEvent;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Highly conservative, alert-only AntiKnockback check.
 *
 * It samples only grounded direct-melee hits. Any meaningful horizontal
 * movement in any direction makes the sample inconclusive, and repeated
 * almost-zero responses are required before an alert is raised.
 */
public final class VelocityCheck implements Listener {

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final double minimumHorizontalImpulse;
    private final double expectedDisplacementMultiplier;
    private final double minimumOpposingInitialSpeed;
    private final double minimumResponseRatio;
    private final double maximumHorizontalDisplacement;
    private final int sampleTicks;
    private final int requiredSuspiciousEvents;
    private final long evidenceWindowNanos;
    private final boolean debug;

    // Listener callbacks and sampler tasks run on the Bukkit main thread.
    private final Map<UUID, PendingSample> pending = new HashMap<>();
    private final Map<UUID, EvidenceState> evidence = new HashMap<>();

    public VelocityCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Velocity");
        this.minimumHorizontalImpulse = bounded(
                config, "minimum-horizontal-impulse", 0.20, 0.05, 1.0
        );
        this.expectedDisplacementMultiplier = bounded(
                config, "expected-displacement-multiplier", 1.25, 0.5, 3.0
        );
        this.minimumOpposingInitialSpeed = bounded(
                config, "minimum-opposing-initial-speed", 0.06, 0.0, 0.5
        );
        this.minimumResponseRatio = bounded(
                config, "minimum-response-ratio", 0.01, 0.001, 0.50
        );
        this.maximumHorizontalDisplacement = bounded(
                config, "maximum-horizontal-displacement", 0.08, 0.01, 0.50
        );
        // Three ticks reduce sensitivity to one-tick timing and packet jitter.
        this.sampleTicks = clamp(config.getInt("sample-ticks", 3), 2, 6);
        this.requiredSuspiciousEvents = clamp(
                config.getInt("required-suspicious-events", 8), 3, 12
        );
        this.evidenceWindowNanos = clamp(
                config.getLong("evidence-window-ms", 20000L), 3000L, 30_000L
        ) * 1_000_000L;

        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = debugSection != null && debugSection.getBoolean("enabled", false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onKnockback(EntityKnockbackEvent event) {
        if (!(event.getEntity() instanceof Player player)) {
            return;
        }

        UUID playerId = player.getUniqueId();
        cancelPending(playerId);

        if (!isEligible(player) || !player.isOnGround()
                || !isRelevantCause(event.getCause())) {
            return;
        }

        Vector knockback = event.getKnockback();
        double impulseX = knockback.getX();
        double impulseZ = knockback.getZ();
        double impulse = Math.hypot(impulseX, impulseZ);
        if (!Double.isFinite(impulse) || impulse < minimumHorizontalImpulse) {
            return;
        }

        Vector initialVelocity = player.getVelocity();
        if (VelocityMath.hasOpposingInitialVelocity(
                initialVelocity.getX(),
                initialVelocity.getZ(),
                impulseX / impulse,
                impulseZ / impulse,
                minimumOpposingInitialSpeed
        )) {
            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " skipped=incoming-opposed-by-existing-momentum");
            }
            return;
        }

        AttributeInstance resistanceAttribute =
                player.getAttribute(Attribute.KNOCKBACK_RESISTANCE);
        double resistance = resistanceAttribute == null
                ? 0.0 : resistanceAttribute.getValue();
        if (!Double.isFinite(resistance)) {
            resistance = 0.0;
        }

        PendingSample sample = new PendingSample(
                player.getLocation().clone(),
                impulseX / impulse,
                impulseZ / impulse,
                impulse,
                initialVelocity.getX(),
                initialVelocity.getZ(),
                resistance,
                event.getCause().name(),
                player.getWorld().getUID()
        );
        pending.put(playerId, sample);
        sample.task = plugin.getServer().getScheduler().runTaskTimer(
                plugin,
                () -> sampleTick(playerId, sample),
                1L,
                1L
        );

        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + player.getName()
                    + " check=" + checkName
                    + " cause=" + sample.cause
                    + " impulse=" + round(impulse)
                    + " resistance=" + round(resistance));
        }
    }

    private void sampleTick(UUID playerId, PendingSample sample) {
        if (pending.get(playerId) != sample) {
            cancelTask(sample);
            return;
        }

        Player player = plugin.getServer().getPlayer(playerId);
        if (player == null
                || !player.isOnline()
                || !isEligible(player)
                || !player.getWorld().getUID().equals(sample.worldId)) {
            finishSample(playerId, sample);
            return;
        }

        sample.elapsedTicks++;
        if (sample.elapsedTicks < sampleTicks) {
            return;
        }

        Location current = player.getLocation();
        double deltaX = current.getX() - sample.origin.getX();
        double deltaZ = current.getZ() - sample.origin.getZ();
        double expectedDistance = sample.impulse * expectedDisplacementMultiplier;

        // Any meaningful horizontal movement in any direction makes the sample
        // inconclusive. This prevents strafing, counter-steering and ordinary
        // movement from looking like absent knockback response.
        if (!VelocityMath.isStationaryHorizontalDisplacement(
                deltaX, deltaZ, maximumHorizontalDisplacement
        )) {
            resetEvidence(playerId);
            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " skipped=player-moved-horizontally"
                        + " displacement=" + round(Math.hypot(deltaX, deltaZ)));
            }
            finishSample(playerId, sample);
            return;
        }

        if (hasBlockedPath(sample, expectedDistance)) {
            resetEvidence(playerId);
            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " skipped=knockback-path-blocked-by-nearby-collision");
            }
            finishSample(playerId, sample);
            return;
        }

        double responseRatio = VelocityMath.projectedResponseRatio(
                deltaX, deltaZ,
                sample.directionX, sample.directionZ,
                expectedDistance
        );

        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + player.getName()
                    + " check=" + checkName
                    + " cause=" + sample.cause
                    + " impulse=" + round(sample.impulse)
                    + " initialVelocity=" + round(Math.hypot(sample.initialVelocityX, sample.initialVelocityZ))
                    + " projected=" + round(deltaX * sample.directionX + deltaZ * sample.directionZ)
                    + " response=" + round(responseRatio * 100.0) + "%"
                    + " resistance=" + round(sample.resistance));
        }

        if (responseRatio < minimumResponseRatio) {
            recordSuspiciousResponse(player, sample, responseRatio);
        } else {
            resetEvidence(playerId);
        }

        finishSample(playerId, sample);
    }

    private boolean hasBlockedPath(PendingSample sample, double expectedDistance) {
        double probeDistance = Math.min(4.0, expectedDistance + 0.25);
        if (probeDistance <= 0.05) {
            return false;
        }

        // Probe the swept player hitbox, not only its centre line. A player
        // standing flush against a wall can have the side of the 0.6-block-wide
        // hitbox blocked even when a centre ray remains clear.
        Vector direction = new Vector(
                sample.directionX, 0.0, sample.directionZ
        );
        Vector perpendicular = new Vector(
                -sample.directionZ, 0.0, sample.directionX
        );
        double[] lateralOffsets = {-0.28, 0.0, 0.28};
        double[] verticalOffsets = {0.10, 0.90, 1.70};

        for (double lateral : lateralOffsets) {
            for (double vertical : verticalOffsets) {
                Location rayOrigin = sample.origin.clone()
                        .add(perpendicular.clone().multiply(lateral))
                        .add(0.0, vertical, 0.0);
                var hit = rayOrigin.getWorld().rayTraceBlocks(
                        rayOrigin,
                        direction,
                        probeDistance,
                        FluidCollisionMode.NEVER,
                        true
                );
                if (hit != null) {
                    double hitDistance = hit.getHitPosition()
                            .distance(rayOrigin.toVector());
                    if (VelocityMath.isObstacleWithinKnockbackPath(
                            hitDistance, expectedDistance, 0.10
                    )) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void recordSuspiciousResponse(
            Player player,
            PendingSample sample,
            double responseRatio
    ) {
        UUID playerId = player.getUniqueId();
        long now = System.nanoTime();
        EvidenceState state = evidence.computeIfAbsent(
                playerId, ignored -> new EvidenceState()
        );

        if (state.firstSuspiciousAtNanos == 0L
                || now < state.firstSuspiciousAtNanos
                || now - state.firstSuspiciousAtNanos > evidenceWindowNanos) {
            state.reset();
            state.firstSuspiciousAtNanos = now;
        }

        state.suspiciousEvents++;
        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + player.getName()
                    + " check=" + checkName
                    + " suspiciousEvents=" + state.suspiciousEvents
                    + "/" + requiredSuspiciousEvents
                    + " response=" + round(responseRatio * 100.0) + "%");
        }

        if (state.suspiciousEvents >= requiredSuspiciousEvents
                && !state.flaggedThisWindow) {
            state.flaggedThisWindow = true;
            String details = "&7cause=&e" + sample.cause
                    + " &7impulse=&f" + round(sample.impulse)
                    + " &7response=&c" + round(responseRatio * 100.0) + "%"
                    + " &7resistance=&f" + round(sample.resistance * 100.0) + "%"
                    + " &7events=&e" + state.suspiciousEvents
                    + "/" + requiredSuspiciousEvents;
            alerts.recordViolation(player, checkName, details);
        }
    }

    private boolean isRelevantCause(EntityKnockbackEvent.Cause cause) {
        // Environmental, explosion and generic damage knockback vary too
        // much between server mechanics; only inspect direct melee hits.
        return cause == EntityKnockbackEvent.Cause.ENTITY_ATTACK
                || cause == EntityKnockbackEvent.Cause.SWEEP_ATTACK;
    }

    private boolean isEligible(Player player) {
        GameMode mode = player.getGameMode();
        if (mode == GameMode.CREATIVE || mode == GameMode.SPECTATOR
                || player.isDead() || player.isSleeping()
                || player.getAllowFlight() || player.isFlying()
                || player.isInsideVehicle() || player.isGliding()
                || player.isSwimming() || player.isRiptiding()
                || player.isInWater() || player.isInLava()
                || player.isClimbing() || player.isInPowderedSnow()
                || !player.hasGravity()
                || player.hasPotionEffect(PotionEffectType.LEVITATION)
                || player.hasPotionEffect(PotionEffectType.SLOW_FALLING)) {
            return false;
        }
        return true;
    }

    private void resetEvidence(UUID playerId) {
        EvidenceState state = evidence.get(playerId);
        if (state != null) {
            state.reset();
        }
    }

    private void finishSample(UUID playerId, PendingSample sample) {
        pending.remove(playerId, sample);
        cancelTask(sample);
    }

    private void cancelPending(UUID playerId) {
        PendingSample sample = pending.remove(playerId);
        cancelTask(sample);
    }

    private void cancelTask(PendingSample sample) {
        if (sample != null && sample.task != null && !sample.task.isCancelled()) {
            sample.task.cancel();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        cancelPending(playerId);
        evidence.remove(playerId);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        cancelPending(playerId);
        evidence.remove(playerId);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        cancelPending(playerId);
        evidence.remove(playerId);
    }

    public void clear() {
        for (PendingSample sample : pending.values()) {
            cancelTask(sample);
        }
        pending.clear();
        evidence.clear();
    }

    private static double bounded(
            ConfigurationSection section,
            String path,
            double fallback,
            double minimum,
            double maximum
    ) {
        double value = section.getDouble(path, fallback);
        return Double.isFinite(value)
                ? Math.max(minimum, Math.min(maximum, value))
                : fallback;
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static long clamp(long value, long minimum, long maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    private static final class PendingSample {
        private final Location origin;
        private final double directionX;
        private final double directionZ;
        private final double impulse;
        private final double initialVelocityX;
        private final double initialVelocityZ;
        private final double resistance;
        private final String cause;
        private final UUID worldId;
        private BukkitTask task;
        private int elapsedTicks;

        private PendingSample(
                Location origin,
                double directionX,
                double directionZ,
                double impulse,
                double initialVelocityX,
                double initialVelocityZ,
                double resistance,
                String cause,
                UUID worldId
        ) {
            this.origin = origin;
            this.directionX = directionX;
            this.directionZ = directionZ;
            this.impulse = impulse;
            this.initialVelocityX = initialVelocityX;
            this.initialVelocityZ = initialVelocityZ;
            this.resistance = resistance;
            this.cause = cause;
            this.worldId = worldId;
        }
    }

    private static final class EvidenceState {
        private int suspiciousEvents;
        private long firstSuspiciousAtNanos;
        private boolean flaggedThisWindow;

        private void reset() {
            suspiciousEvents = 0;
            firstSuspiciousAtNanos = 0L;
            flaggedThisWindow = false;
        }
    }
}
