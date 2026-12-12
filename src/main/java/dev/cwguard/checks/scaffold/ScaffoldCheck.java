package dev.cwguard.checks.scaffold;

import dev.cwguard.alerts.AlertManager;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Conservative Scaffold detector.
 *
 * It only intervenes after a consecutive sequence of fast placements near
 * the player's feet, while the player is moving, not sneaking, and looking
 * well away from the support block being used. The confirming placement is
 * cancelled and the player is returned to the location saved before the
 * suspicious sequence began.
 */
public final class ScaffoldCheck implements Listener {
    private static final long DEFAULT_WINDOW_NANOS = 1_400_000_000L;
    private static final long MOTION_FRESHNESS_NANOS = 300_000_000L;
    private static final long SETBACK_COOLDOWN_NANOS = 900_000_000L;
    private static final long PLACEMENT_CANCEL_WINDOW_NANOS = 1_000_000_000L;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final int requiredPlacements;
    private final long evidenceWindowNanos;
    private final double maximumHorizontalDistance;
    private final double minimumFeetGap;
    private final double maximumFeetGap;
    private final double minimumForwardProjection;
    private final double maximumForwardProjection;
    private final double maximumLateralOffset;
    private final double minimumHorizontalMotion;
    private final double maximumPitch;
    private final double minimumViewAngle;
    private final boolean setbackEnabled;
    private final boolean debug;

    private final Map<UUID, PlayerState> states = new HashMap<>();

