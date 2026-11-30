package dev.tsfgac.checks.noslow;

import dev.tsfgac.alerts.AlertManager;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Detects excessive horizontal acceleration while a player is actively using
 * an item. The model predicts retained momentum from the previous movement
 * sample, then allows only a small, configurable amount of new movement input.
 *
 * Speed effects are included through the effective movement-speed attribute.
 * Ground friction models ice momentum, while velocity events seed a finite
 * physical impulse model rather than disabling the check for a grace window.
 */
public final class NoSlowCheck implements Listener {

    private static final double DEFAULT_MOVEMENT_SPEED = 0.1;
    private static final double NORMAL_GROUND_SLIPPERINESS = 0.6;
    private static final double ICE_SLIPPERINESS = 0.98;
    private static final double BLUE_ICE_SLIPPERINESS = 0.989;
    private static final double VANILLA_SPEED_TO_BLOCKS_PER_TICK = 2.16;
    private static final double NANOS_PER_TICK = 50_000_000.0;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final double slowdownFactor;
    private final double movementToleranceMultiplier;
    private final double baseAllowance;
    private final double sprintAllowanceMultiplier;
    private final double airborneAllowanceMultiplier;
    private final double maximumSampleMovement;
    private final double maximumImpulseSpeed;
    private final int requiredSuspiciousTicks;
    private final int impulseModelTicks;
    private final long alertCooldownNanos;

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
    private BukkitTask samplingTask;

