package dev.cwguard.checks.noslow;

import dev.cwguard.alerts.AlertManager;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.Action;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import org.bukkit.potion.PotionEffectType;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Detects excessive horizontal movement while a player actively uses an item.
 *
 * The model predicts retained momentum from the previous movement sample and
 * permits only a small amount of new movement input. Water has its own wider
 * movement allowance and drag model, but is still checked. Confirmed suspicion
 * blocks item consumption until normal movement resumes.
 */
public final class NoSlowCheck implements Listener {

    private static final double DEFAULT_MOVEMENT_SPEED = 0.1;
    private static final double NORMAL_GROUND_SLIPPERINESS = 0.6;
    private static final double ICE_SLIPPERINESS = 0.98;
    private static final double BLUE_ICE_SLIPPERINESS = 0.989;
    private static final double WATER_FRICTION = 0.80;
    private static final int VANILLA_FOOD_USE_TICKS = 32;
    private static final int DEFAULT_FOOD_USE_TOLERANCE_TICKS = 4;
    private static final int DEFAULT_FAST_USE_RETRY_LOCK_TICKS = 10;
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
    private final double iceExtraAllowance;
    private final double waterAllowanceMultiplier;
    private final double waterCurrentAllowance;
    private final double waterEfficiencyAllowanceMultiplier;
    private final double dolphinsGraceAllowanceMultiplier;
    private final double dolphinsGraceDepthStriderMultiplier;
    private final double maximumSampleMovement;
    private final double maximumImpulseSpeed;
    private final int requiredSuspiciousTicks;
    private final int minimumFoodUseTicks;
    private final int fastUseRetryLockTicks;
    private final int impulseModelTicks;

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
    private final boolean blockEatingWhileSuspicious;
    private final boolean debug;

    private final Map<UUID, PlayerState> players = new HashMap<>();
    private BukkitTask samplingTask;
    private long currentTick;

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
        // A very small additive margin prevents occasional ice-friction
        // sampling jitter from flagging legitimate item use on slippery blocks.
        this.iceExtraAllowance = bounded(
                config, "ice-extra-allowance", 0.008, 0.0, 0.020
        );
        // Keep the water envelope tighter by default, and clamp old configs
        // that still contain the former permissive 1.15 value.
        this.waterAllowanceMultiplier = bounded(
                config, "water-allowance-multiplier", 1.08, 0.95, 1.08
        );
        this.waterCurrentAllowance = bounded(
                config, "water-current-allowance", 0.015, 0.0, 0.020
        );
        this.waterEfficiencyAllowanceMultiplier = bounded(
                config, "water-efficiency-allowance-multiplier", 1.35, 1.0, 1.75
        );
        this.dolphinsGraceAllowanceMultiplier = bounded(
                config, "dolphins-grace-allowance-multiplier", 2.5, 1.5, 3.5
        );
        this.dolphinsGraceDepthStriderMultiplier = bounded(
                config, "dolphins-grace-depth-strider-allowance-multiplier",
                6.9, this.dolphinsGraceAllowanceMultiplier, 8.0
        );
        this.maximumSampleMovement = positive(
                config, "maximum-sample-movement", 2.5
        );
        this.maximumImpulseSpeed = positive(
                config, "maximum-impulse-speed", 2.0
        );
        // Require a longer, uninterrupted evidence window. The previous
        // four-tick threshold combined with immediate first-sample resets
        // interrupted legitimate sprint-to-eat transitions.
        this.requiredSuspiciousTicks = Math.max(
                5, config.getInt("required-suspicious-ticks", 5)
        );
        this.minimumFoodUseTicks = Math.max(
                VANILLA_FOOD_USE_TICKS - DEFAULT_FOOD_USE_TOLERANCE_TICKS,
                config.getInt("minimum-food-use-ticks",
                        VANILLA_FOOD_USE_TICKS - DEFAULT_FOOD_USE_TOLERANCE_TICKS)
        );
        this.fastUseRetryLockTicks = Math.max(
                1, config.getInt("fast-use-retry-lock-ticks", DEFAULT_FAST_USE_RETRY_LOCK_TICKS)
        );
        this.impulseModelTicks = Math.max(
                1, config.getInt("impulse-model-ticks", 12)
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

        this.blockEatingWhileSuspicious = config.getBoolean(
                "block-eating-while-suspicious", true
        );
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
        currentTick = 0L;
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
        Player player = event.getPlayer();
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(),
                ignored -> new PlayerState(player)
        );
        clearNoSlowPending(player, state);
        state.resetAt(event.getTo() == null ? player.getLocation() : event.getTo());
        state.teleportGraceTicks = 2;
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

