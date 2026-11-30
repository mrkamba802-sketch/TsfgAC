package dev.tsfgac.checks.noweb;

import dev.tsfgac.alerts.AlertManager;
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

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Detects excessive movement while a player's bounding box traverses cobwebs.
 *
 * Uses server-side PlayerMoveEvent positions and interpolates the swept player
 * box so a fast pass through a web cannot be missed just because the player
 * ended the movement packet outside the block.
 *
 * Speed effects are accounted for through the effective movement-speed
 * attribute, which includes vanilla Speed potion modifiers of any amplifier.
 * Teleports and externally applied velocity get short grace periods.
 */
public final class NoWebCheck implements Listener {

    private static final double WEB_HORIZONTAL_FACTOR = 0.25;
    private static final double VANILLA_SPEED_TO_BLOCKS_PER_TICK = 2.16;
    private static final double DEFAULT_MOVEMENT_SPEED = 0.1;
    private static final int MAX_INTERPOLATION_STEPS = 96;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final double horizontalToleranceMultiplier;
    private final double horizontalAllowance;
    private final double verticalLimit;
    private final double severeMultiplier;
    private final double severeMinimumDistance;
    private final double maximumMovementDistance;
    private final int requiredSuspiciousSamples;
    private final long velocityGraceNanos;
    private final long teleportGraceNanos;
    private final long minimumEvidenceIntervalNanos;
    private final long maximumEvidenceGapNanos;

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
                config, "horizontal-tolerance-multiplier", 1.25
        );
        this.horizontalAllowance = nonNegative(config, "horizontal-allowance", 0.035);
        this.verticalLimit = positive(config, "vertical-limit-per-tick", 0.16);
        this.severeMultiplier = positive(config, "severe-multiplier", 2.75);
        this.severeMinimumDistance = positive(config, "severe-minimum-web-distance", 0.60);
        this.maximumMovementDistance = positive(config, "maximum-movement-distance", 8.0);
        this.requiredSuspiciousSamples = Math.max(
                2, config.getInt("required-suspicious-samples", 2)
        );
        this.velocityGraceNanos = millis(config, "velocity-grace-ms", 400L);
        this.teleportGraceNanos = millis(config, "teleport-grace-ms", 900L);
        this.minimumEvidenceIntervalNanos = millis(
                config, "minimum-evidence-interval-ms", 35L
        );
        this.maximumEvidenceGapNanos = millis(
                config, "maximum-evidence-gap-ms", 350L
        );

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

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (event instanceof PlayerTeleportEvent) {
            return;
        }

        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null
                || from.getWorld() == null
                || to.getWorld() == null
                || !from.getWorld().getUID().equals(to.getWorld().getUID())) {
            reset(event.getPlayer());
            return;
        }

        Player player = event.getPlayer();
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState()
        );

        if (!isEligible(player)) {
            state.resetPass();
            return;
        }

        long now = System.nanoTime();
        if (now < state.graceUntilNanos) {
            state.resetPass();
            return;
        }

        double dx = to.getX() - from.getX();
        double dy = to.getY() - from.getY();
        double dz = to.getZ() - from.getZ();
        double horizontalDistance = Math.hypot(dx, dz);
        double totalDistance = Math.sqrt(dx * dx + dy * dy + dz * dz);

        if (totalDistance < 1.0E-5) {
            return;
        }

        // Very large discontinuities are inconclusive (teleport/plugin correction,
        // lag spike, or a movement path too large to interpolate safely).
        if (totalDistance > maximumMovementDistance) {
            state.resetPass();
            return;
        }

        Traversal traversal = measureWebTraversal(player, from, to, totalDistance);
        if (!traversal.known()) {
            state.resetPass();
            return;
        }

        if (traversal.fraction() <= 0.0) {
            state.resetPass();
            return;
        }

        double horizontalInWeb = horizontalDistance * traversal.fraction();
        double verticalInWeb = Math.abs(dy) * traversal.fraction();

        double maximumHorizontal = maximumHorizontalInWeb(player);
        boolean horizontalViolation = horizontalInWeb
                > maximumHorizontal;
        // The first movement segment entering a web may still contain momentum
        // from the approach. Require the player to already be in the web, or for
        // most of the swept path to be web-covered, before using vertical speed.
        boolean verticalEvidenceMature = state.wasInWeb || traversal.fraction() >= 0.45;
        boolean verticalViolation = verticalEvidenceMature
                && verticalInWeb > verticalLimit;

        boolean suspicious = horizontalViolation || verticalViolation;
        boolean severe = (horizontalInWeb >= severeMinimumDistance
                    && horizontalInWeb > maximumHorizontal * severeMultiplier)
                || (verticalEvidenceMature
                    && verticalInWeb >= severeMinimumDistance
                    && verticalInWeb > verticalLimit * severeMultiplier);

        state.wasInWeb = true;

        if (!suspicious) {
            state.suspiciousSamples = 0;
            state.lastEvidenceNanos = 0L;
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

        state.violations++;
        alerts.alert(player, checkName, state.violations);
        state.suspiciousSamples = 0;
        state.lastEvidenceNanos = 0L;

        if (debug) {
            plugin.getLogger().info(
                    "[CWguard debug] " + player.getName()
                            + " check=" + checkName
                            + " vl=" + state.violations
                            + " webFraction=" + traversal.fraction()
                            + " horizontalInWeb=" + horizontalInWeb
                            + " verticalInWeb=" + verticalInWeb
                            + " maxHorizontal=" + maximumHorizontal
                            + " movementAttribute=" + movementSpeedAttribute(player)
            );
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        PlayerState state = players.computeIfAbsent(
                event.getPlayer().getUniqueId(), ignored -> new PlayerState()
        );
        state.resetPass();
        state.graceUntilNanos = System.nanoTime() + teleportGraceNanos;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVelocity(PlayerVelocityEvent event) {
        PlayerState state = players.computeIfAbsent(
                event.getPlayer().getUniqueId(), ignored -> new PlayerState()
        );
        state.resetPass();
        state.graceUntilNanos = System.nanoTime() + velocityGraceNanos;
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

        double minOffsetX = current.getMinX() - currentLocation.getX();
        double maxOffsetX = current.getMaxX() - currentLocation.getX();
        double minOffsetY = current.getMinY() - currentLocation.getY();
        double maxOffsetY = current.getMaxY() - currentLocation.getY();
        double minOffsetZ = current.getMinZ() - currentLocation.getZ();
        double maxOffsetZ = current.getMaxZ() - currentLocation.getZ();

        int steps = Math.max(1, (int) Math.ceil(totalDistance / 0.10));
        if (steps > MAX_INTERPOLATION_STEPS) {
            return Traversal.UNKNOWN;
        }

        int inside = 0;
        World world = from.getWorld();

        for (int step = 1; step <= steps; step++) {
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

        return new Traversal(true, inside / (double) steps);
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

    private double maximumHorizontalInWeb(Player player) {
        double sprintMultiplier = player.isSprinting() ? 1.30 : 1.0;
        return movementSpeedAttribute(player)
                * VANILLA_SPEED_TO_BLOCKS_PER_TICK
                * sprintMultiplier
                * WEB_HORIZONTAL_FACTOR
                * horizontalToleranceMultiplier
                + horizontalAllowance;
    }

    /**
     * Bukkit's effective attribute includes vanilla Speed potion modifiers for
     * every amplifier, plus other legitimate attribute modifiers from plugins.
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
        PlayerState state = players.get(player.getUniqueId());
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
        private boolean wasInWeb;

        private void resetPass() {
            suspiciousSamples = 0;
            lastEvidenceNanos = 0L;
            wasInWeb = false;
        }
    }
}