    public ScaffoldCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "Scaffold");
        this.requiredPlacements = clamp(config.getInt("required-placements", 6), 5, 12);
        this.evidenceWindowNanos = millis(
                config, "evidence-window-ms", DEFAULT_WINDOW_NANOS / 1_000_000L);
        this.maximumHorizontalDistance = bounded(
                config, "maximum-horizontal-distance", 1.35, 0.6, 2.0);
        this.minimumFeetGap = bounded(config, "minimum-feet-gap", -0.15, -0.5, 0.0);
        this.maximumFeetGap = bounded(config, "maximum-feet-gap", 1.05, 0.25, 1.8);
        this.minimumForwardProjection = bounded(
                config, "minimum-forward-projection", -0.05, -0.5, 0.5);
        this.maximumForwardProjection = bounded(
                config, "maximum-forward-projection", 1.30, 0.5, 2.0);
        this.maximumLateralOffset = bounded(
                config, "maximum-lateral-offset", 0.85, 0.2, 1.5);
        this.minimumHorizontalMotion = bounded(
                config, "minimum-horizontal-motion", 0.08, 0.02, 0.3);
        this.maximumPitch = bounded(config, "maximum-pitch", 52.0, 15.0, 75.0);
        this.minimumViewAngle = bounded(
                config, "minimum-view-angle-degrees", 55.0, 25.0, 85.0);
        this.setbackEnabled = config.getBoolean("setback-enabled", true);
        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = debugSection != null && debugSection.getBoolean("enabled", false);

        for (Player player : plugin.getServer().getOnlinePlayers()) {
            seed(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (event.getTo() == null) {
            return;
        }

        Player player = event.getPlayer();
        PlayerState state = states.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState());
        Location from = event.getFrom();
        Location to = event.getTo();

        if (!from.getWorld().equals(to.getWorld())) {
            reset(state);
            state.worldId = to.getWorld().getUID();
            return;
        }

        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        double distance = Math.hypot(dx, dz);
        if (distance >= 0.015 && distance < 1.5) {
            state.motionX = dx / distance;
            state.motionZ = dz / distance;
            state.motionDistance = distance;
            state.lastMotionNanos = System.nanoTime();
        }

        // Save the position before this move while it is still known to be
        // supported. This gives setback a stable anchor rather than guessing
        // a position after the suspicious sequence has already begun.
        if (player.getGameMode() == GameMode.SURVIVAL
                && player.isOnGround()
                && isSafeEnvironment(player)) {
            state.lastSafeLocation = from.clone();
            state.worldId = player.getWorld().getUID();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!event.canBuild()) {
            return;
        }

        Player player = event.getPlayer();
        if (!isEligible(player)) {
            resetSequence(player.getUniqueId());
            return;
        }

        Block against = event.getBlockAgainst();
        if (against == null) {
            resetSequence(player.getUniqueId());
            return;
        }

        long now = System.nanoTime();
        PlayerState state = states.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState());

        if (state.blockedUntilNanos != 0L && now < state.blockedUntilNanos) {
            event.setCancelled(true);
            return;
        }
        if (state.lastSetbackNanos != 0L
                && now >= state.lastSetbackNanos
                && now - state.lastSetbackNanos < SETBACK_COOLDOWN_NANOS) {
            return;
        }

        Vector motion = getRecentMotion(player, state, now);
        double horizontalMotion = motion.getX() == 0.0 && motion.getZ() == 0.0
                ? 0.0
                : Math.max(
                        Math.hypot(player.getVelocity().getX(), player.getVelocity().getZ()),
                        state.lastMotionNanos > 0L && now - state.lastMotionNanos
                                <= MOTION_FRESHNESS_NANOS ? state.motionDistance : 0.0
                );

        boolean candidate = false;
        double horizontalDistance = Double.POSITIVE_INFINITY;
        double feetGap = Double.POSITIVE_INFINITY;
        double forwardProjection = Double.NEGATIVE_INFINITY;
        double lateralOffset = Double.POSITIVE_INFINITY;
        double viewAngle = 0.0;

        if (motion.lengthSquared() > 0.0) {
            Location location = player.getLocation();
            double relativeX = event.getBlockPlaced().getX() + 0.5 - location.getX();
            double relativeZ = event.getBlockPlaced().getZ() + 0.5 - location.getZ();
            horizontalDistance = Math.hypot(relativeX, relativeZ);
            feetGap = location.getY() - (event.getBlockPlaced().getY() + 1.0);
            forwardProjection = relativeX * motion.getX() + relativeZ * motion.getZ();
            lateralOffset = relativeX * -motion.getZ() + relativeZ * motion.getX();

            viewAngle = angleToBlock(player.getEyeLocation(), against);
            candidate = ScaffoldMath.isSuspiciousPlacement(
                    horizontalDistance,
                    feetGap,
                    forwardProjection,
                    lateralOffset,
                    horizontalMotion,
                    location.getPitch(),
                    viewAngle,
                    player.isSneaking(),
                    maximumHorizontalDistance,
                    minimumFeetGap,
                    maximumFeetGap,
                    minimumForwardProjection,
                    maximumForwardProjection,
                    maximumLateralOffset,
                    minimumHorizontalMotion,
                    maximumPitch,
                    minimumViewAngle
            );
        }

        state.evidence.prune(now, evidenceWindowNanos);
        boolean firstCandidate = state.evidence.size() == 0;
        if (firstCandidate && candidate) {
            Location anchor = state.lastSafeLocation;
            if (anchor == null || anchor.getWorld() == null
                    || !anchor.getWorld().getUID().equals(player.getWorld().getUID())) {
                anchor = player.getLocation().clone();
            }
            state.sequenceOrigin = anchor.clone();
        }

        boolean confirmed = state.evidence.observe(
                candidate, now, requiredPlacements, evidenceWindowNanos
        );
        if (!candidate) {
            state.sequenceOrigin = null;
            return;
        }

        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + player.getName()
                    + " check=" + checkName
                    + " candidate=" + state.evidence.size() + "/" + requiredPlacements
                    + " pitch=" + round(player.getLocation().getPitch())
                    + " viewAngle=" + round(viewAngle)
                    + " distance=" + round(horizontalDistance)
                    + " feetGap=" + round(feetGap));
        }

        if (!confirmed) {
            return;
        }

        // Cancel only the placement that completes a long, consistent pattern.
        event.setCancelled(true);
        Location setback = state.sequenceOrigin != null
                ? state.sequenceOrigin.clone()
                : state.lastSafeLocation != null
                    ? state.lastSafeLocation.clone()
                    : player.getLocation().clone();

        if (setbackEnabled
                && setback.getWorld() != null
                && setback.getWorld().getUID().equals(player.getWorld().getUID())
                && setback.distanceSquared(player.getLocation()) <= 36.0) {
            player.teleport(setback, PlayerTeleportEvent.TeleportCause.PLUGIN);
            player.setVelocity(new Vector());
            player.setFallDistance(0.0f);
        }

        state.lastSetbackNanos = now;
        state.blockedUntilNanos = now + PLACEMENT_CANCEL_WINDOW_NANOS;
        String evidence = "placements=" + requiredPlacements
                + " &7| window=" + round(evidenceWindowNanos / 1_000_000.0) + "ms"
                + " &7| view-angle=" + round(viewAngle)
                + " &7| pitch=" + round(player.getLocation().getPitch())
                + " &7| horizontal-distance=" + round(horizontalDistance)
                + " &7| feet-gap=" + round(feetGap)
                + " &7| setback=" + setbackEnabled;
        alerts.recordViolation(player, checkName, evidence);

        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + player.getName()
                    + " check=" + checkName
                    + " confirmed=true placement-cancelled=true setback=" + setbackEnabled);
        }

        state.evidence.reset();
        state.sequenceOrigin = null;
        state.lastSafeLocation = setback.clone();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        seed(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTeleport(PlayerTeleportEvent event) {
        resetSequence(event.getPlayer().getUniqueId());
        PlayerState state = states.get(event.getPlayer().getUniqueId());
        if (state != null) {
            state.lastSafeLocation = event.getTo() == null ? null : event.getTo().clone();
            state.worldId = event.getPlayer().getWorld().getUID();
            state.lastMotionNanos = 0L;
            state.blockedUntilNanos = 0L;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        seed(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        states.remove(event.getPlayer().getUniqueId());
    }

    private Vector getRecentMotion(Player player, PlayerState state, long now) {
        Vector velocity = player.getVelocity();
        double velocityLength = Math.hypot(velocity.getX(), velocity.getZ());
        if (velocityLength >= minimumHorizontalMotion) {
            return new Vector(velocity.getX() / velocityLength, 0.0,
                    velocity.getZ() / velocityLength);
        }
        if (state.lastMotionNanos == 0L
                || now < state.lastMotionNanos
                || now - state.lastMotionNanos > MOTION_FRESHNESS_NANOS
                || state.motionDistance < minimumHorizontalMotion) {
            return new Vector();
        }
        return new Vector(state.motionX, 0.0, state.motionZ);
    }

    private boolean isEligible(Player player) {
        return player.getGameMode() == GameMode.SURVIVAL
                && !player.isDead()
                && !player.isSleeping()
                && !player.getAllowFlight()
                && !player.isFlying()
                && !player.isInsideVehicle()
                && !player.isGliding()
                && !player.isSwimming()
                && !player.isRiptiding()
                && !player.isInWater()
                && !player.isInLava()
                && !player.isClimbing()
                && player.getActivePotionEffects().isEmpty()
                && !touchesSpecialBlock(player);
    }

    private boolean isSafeEnvironment(Player player) {
        return !player.isDead()
                && !player.isSleeping()
                && !player.isInsideVehicle()
                && !player.isGliding()
                && !player.isSwimming()
                && !player.isRiptiding()
                && !player.isInWater()
                && !player.isInLava()
                && !player.isClimbing()
                && !touchesSpecialBlock(player);
    }

    private boolean touchesSpecialBlock(Player player) {
        BoundingBox box = player.getBoundingBox();
        int minX = floor(box.getMinX() + 1.0E-5);
        int maxX = floor(box.getMaxX() - 1.0E-5);
        int minY = floor(box.getMinY() + 1.0E-5);
        int maxY = floor(box.getMaxY() - 1.0E-5);
        int minZ = floor(box.getMinZ() + 1.0E-5);
        int maxZ = floor(box.getMaxZ() - 1.0E-5);
        var world = player.getWorld();

        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (y < world.getMinHeight() || y >= world.getMaxHeight()
                            || !world.isChunkLoaded(x >> 4, z >> 4)) {
                        return true;
                    }
                    if (isSpecialBlockType(world.getBlockAt(x, y, z).getType().name())) {
                        return true;
                    }
                }
            }
        }

        int supportY = floor(box.getMinY() - 0.01);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (supportY < world.getMinHeight() || supportY >= world.getMaxHeight()
                        || !world.isChunkLoaded(x >> 4, z >> 4)) {
                    return true;
                }
                if (isSpecialBlockType(world.getBlockAt(x, supportY, z).getType().name())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isSpecialBlockType(String type) {
        return type.equals("COBWEB")
                || type.equals("SCAFFOLDING")
                || type.equals("BUBBLE_COLUMN")
                || type.equals("HONEY_BLOCK")
                || type.equals("SLIME_BLOCK")
                || type.equals("SWEET_BERRY_BUSH")
                || type.equals("POWDER_SNOW")
                || type.equals("SOUL_SAND")
                || type.equals("SOUL_SOIL")
                || type.equals("ICE")
                || type.equals("PACKED_ICE")
                || type.equals("BLUE_ICE")
                || type.equals("FROSTED_ICE")
                || type.equals("MAGMA_BLOCK")
                || type.equals("NETHER_PORTAL")
                || type.equals("END_PORTAL")
                || type.equals("END_GATEWAY")
                || type.equals("VINE")
                || type.endsWith("_LADDER")
                || type.endsWith("_VINES");
    }

    private double angleToBlock(Location eye, Block block) {
        Vector target = block.getLocation().add(0.5, 0.5, 0.5).toVector()
                .subtract(eye.toVector());
        if (target.lengthSquared() < 1.0E-8) {
            return 0.0;
        }
        Vector look = eye.getDirection().normalize();
        double cosine = Math.max(-1.0, Math.min(1.0, look.dot(target.normalize())));
        return Math.toDegrees(Math.acos(cosine));
    }

    private void seed(Player player) {
        PlayerState state = states.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState());
        reset(state);
        state.worldId = player.getWorld().getUID();
        if (player.getGameMode() == GameMode.SURVIVAL
                && player.isOnGround() && isSafeEnvironment(player)) {
            state.lastSafeLocation = player.getLocation().clone();
        }
    }

    private void resetSequence(UUID playerId) {
        PlayerState state = states.get(playerId);
        if (state != null) {
            state.evidence.reset();
            state.sequenceOrigin = null;
        }
    }

    private void reset(PlayerState state) {
        state.evidence.reset();
        state.sequenceOrigin = null;
        state.motionX = 0.0;
        state.motionZ = 0.0;
        state.motionDistance = 0.0;
        state.lastMotionNanos = 0L;
        state.lastSetbackNanos = 0L;
        state.blockedUntilNanos = 0L;
    }

    public void clear() {
        states.clear();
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
        return Math.max(50L, config.getLong(path, fallback)) * 1_000_000L;
    }

    private static int floor(double value) {
        return (int) Math.floor(value);
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static final class PlayerState {
        private final ScaffoldEvidenceTracker evidence = new ScaffoldEvidenceTracker();
        private UUID worldId;
        private Location lastSafeLocation;
        private Location sequenceOrigin;
        private double motionX;
        private double motionZ;
        private double motionDistance;
        private long lastMotionNanos;
        private long lastSetbackNanos;
        private long blockedUntilNanos;
    }
}
