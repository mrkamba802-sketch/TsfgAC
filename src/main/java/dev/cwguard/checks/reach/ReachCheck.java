package dev.cwguard.checks.reach;

import dev.cwguard.alerts.AlertManager;
import org.bukkit.GameMode;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import io.papermc.paper.event.player.PrePlayerAttackEntityEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.BoundingBox;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Cancels melee damage when the attacker's eye is outside the configured
 * tolerance of the target's nearest hitbox point. Alerts require repeated
 * impossible-distance attempts to avoid one-off edge-case notifications.
 */
public final class ReachCheck implements Listener {

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final double tolerance;
    private final int requiredSuspiciousHits;
    private final long suspicionWindowNanos;
    private final boolean ignoreSpectator;
    private final boolean debug;

    // All accesses are made from Bukkit's main thread.
    private final Map<UUID, ReachState> attackers = new HashMap<>();

    public ReachCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Reach");
        this.tolerance = bounded(config, "tolerance", 0.25, 0.0, 1.0);
        this.requiredSuspiciousHits = clamp(
                config.getInt("required-suspicious-hits", 2), 1, 10
        );
        this.suspicionWindowNanos = clamp(
                config.getLong("suspicion-window-ms", 1500L), 250L, 10_000L
        ) * 1_000_000L;

        ConfigurationSection exemptions = config.getConfigurationSection("exemptions");
        this.ignoreSpectator = exemptions == null
                || exemptions.getBoolean("spectator", true);
        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = debugSection != null && debugSection.getBoolean("enabled", false);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPrePlayerAttack(PrePlayerAttackEntityEvent event) {
        if (!event.willAttack()
                || !(event.getAttacked() instanceof LivingEntity target)) {
            return;
        }
        Player attacker = event.getPlayer();
        if (target == attacker
                || attacker.isDead()
                || target.isDead()
                || !attacker.getWorld().equals(target.getWorld())
                || (ignoreSpectator && attacker.getGameMode() == GameMode.SPECTATOR)) {
            return;
        }

        double distance = distanceToTarget(attacker, target);
        double allowedReach = interactionRange(attacker) + tolerance;
        if (!Double.isFinite(distance) || !Double.isFinite(allowedReach)) {
            return;
        }

        ReachState state = attackers.computeIfAbsent(
                attacker.getUniqueId(), ignored -> new ReachState()
        );
        long now = System.nanoTime();

        if (distance <= allowedReach) {
            state.reset();
            return;
        }

        // Even the first clearly out-of-range hit is denied. Repetition only
        // controls the staff violation alert, not whether the hit is allowed.
        event.setCancelled(true);
        recordSuspiciousHit(attacker, target, state, distance, allowedReach, now);
    }

    private double distanceToTarget(Player attacker, LivingEntity target) {
        var eye = attacker.getEyeLocation();
        BoundingBox box = target.getBoundingBox();
        return ReachMath.distanceToAabb(
                eye.getX(), eye.getY(), eye.getZ(),
                box.getMinX(), box.getMinY(), box.getMinZ(),
                box.getMaxX(), box.getMaxY(), box.getMaxZ()
        );
    }

    private double interactionRange(Player attacker) {
        AttributeInstance attribute = attacker.getAttribute(Attribute.ENTITY_INTERACTION_RANGE);
        double value = attribute == null
                ? (attacker.getGameMode() == GameMode.CREATIVE ? 5.0 : 3.0)
                : attribute.getValue();
        return Double.isFinite(value) && value > 0.0 ? value : 3.0;
    }

    private void recordSuspiciousHit(
            Player attacker,
            LivingEntity target,
            ReachState state,
            double distance,
            double allowedReach,
            long now
    ) {
        if (state.firstSuspiciousAtNanos == 0L
                || now < state.firstSuspiciousAtNanos
                || now - state.firstSuspiciousAtNanos > suspicionWindowNanos) {
            state.reset();
            state.firstSuspiciousAtNanos = now;
        }

        state.suspiciousHits++;
        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + attacker.getName()
                    + " check=" + checkName
                    + " distance=" + round(distance)
                    + " allowed=" + round(allowedReach)
                    + " hits=" + state.suspiciousHits + "/" + requiredSuspiciousHits
                    + " target=" + target.getType()
                    + " result=attack-cancelled");
        }

        if (state.suspiciousHits >= requiredSuspiciousHits && !state.flaggedThisWindow) {
            state.flaggedThisWindow = true;
            alerts.recordViolation(attacker, checkName,
                    "&7distance=&e" + round(distance)
                            + " &7allowed=&f" + round(allowedReach)
                            + " &7hits=&e" + state.suspiciousHits + "/" + requiredSuspiciousHits
                            + " &7target=&f" + target.getType());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        attackers.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        attackers.remove(event.getPlayer().getUniqueId());
    }

    public void clear() {
        attackers.clear();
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

    private static final class ReachState {
        private int suspiciousHits;
        private long firstSuspiciousAtNanos;
        private boolean flaggedThisWindow;

        private void reset() {
            suspiciousHits = 0;
            firstSuspiciousAtNanos = 0L;
            flaggedThisWindow = false;
        }
    }
}
