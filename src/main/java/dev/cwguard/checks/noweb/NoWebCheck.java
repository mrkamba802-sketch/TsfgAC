package dev.cwguard.checks.noweb;

import dev.cwguard.alerts.AlertManager;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Detects movement that is too fast for a player's bounding box to traverse
 * cobwebs. A confirmed violation is rolled back to the last safe position.
 *
 * Only server-side movement events and world collision state are used.
 * Speed potion levels and other legitimate modifiers are reflected by the
 * effective movement-speed attribute.
 */
public final class NoWebCheck implements Listener {

    private static final double DEFAULT_MOVEMENT_SPEED = 0.1;
    private static final int MAX_INTERPOLATION_STEPS = 128;
    private static final double BOX_EDGE_MARGIN = 0.025;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final double horizontalToleranceMultiplier;
    private final double entryToleranceMultiplier;
    private final double horizontalAllowance;
    private final double verticalLimit;
    private final double severeMultiplier;
    private final double severeMinimumDistance;
    private final double minimumWebTraversalFraction;
    private final double maximumMovementDistance;
    private final int requiredSuspiciousSamples;
    private final long velocityGraceNanos;
    private final long teleportGraceNanos;
    private final double maximumImpulseSpeed;
    private final double impulseDecayPerTick;
    private final double jumpHorizontalAllowance;
    private final long minimumEvidenceIntervalNanos;
    private final long maximumEvidenceGapNanos;
    private final long alertCooldownNanos;
    private final boolean setbackEnabled;

    private final boolean ignoreCreative;
    private final boolean ignoreSpectator;
    private final boolean ignoreFlight;
    private final boolean ignoreGliding;
    private final boolean ignoreRiptiding;
    private final boolean ignoreVehicles;
    private final boolean ignoreSwimming;
    private final boolean ignoreLiquids;
    private final boolean ignoreClimbing;
    private final boolean ignoreLevitation;
    private final boolean ignoreNoGravity;
    private final boolean debug;

    // PlayerMoveEvent and all lifecycle events are handled on the server thread.
    private final Map<UUID, PlayerState> players = new HashMap<>();