    public NoSlowCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "NoSlow");

        this.slowdownFactor = bounded(config, "vanilla-slowdown-factor", 0.20, 0.05, 0.50);
        this.movementToleranceMultiplier = positive(
                config, "movement-tolerance-multiplier", 1.25
        );
        this.baseAllowance = nonNegative(config, "base-allowance", 0.012);
        this.sprintAllowanceMultiplier = positive(
                config, "sprint-allowance-multiplier", 1.25
        );
        this.airborneAllowanceMultiplier = positive(
                config, "airborne-allowance-multiplier", 1.20
        );
        this.maximumSampleMovement = positive(
                config, "maximum-sample-movement", 2.5
        );
        this.maximumImpulseSpeed = positive(
                config, "maximum-impulse-speed", 2.0
        );
        this.requiredSuspiciousTicks = Math.max(
                2, config.getInt("required-suspicious-ticks", 3)
        );
        this.impulseModelTicks = Math.max(
                1, config.getInt("impulse-model-ticks", 12)
        );
        this.alertCooldownNanos = millis(config, "alert-cooldown-ms", 3_000L);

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

    public void start() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            players.put(player.getUniqueId(), new PlayerState(player));
        }

        samplingTask = plugin.getServer().getScheduler().runTaskTimer(
                plugin,
                this::sampleOnlinePlayers,
                1L,
                1L
        );
    }

    public void stop() {
        if (samplingTask != null) {
            samplingTask.cancel();
            samplingTask = null;
        }
        players.clear();
    }

    public void clear() {
        stop();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        players.put(event.getPlayer().getUniqueId(), new PlayerState(event.getPlayer()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        PlayerState state = players.computeIfAbsent(
                event.getPlayer().getUniqueId(),
                ignored -> new PlayerState(event.getPlayer())
        );
        if (event.getTo() != null) {
            state.resetAt(event.getTo());
        } else {
            state.resetAt(event.getPlayer().getLocation());
        }
        state.teleportGraceTicks = 2;
        alerts.clearPending(event.getPlayer(), checkName);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVelocity(PlayerVelocityEvent event) {
        if (event.isCancelled()) {
            return;
        }

        Player player = event.getPlayer();
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(),
                ignored -> new PlayerState(player)
        );

        Vector impulse = event.getVelocity();
        double x = impulse.getX();
        double z = impulse.getZ();
        double speed = Math.hypot(x, z);

        if (speed > maximumImpulseSpeed) {
            double scale = maximumImpulseSpeed / speed;
            x *= scale;
            z *= scale;
        }

        // Preserve the actual knockback/explosion direction, but do not grant
        // a blanket exemption. The impulse is friction-decayed and checked
        // against the same small item-use acceleration allowance.
        state.modelVelocityX = x;
        state.modelVelocityZ = z;
        state.lastMovementX = x;
        state.lastMovementZ = z;
        
        state.impulseTicks = impulseModelTicks;
        alerts.clearPending(player, checkName);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        PlayerState state = players.computeIfAbsent(
                event.getPlayer().getUniqueId(),
                ignored -> new PlayerState(event.getPlayer())
        );
        state.resetAt(event.getRespawnLocation());
        state.teleportGraceTicks = 2;
        alerts.clearPending(event.getPlayer(), checkName);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState(player)
        );
        state.resetAt(player.getLocation());
        alerts.clearPending(player, checkName);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        players.remove(event.getPlayer().getUniqueId());
    }

    private void sampleOnlinePlayers() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            PlayerState state = players.computeIfAbsent(
                    player.getUniqueId(), ignored -> new PlayerState(player)
            );

            Location location = player.getLocation();
            long now = System.nanoTime();
            if (state.worldId == null
                    || !state.worldId.equals(player.getWorld().getUID())) {
                state.resetAt(location);
                alerts.clearPending(player, checkName);
                continue;
            }

            double elapsedTicks = Math.max(
                    0.5,
                    Math.min(4.0, (now - state.lastSampleNanos) / NANOS_PER_TICK)
            );
            double dx = (location.getX() - state.lastX) / elapsedTicks;
            double dz = (location.getZ() - state.lastZ) / elapsedTicks;
            double actualSpeed = Math.hypot(dx, dz);

            if (state.teleportGraceTicks > 0) {
                state.teleportGraceTicks--;
                state.sample(location, now);
                state.lastMovementX = dx;
                state.lastMovementZ = dz;
                state.modelVelocityX = dx;
                state.modelVelocityZ = dz;
                state.resetUseEvidence();
                alerts.clearPending(player, checkName);
                continue;
            }

            if (!isEligible(player)) {
                state.sample(location, now);
                state.lastMovementX = dx;
                state.lastMovementZ = dz;
                state.modelVelocityX = dx;
                state.modelVelocityZ = dz;
                
                state.resetUseEvidence();
                alerts.clearPending(player, checkName);
                continue;
            }

            boolean usingItem = player.hasActiveItem()
                    && !player.getActiveItem().getType().isAir();

            if (!usingItem) {
                state.sample(location, now);
                state.lastMovementX = dx;
                state.lastMovementZ = dz;
                state.modelVelocityX = dx;
                state.modelVelocityZ = dz;
                
                state.resetUseEvidence();
                alerts.clearPending(player, checkName);
                if (state.impulseTicks > 0) {
                    state.impulseTicks--;
                }
                continue;
            }

            if (!state.wasUsingItem) {
                // Capture momentum immediately before item-use slowdown starts.
                state.modelVelocityX = state.lastMovementX;
                state.modelVelocityZ = state.lastMovementZ;
                
                state.wasUsingItem = true;
                state.suspiciousTicks = 0;
                state.flaggedThisUse = false;
                state.startedWhileSprinting = player.isSprinting();
            }

            // Ignore impossible single-sample jumps unless a velocity event
            // supplied a matching impulse model. This avoids treating lag or
            // server corrections as NoSlow evidence.
            if (actualSpeed > maximumSampleMovement && state.impulseTicks <= 0) {
                // Inconclusive large discontinuity: rebase to the new position,
                // but discard old momentum so it cannot become a free allowance.
                state.sample(location, now);
                state.lastMovementX = 0.0;
                state.lastMovementZ = 0.0;
                state.modelVelocityX = 0.0;
                state.modelVelocityZ = 0.0;
                state.resetUseEvidence();
                alerts.clearPending(player, checkName);
                continue;
            }
            double friction = horizontalFriction(player);
            double effectiveFriction = Math.pow(friction, elapsedTicks);
            double predictedX = state.modelVelocityX * effectiveFriction;
            double predictedZ = state.modelVelocityZ * effectiveFriction;
            double predictedSpeed = Math.hypot(predictedX, predictedZ);

            double allowedInput = movementSpeedAttribute(player)
                    * VANILLA_SPEED_TO_BLOCKS_PER_TICK
                    * slowdownFactor
                    * movementToleranceMultiplier;

            if (player.isSprinting() || state.startedWhileSprinting) {
                allowedInput *= sprintAllowanceMultiplier;
            }
            if (!player.isOnGround() || player.isJumping()) {
                allowedInput *= airborneAllowanceMultiplier;
            }
            allowedInput = (allowedInput + baseAllowance) * elapsedTicks;

            // Compare total speed against the physically retained momentum plus
            // the small amount of new input allowed while the item is active.
            // Slowing down or coming to a stop is never a violation.
            boolean tooFast = actualSpeed > predictedSpeed + allowedInput;

            if (tooFast) {
                state.suspiciousTicks++;
            } else {
                state.suspiciousTicks = 0;
            }

            if (tooFast && state.suspiciousTicks >= requiredSuspiciousTicks
                    && !state.flaggedThisUse) {
                state.flaggedThisUse = true;
                state.violations++;

                long now = System.nanoTime();
                if (now - state.lastAlertNanos >= alertCooldownNanos) {
                    alerts.alert(player, checkName, state.violations);
                    state.lastAlertNanos = now;
                }

                if (debug) {
                    plugin.getLogger().info(
                            "[CWguard debug] " + player.getName()
                                    + " check=" + checkName
                                    + " vl=" + state.violations
                                    + " observed=" + actualSpeed
                                    + " retained=" + predictedSpeed
                                    + " allowedInput=" + allowedInput
                                    + " speedAttribute=" + movementSpeedAttribute(player)
                                    + " sprint=" + player.isSprinting()
                                    + " airborne=" + !player.isOnGround()
                                    + " impulseTicks=" + state.impulseTicks
                                    + " surfaceFriction=" + friction
                    );
                }
            }

            // Never feed an excessive speed sample back into the momentum
            // model. Clamp it to the predicted momentum plus allowed slow input,
            // preventing a sustained NoSlow speed from legitimizing itself.
            if (tooFast && actualSpeed > 1.0E-6) {
                double clampedSpeed = predictedSpeed + allowedInput;
                double scale = Math.min(1.0, clampedSpeed / actualSpeed);
                state.modelVelocityX = dx * scale;
                state.modelVelocityZ = dz * scale;
            } else {
                state.modelVelocityX = dx;
                state.modelVelocityZ = dz;
            }

            
            state.sample(location, now);

            if (state.impulseTicks > 0) {
                state.impulseTicks--;
            }
        }
    }

    private double horizontalFriction(Player player) {
        if (!player.isOnGround()) {
            return 0.91;
        }

        Material ground = player.getLocation().clone()
                .subtract(0.0, 0.05, 0.0)
                .getBlock()
                .getType();

        double slipperiness = switch (ground) {
            case ICE, FROSTED_ICE, PACKED_ICE -> ICE_SLIPPERINESS;
            case BLUE_ICE -> BLUE_ICE_SLIPPERINESS;
            default -> NORMAL_GROUND_SLIPPERINESS;
        };

        // Vanilla applies horizontal drag after the block's slipperiness.
        return 0.91 * slipperiness;
    }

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

    private static double bounded(
            ConfigurationSection section,
            String path,
            double fallback,
            double minimum,
            double maximum
    ) {
        double value = section.getDouble(path, fallback);
        if (!Double.isFinite(value)) {
            return fallback;
        }
        return Math.max(minimum, Math.min(maximum, value));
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

    private static final class PlayerState {
        private UUID worldId;
        private double lastX;
        private double lastZ;
        private double lastMovementX;
        private double lastMovementZ;
        private double modelVelocityX;
        private double modelVelocityZ;
        private boolean wasUsingItem;
        private boolean flaggedThisUse;
        private boolean startedWhileSprinting;
        private long lastSampleNanos;
        private int suspiciousTicks;
        private int violations;
        private int impulseTicks;
        private int teleportGraceTicks;
        private long lastAlertNanos;

        private PlayerState(Player player) {
            resetAt(player.getLocation());
            Vector velocity = player.getVelocity();
            lastMovementX = velocity.getX();
            lastMovementZ = velocity.getZ();
            modelVelocityX = lastMovementX;
            modelVelocityZ = lastMovementZ;
        }

        private void sample(Location location, long now) {
            lastX = location.getX();
            lastZ = location.getZ();
            worldId = location.getWorld().getUID();
            lastSampleNanos = now;
        }

        private void resetAt(Location location) {
            lastX = location.getX();
            lastZ = location.getZ();
            worldId = location.getWorld().getUID();
            lastMovementX = 0.0;
            lastMovementZ = 0.0;
            modelVelocityX = 0.0;
            modelVelocityZ = 0.0;
            impulseTicks = 0;
            lastSampleNanos = System.nanoTime();
            resetUseEvidence();
        }

        private void resetUseEvidence() {
            wasUsingItem = false;
            flaggedThisUse = false;
            startedWhileSprinting = false;
            suspiciousTicks = 0;
        }
    }
}