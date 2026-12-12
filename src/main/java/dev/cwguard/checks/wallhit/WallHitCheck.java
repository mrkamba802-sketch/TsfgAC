package dev.cwguard.checks.wallhit;

import dev.cwguard.alerts.AlertManager;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Prevents direct melee damage when all sampled paths to the target hitbox
 * are occluded by block collision shapes. The first blocked hit is cancelled;
 * alerts require repeated blocked attempts within a short time window.
 */
public final class WallHitCheck implements Listener {

    private static final double DEFAULT_RAY_END_PADDING = 0.025;
    private static final double DEFAULT_MAX_CHECK_DISTANCE = 6.0;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final int requiredBlockedHits;
    private final long suspicionWindowNanos;
    private final double rayEndPadding;
    private final double maximumCheckDistance;
    private final boolean ignoreSpectator;
    private final boolean debug;

    private final Map<UUID, AttackerState> attackers = new HashMap<>();

    public WallHitCheck(JavaPlugin plugin, ConfigurationSection config, AlertManager alerts) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "WallHit");
        this.requiredBlockedHits = Math.max(2, Math.min(10,
                config.getInt("required-blocked-hits", 3)));
        this.suspicionWindowNanos = Math.max(250L, Math.min(10_000L,
                config.getLong("suspicion-window-ms", 2_000L))) * 1_000_000L;
        this.rayEndPadding = bounded(config, "ray-end-padding",
                DEFAULT_RAY_END_PADDING, 0.01, 0.12);
        this.maximumCheckDistance = bounded(config, "maximum-check-distance",
                DEFAULT_MAX_CHECK_DISTANCE, 3.0, 12.0);

        ConfigurationSection exemptions = config.getConfigurationSection("exemptions");
        this.ignoreSpectator = exemptions == null || exemptions.getBoolean("spectator", true);
        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = debugSection != null && debugSection.getBoolean("enabled", false);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityDamage(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player attacker)
                || !(event.getEntity() instanceof LivingEntity target)
                || event.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK
                || target == attacker
                || attacker.isDead()
                || target.isDead()
                || !attacker.getWorld().equals(target.getWorld())
                || (ignoreSpectator && attacker.getGameMode() == GameMode.SPECTATOR)) {
            return;
        }

        AttackerState state = attackers.computeIfAbsent(
                attacker.getUniqueId(), ignored -> new AttackerState());
        long worldTick = attacker.getWorld().getGameTime();

        // Preserve vanilla sword sweep damage to nearby secondary entities
        // when the primary target was visible and the sweep conditions matched.
        if (isSweepCollateral(attacker, target, state, worldTick)) {
            return;
        }

        LineOfSightResult visibility = lineOfSightToHitbox(attacker, target);
        if (visibility == LineOfSightResult.CLEAR) {
            state.resetBlockedSequence();
            rememberSweepPrimary(attacker, target, event, state, worldTick);
            return;
        }
        if (visibility == LineOfSightResult.INCONCLUSIVE) {
            return;
        }

        // Block damage immediately. Repeated evidence is required only for an alert.
        event.setCancelled(true);
        recordBlockedHit(attacker, target, state);
    }

    private LineOfSightResult lineOfSightToHitbox(Player attacker, LivingEntity target) {
        Location eye = attacker.getEyeLocation();
        World world = attacker.getWorld();
        BoundingBox box = target.getBoundingBox();

        // First test the exact direction the attacker is looking. This matches
        // the client's aimed hit far better than a sparse set of guessed points,
        // and allows narrow visible gaps/corners to work.
        Vector lookDirection = eye.getDirection().normalize();
        double aimedDistance = rayBoxIntersectionDistance(
                eye.toVector(), lookDirection, box
        );
        if (aimedDistance >= 0.0 && aimedDistance <= maximumCheckDistance) {
            if (aimedDistance <= rayEndPadding
                    || world.rayTraceBlocks(
                            eye, lookDirection, Math.max(0.0, aimedDistance - rayEndPadding),
                            FluidCollisionMode.NEVER, true
                    ) == null) {
                return LineOfSightResult.CLEAR;
            }
        }

        double minX = box.getMinX(), maxX = box.getMaxX();
        double minY = box.getMinY(), maxY = box.getMaxY();
        double minZ = box.getMinZ(), maxZ = box.getMaxZ();
        double widthX = maxX - minX;
        double widthZ = maxZ - minZ;
        double height = maxY - minY;

        // If server rotation and the attack packet differ slightly, use a much
        // denser fallback grid. Include hitbox edges: a tiny exposed strip must
        // be enough to keep a legitimate hit.
        double insetX = Math.min(0.001, widthX * 0.002);
        double insetZ = Math.min(0.001, widthZ * 0.002);
        double[] xs = sampleAxis(minX + insetX, maxX - insetX, 5);
        double[] ys = sampleAxis(minY + height * 0.01, maxY - height * 0.01, 3);
        double[] zs = sampleAxis(minZ + insetZ, maxZ - insetZ, 5);

        int blockedRays = 0;
        int inconclusiveRays = 0;
        for (double y : ys) {
            for (double x : xs) {
                for (double z : zs) {
                    RayResult ray = traceToPoint(eye, world, x, y, z);
                    if (ray == RayResult.CLEAR) {
                        return LineOfSightResult.CLEAR;
                    }
                    if (ray == RayResult.BLOCKED) {
                        blockedRays++;
                    } else {
                        inconclusiveRays++;
                    }
                }
            }
        }

        // Do not call it wall-hit when some of the potential hitbox paths could
        // not be evaluated (for example, due to the configured distance limit).
        return blockedRays > 0 && inconclusiveRays == 0
                ? LineOfSightResult.BLOCKED
                : LineOfSightResult.INCONCLUSIVE;
    }

    private double[] sampleAxis(double minimum, double maximum, int count) {
        double[] samples = new double[count];
        if (count <= 1) {
            samples[0] = (minimum + maximum) * 0.5;
            return samples;
        }
        for (int i = 0; i < count; i++) {
            samples[i] = minimum + (maximum - minimum) * i / (count - 1.0);
        }
        return samples;
    }

    /**
     * Returns the nearest non-negative distance along a normalized ray that
     * intersects the target AABB, or -1 when the ray misses it.
     */
    private double rayBoxIntersectionDistance(Vector origin, Vector direction, BoundingBox box) {
        double[] interval = {0.0, maximumCheckDistance};
        if (!intersectAxis(origin.getX(), direction.getX(),
                box.getMinX(), box.getMaxX(), interval)
                || !intersectAxis(origin.getY(), direction.getY(),
                box.getMinY(), box.getMaxY(), interval)
                || !intersectAxis(origin.getZ(), direction.getZ(),
                box.getMinZ(), box.getMaxZ(), interval)) {
            return -1.0;
        }
        return interval[0] >= 0.0 ? interval[0] : interval[1];
    }

    private boolean intersectAxis(double origin, double direction,
                                  double minimum, double maximum, double[] interval) {
        if (Math.abs(direction) < 1.0E-9) {
            return origin >= minimum && origin <= maximum;
        }

        double first = (minimum - origin) / direction;
        double second = (maximum - origin) / direction;
        if (first > second) {
            double swap = first;
            first = second;
            second = swap;
        }

        interval[0] = Math.max(interval[0], first);
        interval[1] = Math.min(interval[1], second);
        return interval[1] >= interval[0];
    }

    private RayResult traceToPoint(Location eye, World world,
                                   double targetX, double targetY, double targetZ) {
        Vector direction = new Vector(
                targetX - eye.getX(), targetY - eye.getY(), targetZ - eye.getZ());
        double distance = direction.length();

        if (distance <= rayEndPadding) return RayResult.CLEAR;
        if (distance > maximumCheckDistance) return RayResult.INCONCLUSIVE;

        direction.multiply(1.0 / distance);
        // Ignore fluids and passable blocks (e.g. tall grass), but respect
        // collision shapes of glass, panes, fences, doors, slabs and trapdoors.
        return world.rayTraceBlocks(eye, direction, distance - rayEndPadding,
                FluidCollisionMode.NEVER, true) == null
                ? RayResult.CLEAR : RayResult.BLOCKED;
    }

    private void rememberSweepPrimary(Player attacker, LivingEntity target,
                                      EntityDamageByEntityEvent event,
                                      AttackerState state, long worldTick) {
        ItemStack mainHand = attacker.getInventory().getItemInMainHand();
        Material held = mainHand.getType();
        boolean sweepPossible = !event.isCritical()
                && attacker.isOnGround()
                && !attacker.isSprinting()
                && attacker.getAttackCooldown() >= 0.848
                && held.name().endsWith("_SWORD");

        if (!sweepPossible) {
            state.clearSweepContext();
            return;
        }

        BoundingBox box = target.getBoundingBox();
        state.sweepTargetId = target.getUniqueId();
        state.sweepWorldId = attacker.getWorld().getUID();
        // Vanilla's sweep volume expands the primary target's bounding box
        // by about one block horizontally and 0.25 blocks vertically.
        state.sweepMinX = box.getMinX() - 1.0;
        state.sweepMaxX = box.getMaxX() + 1.0;
        state.sweepMinY = box.getMinY() - 0.25;
        state.sweepMaxY = box.getMaxY() + 0.25;
        state.sweepMinZ = box.getMinZ() - 1.0;
        state.sweepMaxZ = box.getMaxZ() + 1.0;
        state.sweepTick = worldTick;
    }

    private boolean isSweepCollateral(Player attacker, LivingEntity target,
                                      AttackerState state, long worldTick) {
        if (state.sweepTargetId == null || state.sweepTick != worldTick
                || !attacker.getWorld().getUID().equals(state.sweepWorldId)
                || target.getUniqueId().equals(state.sweepTargetId)) {
            return false;
        }

        BoundingBox box = target.getBoundingBox();
        // Compare bounding boxes rather than entity centers so sweep hits on
        // mobs of different heights and at the edges of the vanilla sweep box
        // are not mistaken for separate wall attacks.
        return box.getMaxX() >= state.sweepMinX
                && box.getMinX() <= state.sweepMaxX
                && box.getMaxY() >= state.sweepMinY
                && box.getMinY() <= state.sweepMaxY
                && box.getMaxZ() >= state.sweepMinZ
                && box.getMinZ() <= state.sweepMaxZ;
    }

    private void recordBlockedHit(Player attacker, LivingEntity target, AttackerState state) {
        long now = System.nanoTime();
        if (state.firstBlockedAtNanos == 0L
                || now - state.firstBlockedAtNanos > suspicionWindowNanos) {
            state.blockedHits = 0;
            state.firstBlockedAtNanos = now;
            state.flaggedThisWindow = false;
        }

        state.blockedHits++;
        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + attacker.getName()
                    + " check=" + checkName
                    + " blockedHits=" + state.blockedHits + "/" + requiredBlockedHits
                    + " target=" + target.getType()
                    + " reason=blocked-hitbox-ray");
        }

        if (state.blockedHits >= requiredBlockedHits && !state.flaggedThisWindow) {
            state.flaggedThisWindow = true;
            state.violations = alerts.recordViolation(attacker, checkName,
                    "&7blockedHits=&e" + state.blockedHits + "/" + requiredBlockedHits
                            + " &7target=&f" + target.getType()
                            + " &7reason=&cblocked-hitbox-ray");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        attackers.remove(event.getPlayer().getUniqueId());
    }

    public void clear() {
        attackers.clear();
    }

    private static double bounded(ConfigurationSection section, String path,
                                  double fallback, double minimum, double maximum) {
        double value = section.getDouble(path, fallback);
        return Double.isFinite(value) ? Math.max(minimum, Math.min(maximum, value)) : fallback;
    }

    private enum RayResult { CLEAR, BLOCKED, INCONCLUSIVE }
    private enum LineOfSightResult { CLEAR, BLOCKED, INCONCLUSIVE }

    private static final class AttackerState {
        private int blockedHits;
        private int violations;
        private long firstBlockedAtNanos;
        private boolean flaggedThisWindow;
        private UUID sweepTargetId;
        private UUID sweepWorldId;
        private double sweepMinX, sweepMaxX;
        private double sweepMinY, sweepMaxY;
        private double sweepMinZ, sweepMaxZ;
        private long sweepTick = Long.MIN_VALUE;

        private void resetBlockedSequence() {
            blockedHits = 0;
            firstBlockedAtNanos = 0L;
            flaggedThisWindow = false;
        }

        private void clearSweepContext() {
            sweepTargetId = null;
            sweepWorldId = null;
            sweepTick = Long.MIN_VALUE;
        }
    }
}