    public NoWebCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "NoWeb");

        this.horizontalToleranceMultiplier = positive(
                config, "horizontal-tolerance-multiplier", 1.05
        );
        this.entryToleranceMultiplier = positive(
                config, "entry-tolerance-multiplier", 1.45
        );
        this.horizontalAllowance = nonNegative(config, "horizontal-allowance", 0.005);
        this.verticalLimit = positive(config, "vertical-limit-per-tick", 0.14);
        this.severeMultiplier = positive(config, "severe-multiplier", 2.25);
        this.severeMinimumDistance = positive(
                config, "severe-minimum-web-distance", 0.35
        );
        this.minimumWebTraversalFraction = Math.min(
                0.95,
                positive(config, "minimum-web-traversal-fraction", 0.05)
        );
        this.maximumMovementDistance = positive(
                config, "maximum-movement-distance", 12.0
        );
        this.requiredSuspiciousSamples = Math.max(
                2, config.getInt("required-suspicious-samples", 2)
        );
        this.velocityGraceNanos = millis(config, "velocity-grace-ms", 500L);
        this.teleportGraceNanos = millis(config, "teleport-grace-ms", 1_000L);
        this.maximumImpulseSpeed = Math.min(
                4.0, positive(config, "maximum-impulse-speed", 2.0));
        this.impulseDecayPerTick = Math.min(
                1.0, Math.max(0.0, nonNegative(config, "impulse-decay-per-tick", 0.78)));
        this.jumpHorizontalAllowance = nonNegative(
                config, "jump-horizontal-allowance", 0.025);
        this.minimumEvidenceIntervalNanos = millis(
                config, "minimum-evidence-interval-ms", 35L
        );
        this.maximumEvidenceGapNanos = millis(
                config, "maximum-evidence-gap-ms", 350L
        );
        this.alertCooldownNanos = millis(config, "alert-cooldown-ms", 3_000L);
        this.setbackEnabled = bool(config, "setback-enabled", true);

        ConfigurationSection exemptions = config.getConfigurationSection("exemptions");
        this.ignoreCreative = bool(exemptions, "creative", true);
        this.ignoreSpectator = bool(exemptions, "spectator", true);
        this.ignoreFlight = bool(exemptions, "flight", true);
        this.ignoreGliding = bool(exemptions, "gliding", true);
        this.ignoreRiptiding = bool(exemptions, "riptiding", true);
        this.ignoreVehicles = bool(exemptions, "vehicles", true);
        this.ignoreSwimming = bool(exemptions, "swimming", true);
        this.ignoreLiquids = bool(exemptions, "liquids", true);
        this.ignoreClimbing = bool(exemptions, "climbing", true);
        this.ignoreLevitation = bool(exemptions, "levitation", true);
        this.ignoreNoGravity = bool(exemptions, "no-gravity", true);

        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = bool(debugSection, "enabled", false);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        // Teleports (including pearl teleports) are handled separately.
        if (event instanceof PlayerTeleportEvent) {
            return;
        }

        Location from = event.getFrom();
        Location to = event.getTo();
        Player player = event.getPlayer();

        if (to == null
                || from.getWorld() == null
                || to.getWorld() == null
                || !from.getWorld().getUID().equals(to.getWorld().getUID())) {
            reset(player);
            return;
        }

        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState(player)
        );
        boolean wasOnGround = state.wasOnGround;
        // Update this on every movement event, including movement outside webs,
        // so a later jump into a cobweb cannot use stale ground state.
        state.wasOnGround = player.isOnGround();

        if (!event.hasChangedPosition()) {
            // Looking around while standing still is not NoWeb evidence.
            state.resetPass();
            alerts.clearPending(player, checkName);
            return;
        }

        if (state.lastSafeLocation == null
                && locationWebResult(player, from) == WebPointResult.OUTSIDE) {
            state.lastSafeLocation = from.clone();
        }

        if (!isEligible(player)) {
            state.resetPass();
            alerts.clearPending(player, checkName);
            return;
        }

        long now = System.nanoTime();
        if (now < state.graceUntilNanos) {
            state.resetPass();
            alerts.clearPending(player, checkName);
            return;
        }

        double dx = to.getX() - from.getX();
        double dy = to.getY() - from.getY();
        double dz = to.getZ() - from.getZ();
        double horizontalDistance = Math.hypot(dx, dz);
        double totalDistance = Math.sqrt(dx * dx + dy * dy + dz * dz);

        if (totalDistance < 1.0E-5) {
            state.resetPass();
            alerts.clearPending(player, checkName);
            return;
        }

        // Extremely large discontinuities are inconclusive; normal pearl and
        // plugin teleports are separately covered by PlayerTeleportEvent.
        if (totalDistance > maximumMovementDistance) {
            state.resetPass();
            alerts.clearPending(player, checkName);
            return;
        }

        Traversal traversal = measureWebTraversal(player, from, to, totalDistance);
        if (!traversal.known()) {
            state.resetPass();
            return;
        }

        if (traversal.fraction() <= 0.0) {
            state.resetPass();
            state.lastSafeLocation = to.clone();
            alerts.clearPending(player, checkName);
            return;
        }

        WebPointResult destinationWeb = locationWebResult(player, to);
        if (traversal.fraction() < minimumWebTraversalFraction) {
            state.resetPass();
            if (destinationWeb == WebPointResult.OUTSIDE) {
                state.lastSafeLocation = to.clone();
            }
            alerts.clearPending(player, checkName);
            return;
        }

        double horizontalInWeb = horizontalDistance * traversal.fraction();
        double verticalInWeb = Math.abs(dy) * traversal.fraction();

        // Momentum on the first boundary-crossing segment is expected. Use a
        // larger allowance there, then a strict threshold once already in web.
        double entryMultiplier = state.wasInWeb ? 1.0 : entryToleranceMultiplier;
        boolean jumping = dy > 0.0 && wasOnGround;
        double maximumHorizontal = maximumHorizontalInWeb(player, state, now, jumping)
                * entryMultiplier;

        boolean horizontalViolation = horizontalInWeb > maximumHorizontal;
        boolean verticalEvidenceMature =
                state.wasInWeb || traversal.fraction() >= 0.55;
        // Weaving doubles the vanilla cobweb traversal factor for the full
        // movement vector, not only horizontal movement.
        int jumpBoostAmplifier = player.getPotionEffect(PotionEffectType.JUMP_BOOST) == null
                ? -1
                : player.getPotionEffect(PotionEffectType.JUMP_BOOST).getAmplifier();
        double effectiveVerticalLimit = NoWebMath.maximumVerticalInWeb(
                verticalLimit,
                jumpBoostAmplifier,
                player.hasPotionEffect(PotionEffectType.WEAVING)
        );
        boolean verticalViolation = verticalEvidenceMature
                && verticalInWeb > effectiveVerticalLimit;

        boolean suspicious = horizontalViolation || verticalViolation;
        boolean severe = (horizontalInWeb >= severeMinimumDistance
                    && horizontalInWeb > maximumHorizontal * severeMultiplier)
                || (verticalEvidenceMature
                    && verticalInWeb >= severeMinimumDistance
                    && verticalInWeb > effectiveVerticalLimit * severeMultiplier);

        state.wasInWeb = true;

        if (!suspicious) {
            state.suspiciousSamples = 0;
            state.lastEvidenceNanos = 0L;
            alerts.clearPending(player, checkName);
            return;
        }

        if (now - state.lastEvidenceNanos < minimumEvidenceIntervalNanos) {
            return;
        }
        if (state.lastEvidenceNanos == 0L
                || now - state.lastEvidenceNanos > maximumEvidenceGapNanos) {
            state.suspiciousSamples = 0;
        }

        state.lastEvidenceNanos = now;
        state.suspiciousSamples++;

        if (!severe && state.suspiciousSamples < requiredSuspiciousSamples) {
            return;
        }

        // Setback is applied on every confirmed excessive movement, even while
        // alert cooldown is active. Thus an active bypass cannot walk through
        // the web just because its chat alert is rate-limited.
        Location rollback = findRollbackLocation(player, state, from);
        if (setbackEnabled && rollback != null) {
            event.setTo(rollback.clone());
            state.lastSafeLocation = rollback.clone();
        }

        state.suspiciousSamples = 0;
        state.lastEvidenceNanos = 0L;
        state.wasInWeb = false;

        if (now - state.lastAlertNanos >= alertCooldownNanos) {
            state.violations = alerts.recordViolation(player, checkName,
                    "&7horizontal=&e" + String.format(java.util.Locale.ROOT, "%.3f", horizontalInWeb)
                            + " &7limit=&f" + String.format(java.util.Locale.ROOT, "%.3f", maximumHorizontal)
                            + " &7vertical=&e" + String.format(java.util.Locale.ROOT, "%.3f", verticalInWeb)
                            + " &7web=&f" + String.format(java.util.Locale.ROOT, "%.2f", traversal.fraction() * 100.0) + "%");
            state.lastAlertNanos = now;
        }

        if (debug) {
            plugin.getLogger().info(
                    "[CWguard debug] " + player.getName()
                            + " check=" + checkName
                            + " vl=" + state.violations
                            + " webFraction=" + traversal.fraction()
                            + " horizontalInWeb=" + horizontalInWeb
                            + " verticalInWeb=" + verticalInWeb
                            + " maxVertical=" + effectiveVerticalLimit
                            + " maxHorizontal=" + maximumHorizontal
                            + " movementAttribute=" + movementSpeedAttribute(player)
                            + " sprinting=" + player.isSprinting()
                            + " weaving=" + player.hasPotionEffect(PotionEffectType.WEAVING)
                            + " jumpBoost=" + (player.getPotionEffect(PotionEffectType.JUMP_BOOST) == null
                                    ? 0 : player.getPotionEffect(PotionEffectType.JUMP_BOOST).getAmplifier() + 1)
                            + " jumping=" + jumping
                            + " velocityImpulse=" + remainingVelocityImpulse(state, now)
                            + " setback=" + (setbackEnabled && rollback != null)
            );
        }
    }

    private Location findRollbackLocation(
            Player player,
            PlayerState state,
            Location from
    ) {
        Location safe = state.lastSafeLocation;
        if (safe != null
                && safe.getWorld() != null
                && safe.getWorld().getUID().equals(player.getWorld().getUID())
                && locationWebResult(player, safe) == WebPointResult.OUTSIDE) {
            return safe.clone();
        }

        // If the player joined or was teleported into a web, the check may not
        // have a previous safe point yet. In that case, only move back to the
        // start of this attempted movement; do not guess another location.
        if (locationWebResult(player, from) == WebPointResult.OUTSIDE) {
            return from.clone();
        }

        return null;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        PlayerState state = players.computeIfAbsent(
                event.getPlayer().getUniqueId(), ignored -> new PlayerState(event.getPlayer())
        );
        state.resetPass();
        state.clearVelocityImpulse();
        state.lastSafeLocation = null;
        state.graceUntilNanos = System.nanoTime() + teleportGraceNanos;
        alerts.clearPending(event.getPlayer(), checkName);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVelocity(PlayerVelocityEvent event) {
        Player player = event.getPlayer();
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState(player)
        );
        state.resetPass();

        Vector velocity = event.getVelocity();
        double horizontalImpulse = Math.hypot(velocity.getX(), velocity.getZ());
        if (Double.isFinite(horizontalImpulse) && horizontalImpulse > 0.05) {
            state.lastVelocityXZ = Math.min(maximumImpulseSpeed, horizontalImpulse);
            state.lastVelocityNanos = System.nanoTime();
        } else {
            state.clearVelocityImpulse();
        }
        // Knockback remains checked: predicted cobweb response is added to the
        // movement budget instead of exempting the player for the grace window.
        alerts.clearPending(player, checkName);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        reset(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        players.remove(event.getPlayer().getUniqueId());
    }

    public void clear() {
        players.clear();
    }

    private Traversal measureWebTraversal(
            Player player,
            Location from,
            Location to,
            double totalDistance
    ) {
        BoundingBox current = player.getBoundingBox();
        Location currentLocation = player.getLocation();

        double minOffsetX = current.getMinX() - currentLocation.getX() + BOX_EDGE_MARGIN;
        double maxOffsetX = current.getMaxX() - currentLocation.getX() - BOX_EDGE_MARGIN;
        double minOffsetY = current.getMinY() - currentLocation.getY() + BOX_EDGE_MARGIN;
        double maxOffsetY = current.getMaxY() - currentLocation.getY() - BOX_EDGE_MARGIN;
        double minOffsetZ = current.getMinZ() - currentLocation.getZ() + BOX_EDGE_MARGIN;
        double maxOffsetZ = current.getMaxZ() - currentLocation.getZ() - BOX_EDGE_MARGIN;

        int steps = Math.max(1, (int) Math.ceil(totalDistance / 0.10));
        if (steps > MAX_INTERPOLATION_STEPS) {
            return Traversal.UNKNOWN;
        }

        int inside = 0;
        World world = from.getWorld();

        for (int step = 0; step <= steps; step++) {
            double t = (double) step / steps;
            double x = from.getX() + (to.getX() - from.getX()) * t;
            double y = from.getY() + (to.getY() - from.getY()) * t;
            double z = from.getZ() + (to.getZ() - from.getZ()) * t;

            WebPointResult result = intersectsWeb(
                    world,
                    x + minOffsetX,
                    y + minOffsetY,
                    z + minOffsetZ,
                    x + maxOffsetX,
                    y + maxOffsetY,
                    z + maxOffsetZ
            );
            if (result == WebPointResult.UNKNOWN) {
                return Traversal.UNKNOWN;
            }
            if (result == WebPointResult.INSIDE) {
                inside++;
            }
        }

        return new Traversal(true, inside / (double) (steps + 1));
    }

    private WebPointResult locationWebResult(Player player, Location location) {
        BoundingBox current = player.getBoundingBox();
        Location currentLocation = player.getLocation();

        double minOffsetX = current.getMinX() - currentLocation.getX() + BOX_EDGE_MARGIN;
        double maxOffsetX = current.getMaxX() - currentLocation.getX() - BOX_EDGE_MARGIN;
        double minOffsetY = current.getMinY() - currentLocation.getY() + BOX_EDGE_MARGIN;
        double maxOffsetY = current.getMaxY() - currentLocation.getY() - BOX_EDGE_MARGIN;
        double minOffsetZ = current.getMinZ() - currentLocation.getZ() + BOX_EDGE_MARGIN;
        double maxOffsetZ = current.getMaxZ() - currentLocation.getZ() - BOX_EDGE_MARGIN;

        return intersectsWeb(
                location.getWorld(),
                location.getX() + minOffsetX,
                location.getY() + minOffsetY,
                location.getZ() + minOffsetZ,
                location.getX() + maxOffsetX,
                location.getY() + maxOffsetY,
                location.getZ() + maxOffsetZ
        );
    }

    private WebPointResult intersectsWeb(
            World world,
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ
    ) {
        int startX = floor(minX + 1.0E-5);
        int endX = floor(maxX - 1.0E-5);
        int startY = floor(minY + 1.0E-5);
        int endY = floor(maxY - 1.0E-5);
        int startZ = floor(minZ + 1.0E-5);
        int endZ = floor(maxZ - 1.0E-5);

        for (int x = startX; x <= endX; x++) {
            for (int z = startZ; z <= endZ; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                    return WebPointResult.UNKNOWN;
                }
                for (int y = startY; y <= endY; y++) {
                    if (y < world.getMinHeight() || y >= world.getMaxHeight()) {
                        continue;
                    }
                    if (world.getBlockAt(x, y, z).getType() == Material.COBWEB) {
                        return WebPointResult.INSIDE;
                    }
                }
            }
        }
        return WebPointResult.OUTSIDE;
    }

    private double maximumHorizontalInWeb(
            Player player,
            PlayerState state,
            long now,
            boolean jumping
    ) {
        return NoWebMath.maximumHorizontalInWeb(
                movementSpeedAttribute(player),
                player.isSprinting(),
                player.hasPotionEffect(PotionEffectType.WEAVING),
                jumping,
                remainingVelocityImpulse(state, now),
                horizontalToleranceMultiplier,
                horizontalAllowance,
                jumpHorizontalAllowance
        );
    }

    private double remainingVelocityImpulse(PlayerState state, long now) {
        if (state.lastVelocityNanos == 0L || now < state.lastVelocityNanos
                || now - state.lastVelocityNanos > velocityGraceNanos) {
            state.clearVelocityImpulse();
            return 0.0;
        }

        double elapsedTicks = (now - state.lastVelocityNanos) / 50_000_000.0;
        return NoWebMath.decayedImpulse(
                state.lastVelocityXZ, elapsedTicks, impulseDecayPerTick);
    }

    /**
     * Bukkit's effective attribute includes vanilla Speed potion modifiers for
     * every amplifier, plus legitimate attribute modifiers from server plugins.
     */
    private double movementSpeedAttribute(Player player) {
        AttributeInstance attribute = player.getAttribute(Attribute.MOVEMENT_SPEED);
        if (attribute == null || !Double.isFinite(attribute.getValue())) {
            return DEFAULT_MOVEMENT_SPEED;
        }
        return Math.max(0.0, attribute.getValue());
    }

    private boolean isEligible(Player player) {
        GameMode mode = player.getGameMode();

        if (ignoreCreative && mode == GameMode.CREATIVE) return false;
        if (ignoreSpectator && mode == GameMode.SPECTATOR) return false;
        if (player.isDead() || player.isSleeping()) return false;
        if (ignoreFlight && (player.getAllowFlight() || player.isFlying())) return false;
        if (ignoreGliding && player.isGliding()) return false;
        if (ignoreRiptiding && player.isRiptiding()) return false;
        if (ignoreVehicles && player.isInsideVehicle()) return false;
        if (ignoreSwimming && player.isSwimming()) return false;
        if (ignoreLiquids && (player.isInWater() || player.isInLava())) return false;
        if (ignoreClimbing && player.isClimbing()) return false;
        if (ignoreNoGravity && !player.hasGravity()) return false;
        if (ignoreLevitation && player.hasPotionEffect(PotionEffectType.LEVITATION)) return false;

        return true;
    }

    private void reset(Player player) {
        PlayerState state = players.remove(player.getUniqueId());
        alerts.clearPending(player, checkName);
        if (state != null) {
            state.resetPass();
        }
    }

    private static double nonNegative(
            ConfigurationSection section,
            String path,
            double fallback
    ) {
        double value = section.getDouble(path, fallback);
        return Double.isFinite(value) && value >= 0.0 ? value : fallback;
    }

    private static double positive(
            ConfigurationSection section,
            String path,
            double fallback
    ) {
        double value = section.getDouble(path, fallback);
        return Double.isFinite(value) && value > 0.0 ? value : fallback;
    }

    private static boolean bool(
            ConfigurationSection section,
            String path,
            boolean fallback
    ) {
        return section == null ? fallback : section.getBoolean(path, fallback);
    }

    private static long millis(
            ConfigurationSection section,
            String path,
            long fallback
    ) {
        long value = section.getLong(path, fallback);
        return Math.max(0L, value) * 1_000_000L;
    }

    private static int floor(double value) {
        return (int) Math.floor(value);
    }

    private enum WebPointResult {
        INSIDE,
        OUTSIDE,
        UNKNOWN
    }

    private record Traversal(boolean known, double fraction) {
        private static final Traversal UNKNOWN = new Traversal(false, 0.0);
    }

    private static final class PlayerState {
        private int violations;
        private int suspiciousSamples;
        private long lastEvidenceNanos;
        private long graceUntilNanos;
        private long lastAlertNanos;
        private boolean wasInWeb;
        private boolean wasOnGround;
        private double lastVelocityXZ;
        private long lastVelocityNanos;
        private Location lastSafeLocation;

        private PlayerState(Player player) {
            this.wasOnGround = player.isOnGround();
        }

        private void clearVelocityImpulse() {
            lastVelocityXZ = 0.0;
            lastVelocityNanos = 0L;
        }

        private void resetPass() {
            suspiciousSamples = 0;
            lastEvidenceNanos = 0L;
            wasInWeb = false;
        }
    }
}