        clearNoSlowPending(player, state);
        state.suspicious = false;
        state.suspiciousTicks = 0;
        state.legitimateTicks = 0;
        state.suspicionHoldTicks = 0;
        state.useBlockedUntilTick = 0L;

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
        state.coastVelocityX = x;
        state.coastVelocityZ = z;
        state.lastMovementX = x;
        state.lastMovementZ = z;
        state.impulseTicks = impulseModelTicks;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(),
                ignored -> new PlayerState(player)
        );
        clearNoSlowPending(player, state);
        state.resetAt(event.getRespawnLocation());
        state.teleportGraceTicks = 2;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState(player)
        );
        clearNoSlowPending(player, state);
        state.resetAt(player.getLocation());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR
                && event.getAction() != Action.RIGHT_CLICK_BLOCK) {
            return;
        }

        Material itemType = event.getItem() == null
                ? Material.AIR : event.getItem().getType();
        if (!isConsumable(itemType)) {
            return;
        }

        Player player = event.getPlayer();
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState(player)
        );

        boolean movementLock = blockEatingWhileSuspicious
                && state.suspicious && state.suspicionHoldTicks > 0;
        boolean fastUseLock = blockEatingWhileSuspicious
                && currentTick < state.useBlockedUntilTick;
        if (movementLock || fastUseLock) {
            event.setUseItemInHand(Event.Result.DENY);
            player.clearActiveItem();
            return;
        }

        // Capture the use start from the interaction itself. The tick sampler
        // can run after a very fast consume has already completed, so relying
        // only on hasActiveItem() would miss that entire use session.
        if (itemType.isEdible() && event.useItemInHand() != Event.Result.DENY) {
            state.activeUseStartTick = NoSlowUseTiming.startIfAbsent(
                    state.activeUseStartTick, currentTick
            );
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onItemConsume(PlayerItemConsumeEvent event) {
        Player player = event.getPlayer();
        PlayerState state = players.get(player.getUniqueId());
        if (state == null) {
            return;
        }

        if (blockEatingWhileSuspicious
                && ((state.suspicious && state.suspicionHoldTicks > 0)
                || currentTick < state.useBlockedUntilTick)) {
            event.setCancelled(true);
            blockActiveUse(player, state, fastUseRetryLockTicks);
            return;
        }

        // Do not infer a violation when the start sample was missed.
        // The server-side active-use transition is captured by the tick sampler.
        long startedAt = state.activeUseStartTick;
        long elapsedTicks = NoSlowUseTiming.elapsedTicks(startedAt, currentTick);
        if (event.getItem().getType().isEdible()
                && NoSlowUseTiming.completedTooQuickly(
                        startedAt, currentTick, minimumFoodUseTicks
                )) {
                event.setCancelled(true);
                registerViolation(player, state,
                        "&7reason=&cfast-eat &7duration=&e" + elapsedTicks + "t"
                                + " &7minimum=&f" + minimumFoodUseTicks + "t");
                state.suspicious = true;
                state.suspicionHoldTicks = fastUseRetryLockTicks;
                state.suspiciousTicks = 0;
                state.legitimateTicks = 0;
                state.wasUsingItem = false;
                state.activeUseStartTick = -1L;
                blockActiveUse(player, state, fastUseRetryLockTicks);
                return;
            }
        }

        state.activeUseStartTick = -1L;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        players.remove(event.getPlayer().getUniqueId());
    }

    private void sampleOnlinePlayers() {
        currentTick++;
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            PlayerState state = players.computeIfAbsent(
                    player.getUniqueId(), ignored -> new PlayerState(player)
            );

            Location location = player.getLocation();
            long now = System.nanoTime();
            if (state.worldId == null
                    || !state.worldId.equals(player.getWorld().getUID())) {
                clearNoSlowPending(player, state);
                state.resetAt(location);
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
                clearNoSlowPending(player, state);
                state.sample(location, now);
                state.lastMovementX = dx;
                state.lastMovementZ = dz;
                state.coastVelocityX = dx;
                state.coastVelocityZ = dz;
                state.resetUseEvidence();
                continue;
            }

            if (!isEligible(player)) {
                clearNoSlowPending(player, state);
                state.sample(location, now);
                state.lastMovementX = dx;
                state.lastMovementZ = dz;
                state.coastVelocityX = dx;
                state.coastVelocityZ = dz;
                state.resetUseEvidence();
                continue;
            }

            boolean usingItem = player.hasActiveItem()
                    && !player.getActiveItem().getType().isAir();

            if (!usingItem) {
                state.sample(location, now);
                state.lastMovementX = dx;
                state.lastMovementZ = dz;
                state.coastVelocityX = dx;
                state.coastVelocityZ = dz;
                if (state.suspicious && state.suspicionHoldTicks > 0) {
                    // Keep the eating lock after actively interrupting the item.
                    // The client may keep holding right-click, so deny each
                    // restart attempt until the short suspicion hold expires.
                    player.clearActiveItem();
                    state.suspicionHoldTicks--;
                    if (state.impulseTicks > 0) state.impulseTicks--;
                    continue;
                }
                if (state.suspicious) {
                    state.suspicious = false;
                    state.legitimateTicks = 0;
                }
                clearNoSlowPending(player, state);
                state.resetUseEvidence();
                if (state.impulseTicks > 0) {
                    state.impulseTicks--;
                }
                continue;
            }

            if (!state.wasUsingItem) {
                // Capture momentum immediately before item-use slowdown starts.
                state.coastVelocityX = state.lastMovementX;
                state.coastVelocityZ = state.lastMovementZ;
                state.wasUsingItem = true;
                state.activeUseStartTick = NoSlowUseTiming.startIfAbsent(
                        state.activeUseStartTick, currentTick
                );
                state.suspiciousTicks = 0;
                state.legitimateTicks = 0;
                state.suspicious = false;
                double preUseSpeed = Math.hypot(state.lastMovementX, state.lastMovementZ);
                double normalSpeed = movementSpeedAttribute(player)
                        * VANILLA_SPEED_TO_BLOCKS_PER_TICK;
                // Sprint momentum can continue briefly after a legitimate player
                // starts eating. Give that decaying momentum time to settle before
                // collecting NoSlow evidence.
                state.useStartGraceTicks = player.isSprinting()
                        || preUseSpeed > normalSpeed * 1.15 ? 4 : 2;
            }

            // Ignore impossible single-sample jumps unless a velocity event
            // supplied a matching impulse model. This avoids treating lag or
            // server corrections as NoSlow evidence.
            if (actualSpeed > maximumSampleMovement && state.impulseTicks <= 0) {
                // Inconclusive large discontinuity: rebase to the new position,
                // but discard old momentum so it cannot become a free allowance.
                clearNoSlowPending(player, state);
                state.sample(location, now);
                state.lastMovementX = 0.0;
                state.lastMovementZ = 0.0;
                state.coastVelocityX = 0.0;
                state.coastVelocityZ = 0.0;
                state.resetUseEvidence();
                continue;
            }

            boolean inWater = player.isInWater() || player.isSwimming();
            double friction = horizontalFriction(player, inWater);
            double effectiveFriction = Math.pow(friction, elapsedTicks);
            // Movement is averaged over the elapsed interval. Predict the
            // average of each friction-decayed coast tick, not only its final
            // (slowest) velocity, so low-TPS samples do not false-flag.
            double averageFriction = friction >= 0.999
                    ? effectiveFriction
                    : friction * (1.0 - effectiveFriction)
                            / (elapsedTicks * (1.0 - friction));
            double predictedX = state.coastVelocityX * averageFriction;
            double predictedZ = state.coastVelocityZ * averageFriction;
            double predictedSpeed = Math.hypot(predictedX, predictedZ);
            // Only pre-existing momentum may contribute to the coast allowance.
            // Never learn movement performed while using the item, otherwise a
            // NoSlow client can feed its own excessive speed back into the model.
            state.coastVelocityX *= effectiveFriction;
            state.coastVelocityZ *= effectiveFriction;

            double allowedInput = movementSpeedAttribute(player)
                    * VANILLA_SPEED_TO_BLOCKS_PER_TICK
                    * slowdownFactor
                    * movementToleranceMultiplier;

            if (inWater) {
                // Water currents get a small fixed allowance, while the
                // baseline multiplier is intentionally stricter than on land.
                allowedInput = allowedInput * waterAllowanceMultiplier
                        + waterCurrentAllowance;

                double waterEfficiency = waterMovementEfficiency(player);
                if (player.hasPotionEffect(PotionEffectType.DOLPHINS_GRACE)) {
                    // Dolphin's Grace greatly reduces water drag. Depth Strider
                    // compounds that effect, so model both real vanilla bonuses
                    // instead of the old fixed 1.30 multiplier.
                    double graceMultiplier = dolphinsGraceAllowanceMultiplier
                            + (dolphinsGraceDepthStriderMultiplier
                            - dolphinsGraceAllowanceMultiplier) * waterEfficiency;
                    allowedInput *= graceMultiplier;
                } else {
                    // Depth Strider increases water movement efficiency. The
                    // attribute is read from the equipped gear, not guessed.
                    allowedInput *= 1.0
                            + (waterEfficiencyAllowanceMultiplier - 1.0)
                            * waterEfficiency;
                }
            }

            if (player.isSprinting()) {
                allowedInput *= sprintAllowanceMultiplier;
            }
            if (!inWater && (!player.isOnGround() || player.isJumping())) {
                allowedInput *= airborneAllowanceMultiplier;
            }
            allowedInput += baseAllowance;
            if (!inWater && player.isOnGround() && isOnIceSurface(player)) {
                allowedInput += iceExtraAllowance;
            }

            // Compare total speed against retained momentum plus the small
            // amount of new input permitted while the item is active.
            boolean startupGrace = state.useStartGraceTicks > 0;
            if (startupGrace) {
                state.useStartGraceTicks--;
                state.suspiciousTicks = 0;
                state.legitimateTicks = 0;
            }
            boolean tooFast = !startupGrace
                    && actualSpeed > predictedSpeed + allowedInput;

            if (tooFast) {
                state.suspiciousTicks++;
                state.legitimateTicks = 0;
            } else {
                state.suspiciousTicks = 0;
                if (state.suspicious) {
                    state.legitimateTicks++;
                    // Two consecutive legitimate samples are enough to end
                    // suspicion and cancel any alerts that have not been sent.
                    if (state.legitimateTicks >= 2) {
                        state.suspicious = false;
                        state.legitimateTicks = 0;
                        clearNoSlowPending(player, state);
                    }
                }
            }

            if (tooFast && state.suspiciousTicks >= requiredSuspiciousTicks
                    && !state.suspicious) {
                state.suspicious = true;
                state.suspicionHoldTicks = 20;
                state.useBlockedUntilTick = Math.max(
                        state.useBlockedUntilTick, currentTick + 20L
                );
                registerViolation(player, state,
                        "&7speed=&e" + String.format(java.util.Locale.ROOT, "%.3f", actualSpeed)
                                + " b/t &7limit=&f"
                                + String.format(java.util.Locale.ROOT, "%.3f", predictedSpeed + allowedInput)
                                + " b/t &7coast=&f"
                                + String.format(java.util.Locale.ROOT, "%.3f", predictedSpeed)
                                + " b/t &7sprint=&e" + player.isSprinting()
                                + " &7water=&e" + inWater);
                if (blockEatingWhileSuspicious && player.hasActiveItem()
                        && isConsumable(player.getActiveItem().getType())) {
                    blockActiveUse(player, state, 20);
                }

                if (debug) {
                    plugin.getLogger().info(
                            "[CWguard debug] " + player.getName()
                                    + " check=" + checkName
                                    + " vl=" + state.violations
                                    + " observed=" + actualSpeed
                                    + " coast=" + predictedSpeed
                                    + " allowedInput=" + allowedInput
                                    + " speedAttribute=" + movementSpeedAttribute(player)
                                    + " sprint=" + player.isSprinting()
                                    + " airborne=" + !player.isOnGround()
                                    + " water=" + inWater
                                    + " impulseTicks=" + state.impulseTicks
                                    + " surfaceFriction=" + friction
                    );
                }
            }

            // Preserve observed movement only as the next pre-use baseline.
            // It is deliberately not copied back into the coast prediction.
            state.lastMovementX = dx;
            state.lastMovementZ = dz;
            state.sample(location, now);

            if (state.impulseTicks > 0) {
                state.impulseTicks--;
            }
        }
    }

    private void blockActiveUse(Player player, PlayerState state, int lockTicks) {
        state.useBlockedUntilTick = Math.max(
                state.useBlockedUntilTick, currentTick + Math.max(1, lockTicks)
        );
        player.clearActiveItem();
        player.updateInventory();
        state.wasUsingItem = false;
        state.activeUseStartTick = -1L;
        state.useStartGraceTicks = 0;
    }

    private void registerViolation(
            Player player,
            PlayerState state,
            String evidence
    ) {
        // AlertManager owns the shared VL and applies its 40-second inactivity decay.
        state.violations = alerts.recordViolation(player, checkName, evidence);
        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + player.getName()
                    + " check=" + checkName + " vl=" + state.violations
                    + " evidence=" + evidence);
        }
    }

    private void clearNoSlowPending(Player player, PlayerState state) {
        int discarded = alerts.clearPending(player, checkName);
        if (discarded > 0) {
            state.violations = alerts.reduceViolationLevel(
                    player, checkName, discarded
            );
        }
    }

    private boolean isConsumable(Material material) {
        return material.isEdible()
                || material == Material.POTION
                || material == Material.SPLASH_POTION
                || material == Material.LINGERING_POTION
                || material == Material.MILK_BUCKET;
    }

    private double horizontalFriction(Player player, boolean inWater) {
        if (inWater) {
            // Dolphin's Grace keeps horizontal momentum for longer than
            // ordinary swimming; using normal water drag here caused false
            // movement evidence for players with the legitimate effect.
            return player.hasPotionEffect(PotionEffectType.DOLPHINS_GRACE)
                    ? 0.96 : WATER_FRICTION;
        }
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

    private boolean isOnIceSurface(Player player) {
        Material ground = player.getLocation().clone()
                .subtract(0.0, 0.05, 0.0)
                .getBlock()
                .getType();
        return ground == Material.ICE
                || ground == Material.FROSTED_ICE
                || ground == Material.PACKED_ICE
                || ground == Material.BLUE_ICE;
    }

    private double waterMovementEfficiency(Player player) {
        AttributeInstance attribute = player.getAttribute(Attribute.WATER_MOVEMENT_EFFICIENCY);
        if (attribute == null || !Double.isFinite(attribute.getValue())) {
            return 0.0;
        }
        // Depth Strider normally raises this from 0 to 1. Clamp custom
        // attribute values so they cannot make the detector numerically unstable.
        return Math.max(0.0, Math.min(1.0, attribute.getValue()));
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

        // Legacy swimming/liquid exemptions must not disable the water check.
        // Swimming is ignored only outside an actual water state; the liquid
        // exemption applies to lava, while water remains fully checked.
        if (ignoreSwimming && player.isSwimming() && !player.isInWater()) return false;
        if (ignoreLiquids && player.isInLava()) return false;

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

    private static final class PlayerState {
        private UUID worldId;
        private double lastX;
        private double lastZ;
        private double lastMovementX;
        private double lastMovementZ;
        private double coastVelocityX;
        private double coastVelocityZ;
        private boolean wasUsingItem;
        private long activeUseStartTick = -1L;
        private long useBlockedUntilTick;
        private boolean suspicious;
        private long lastSampleNanos;
        private int suspiciousTicks;
        private int legitimateTicks;
        private int violations;
        private int impulseTicks;
        private int teleportGraceTicks;
        private int suspicionHoldTicks;
        private int useStartGraceTicks;

        private PlayerState(Player player) {
            resetAt(player.getLocation());
            Vector velocity = player.getVelocity();
            lastMovementX = velocity.getX();
            lastMovementZ = velocity.getZ();
            coastVelocityX = lastMovementX;
            coastVelocityZ = lastMovementZ;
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
            coastVelocityX = 0.0;
            coastVelocityZ = 0.0;
            useBlockedUntilTick = 0L;
            impulseTicks = 0;
            lastSampleNanos = System.nanoTime();
            resetUseEvidence();
        }

        private void resetUseEvidence() {
            wasUsingItem = false;
            activeUseStartTick = -1L;
            suspicious = false;
            useStartGraceTicks = 0;
            suspiciousTicks = 0;
            legitimateTicks = 0;
        }
    }
}
