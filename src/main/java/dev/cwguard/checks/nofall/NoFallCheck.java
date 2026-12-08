package dev.cwguard.checks.nofall;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detects repeated client onGround claims while the packet position is still
 * unsupported by server collision geometry during a sufficiently long fall.
 *
 * Packet callbacks only decode immutable packet data. Bukkit world/player
 * access is performed on the main server thread.
 */
public final class NoFallCheck implements PacketCheck {

    private static final int MAX_QUEUED_SAMPLES = 16_384;

    private static final Set<String> DEFAULT_MITIGATION_BLOCKS = Set.of(
            "COBWEB",
            "SLIME_BLOCK",
            "HONEY_BLOCK",
            "HAY_BLOCK",
            "POWDER_SNOW",
            "BUBBLE_COLUMN",
            "SWEET_BERRY_BUSH",
            "SCAFFOLDING",
            "WATER",
            "LAVA",
            "SHORT_GRASS"
    );

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final double minimumFallDistance;
    private final double downwardStepEpsilon;
    private final double upwardResetThreshold;
    private final int minimumAirborneTicks;
    private final int requiredGroundClaims;
    private final int velocityGraceTicks;
    private final int teleportGraceTicks;
    private final double supportTolerance;
    private final double supportSurfaceEpsilon;

    private final boolean ignoreCreative;
    private final boolean ignoreSpectator;
    private final boolean ignoreFlightAllowed;
    private final boolean ignoreVehicles;
    private final boolean ignoreLiquids;
    private final boolean ignorePowderedSnow;
    private final boolean ignoreClimbing;
    private final boolean ignoreGliding;
    private final boolean ignoreSwimming;
    private final boolean ignoreRiptiding;
    private final boolean ignoreLevitation;
    private final boolean ignoreSlowFalling;
    private final boolean ignoreMitigationBlocks;
    private final boolean ignoreNoGravity;
    private final boolean debug;

    private final boolean punishmentEnabled;
    private final int punishmentRiseTicks;
    private final double punishmentRisePerTick;
    private final double punishmentFallStep;
    private final int punishmentMaxFallTicks;
    private final double punishmentDamageMultiplier;
    private final double punishmentMaxDamage;

    private final Set<String> mitigationBlockNames;
    private final Map<UUID, PlayerState> players = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<MovementSample> packetSamples =
            new ConcurrentLinkedQueue<>();
    private final AtomicInteger queuedSamples = new AtomicInteger();
    private final Map<UUID, PunishmentState> punishments = new ConcurrentHashMap<>();

    private BukkitTask samplingTask;
    private long serverTick;

    public NoFallCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "NoFall");

        this.minimumFallDistance = nonNegative(config, "minimum-fall-distance", 3.5);
        this.downwardStepEpsilon = nonNegative(config, "downward-step-epsilon", 0.002);
        this.upwardResetThreshold = nonNegative(config, "upward-reset-threshold", 0.08);
        this.minimumAirborneTicks = Math.max(2, config.getInt("minimum-airborne-ticks", 5));
        this.requiredGroundClaims = Math.max(2, config.getInt("required-ground-claims", 2));
        this.velocityGraceTicks = Math.max(0, config.getInt("grace-after-velocity-ticks", 12));
        this.teleportGraceTicks = Math.max(0, config.getInt("grace-after-teleport-ticks", 20));
        this.supportTolerance = nonNegative(config, "support-tolerance", 0.10);
        this.supportSurfaceEpsilon = nonNegative(config, "support-surface-epsilon", 0.025);

        ConfigurationSection exemptions = config.getConfigurationSection("exemptions");
        this.ignoreCreative = bool(exemptions, "creative", true);
        this.ignoreSpectator = bool(exemptions, "spectator", true);
        this.ignoreFlightAllowed = bool(exemptions, "flight-allowed", true);
        this.ignoreVehicles = bool(exemptions, "vehicles", true);
        this.ignoreLiquids = bool(exemptions, "liquids", true);
        this.ignorePowderedSnow = bool(exemptions, "powdered-snow", true);
        this.ignoreClimbing = bool(exemptions, "climbing", true);
        this.ignoreGliding = bool(exemptions, "gliding", true);
        this.ignoreSwimming = bool(exemptions, "swimming", true);
        this.ignoreRiptiding = bool(exemptions, "riptiding", true);
        this.ignoreLevitation = bool(exemptions, "levitation", true);
        this.ignoreSlowFalling = bool(exemptions, "slow-falling", true);
        this.ignoreMitigationBlocks = bool(exemptions, "mitigation-blocks", true);
        this.ignoreNoGravity = bool(exemptions, "no-gravity", true);

        this.mitigationBlockNames = config.getStringList("mitigation-blocks").isEmpty()
                ? DEFAULT_MITIGATION_BLOCKS
                : Set.copyOf(config.getStringList("mitigation-blocks"));

        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = bool(debugSection, "enabled", false);

        ConfigurationSection punishment = config.getConfigurationSection("punishment");
        this.punishmentEnabled = bool(punishment, "enabled", true);
        this.punishmentRiseTicks = Math.max(
                0, punishment == null ? 8 : punishment.getInt("rise-ticks", 8)
        );
        this.punishmentRisePerTick = punishment == null
                ? 0.8 : nonNegative(punishment, "rise-per-tick", 0.8);
        this.punishmentFallStep = punishment == null
                ? 0.75 : Math.max(0.1, nonNegative(punishment, "fall-step-per-tick", 0.75));
        this.punishmentMaxFallTicks = Math.max(
                20, punishment == null ? 160 : punishment.getInt("maximum-fall-ticks", 160)
        );
        this.punishmentDamageMultiplier = punishment == null
                ? 1.0 : nonNegative(punishment, "damage-multiplier", 1.0);
        this.punishmentMaxDamage = punishment == null
                ? 20.0 : nonNegative(punishment, "maximum-damage", 20.0);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            return;
        }

        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        WrapperPlayClientPlayerFlying packet = new WrapperPlayClientPlayerFlying(event);
        boolean hasPosition = packet.hasPositionChanged();

        double x = 0.0;
        double y = 0.0;
        double z = 0.0;

        if (hasPosition) {
            com.github.retrooper.packetevents.protocol.world.Location location =
                    packet.getLocation();

            if (location == null
                    || !Double.isFinite(location.getX())
                    || !Double.isFinite(location.getY())
                    || !Double.isFinite(location.getZ())) {
                return;
            }

            x = location.getX();
            y = location.getY();
            z = location.getZ();
        }

        int queued = queuedSamples.incrementAndGet();
        if (queued > MAX_QUEUED_SAMPLES) {
            queuedSamples.decrementAndGet();
            return;
        }

        packetSamples.offer(new MovementSample(
                playerId,
                hasPosition,
                x,
                y,
                z,
                packet.isOnGround()
        ));
    }

    public void start() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            players.put(player.getUniqueId(), new PlayerState(player, newTracker()));
        }

        samplingTask = plugin.getServer().getScheduler().runTaskTimer(
                plugin,
                this::tick,
                1L,
                1L
        );
    }

    public void stop() {
        if (samplingTask != null) {
            samplingTask.cancel();
            samplingTask = null;
        }
        packetSamples.clear();
        queuedSamples.set(0);
        players.clear();
        punishments.clear();
    }

    public void grantVelocityGrace(Player player) {
        grantGrace(player, velocityGraceTicks);
    }

    public void grantTeleportGrace(Player player) {
        grantGrace(player, teleportGraceTicks);
    }

    public void remove(Player player) {
        players.remove(player.getUniqueId());
        punishments.remove(player.getUniqueId());
    }

    private void grantGrace(Player player, int ticks) {
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(),
                ignored -> new PlayerState(player, newTracker())
        );
        state.graceTicks = Math.max(state.graceTicks, ticks);
        state.hasPacketPosition = false;
        state.tracker.reset();
    }

    private void tick() {
        serverTick++;
        tickPunishments();

        for (Player player : plugin.getServer().getOnlinePlayers()) {
            players.computeIfAbsent(
                    player.getUniqueId(),
                    ignored -> new PlayerState(player, newTracker())
            );
        }

        drainPacketSamples();

        for (Player player : plugin.getServer().getOnlinePlayers()) {
            PlayerState state = players.get(player.getUniqueId());
            if (state == null) {
                continue;
            }

            if (state.graceTicks > 0) {
                state.graceTicks--;
            }
        }
    }

    private void drainPacketSamples() {
        MovementSample sample;

        while ((sample = packetSamples.poll()) != null) {
            queuedSamples.decrementAndGet();

            Player player = plugin.getServer().getPlayer(sample.playerId());
            if (player == null || !player.isOnline()) {
                players.remove(sample.playerId());
                continue;
            }

            PlayerState state = players.computeIfAbsent(
                    sample.playerId(),
                    ignored -> new PlayerState(player, newTracker())
            );

            if (!state.worldId.equals(player.getWorld().getUID())) {
                state.worldId = player.getWorld().getUID();
                state.graceTicks = Math.max(state.graceTicks, teleportGraceTicks);
                state.hasPacketPosition = false;
                state.tracker.reset();
                continue;
            }

            if (state.graceTicks > 0 || !isEligible(player)) {
                state.tracker.reset();
                state.hasPacketPosition = false;
                continue;
            }

            double deltaY = 0.0;

            if (sample.positionChanged()) {
                if (!state.hasPacketPosition) {
                    state.packetX = sample.x();
                    state.packetY = sample.y();
                    state.packetZ = sample.z();
                    state.hasPacketPosition = true;
                    continue;
                }

                deltaY = sample.y() - state.packetY;
                state.packetX = sample.x();
                state.packetY = sample.y();
                state.packetZ = sample.z();
            } else if (!state.hasPacketPosition) {
                continue;
            }

            SupportResult support = hasSupportAt(
                    player,
                    state.packetX,
                    state.packetY,
                    state.packetZ
            );

            if (support == SupportResult.UNKNOWN) {
                state.tracker.reset();
                continue;
            }

            boolean exempt = isMitigated(player, state.packetX, state.packetY, state.packetZ);

            boolean flagged = state.tracker.observe(
                    deltaY,
                    sample.clientOnGround(),
                    support == SupportResult.SUPPORTED,
                    exempt,
                    serverTick
            );

            if (flagged) {
                double detectedFallDistance = state.tracker.getFallDistance();
                state.violations = alerts.recordViolation(player, checkName,
                        "&7fallDistance=&e" + String.format(java.util.Locale.ROOT, "%.2f", detectedFallDistance)
                                + " &7airborneTicks=&f" + state.tracker.getAirborneTicks()
                                + " &7groundClaims=&f" + state.tracker.getConsecutiveGroundClaims());

                if (debug) {
                    plugin.getLogger().info(
                            "[CWguard debug] " + player.getName()
                                    + " check=" + checkName
                                    + " vl=" + state.violations
                                    + " fallDistance=" + detectedFallDistance
                                    + " airborneTicks=" + state.tracker.getAirborneTicks()
                                    + " groundClaims=" + state.tracker.getConsecutiveGroundClaims()
                    );
                }

                if (punishmentEnabled) {
                    startPunishment(player, state, detectedFallDistance);
                }
            }
        }
    }


    private void startPunishment(
            Player player,
            PlayerState playerState,
            double detectedFallDistance
    ) {
        UUID playerId = player.getUniqueId();
        if (punishments.containsKey(playerId)
                || !player.isOnline()
                || !isEligible(player)) {
            return;
        }

        Location origin = player.getLocation().clone();
        punishments.put(playerId, new PunishmentState(
                origin,
                Math.max(minimumFallDistance, detectedFallDistance),
                punishmentRiseTicks
        ));

        playerState.graceTicks = Math.max(playerState.graceTicks, teleportGraceTicks);
        playerState.hasPacketPosition = false;
        playerState.tracker.reset();
        player.setVelocity(new Vector(0.0, 0.0, 0.0));
    }

    /**
     * The rise phase uses short server teleports. The release phase moves the
     * player down in bounded steps and detects the actual collision surface,
     * then applies a fall DamageSource so protection/armor plugins can process it.
     */
    private void tickPunishments() {
        for (Map.Entry<UUID, PunishmentState> entry : punishments.entrySet()) {
            UUID playerId = entry.getKey();
            PunishmentState punishment = entry.getValue();
            Player player = plugin.getServer().getPlayer(playerId);

            if (player == null
                    || !player.isOnline()
                    || player.isDead()
                    || !player.getWorld().getUID().equals(punishment.worldId)
                    || !isEligible(player)) {
                punishments.remove(playerId, punishment);
                continue;
            }

            if (punishment.risingTicks > 0) {
                int completedRiseTicks =
                        punishment.totalRiseTicks - punishment.risingTicks + 1;
                double targetY = punishment.origin.getY()
                        + (completedRiseTicks * punishmentRisePerTick);

                if (targetY >= player.getWorld().getMaxHeight() - 2) {
                    punishment.risingTicks = 0;
                    continue;
                }

                Location target = punishment.origin.clone();
                target.setY(targetY);
                if (!hasClearance(player, target)
                        || !player.teleport(target, PlayerTeleportEvent.TeleportCause.PLUGIN)) {
                    punishment.risingTicks = 0;
                    continue;
                }

                punishment.riseDistance = Math.max(
                        punishment.riseDistance,
                        targetY - punishment.origin.getY()
                );
                player.setVelocity(new Vector(0.0, 0.0, 0.0));
                punishment.risingTicks--;
                continue;
            }

            if (++punishment.fallTicks > punishmentMaxFallTicks) {
                // Never force damage if the player cannot be brought to a known landing.
                punishments.remove(playerId, punishment);
                continue;
            }

            Location current = player.getLocation();
            Double landingY = findLandingY(
                    player,
                    current.getX(),
                    current.getY(),
                    current.getZ(),
                    punishmentFallStep
            );

            if (landingY != null && Double.isNaN(landingY)) {
                punishments.remove(playerId, punishment);
                continue;
            }

            if (landingY != null) {
                Location landing = current.clone();
                landing.setY(landingY);
                if (!player.teleport(landing, PlayerTeleportEvent.TeleportCause.PLUGIN)) {
                    punishments.remove(playerId, punishment);
                    continue;
                }

                punishment.fallDistance += Math.max(0.0, current.getY() - landingY);
                player.setFallDistance((float) punishment.fallDistance);

                if (!isMitigated(player, landing.getX(), landing.getY(), landing.getZ())) {
                    double damage = Math.min(
                            punishmentMaxDamage,
                            Math.ceil(Math.max(0.0, punishment.fallDistance - 3.0))
                                    * punishmentDamageMultiplier
                    );
                    if (damage > 0.0) {
                        player.damage(damage, DamageSource.builder(DamageType.FALL).build());
                    }
                }

                punishments.remove(playerId, punishment);
                continue;
            }

            double nextY = current.getY() - punishmentFallStep;
            if (nextY <= player.getWorld().getMinHeight() + 1.0) {
                punishments.remove(playerId, punishment);
                continue;
            }

            Location next = current.clone();
            next.setY(nextY);
            if (!player.teleport(next, PlayerTeleportEvent.TeleportCause.PLUGIN)) {
                punishments.remove(playerId, punishment);
                continue;
            }

            punishment.fallDistance += Math.max(0.0, current.getY() - nextY);
            player.setFallDistance((float) punishment.fallDistance);
        }
    }

    private boolean hasClearance(Player player, Location destination) {
        BoundingBox box = player.getBoundingBox();
        double offsetMinX = box.getMinX() - player.getX();
        double offsetMaxX = box.getMaxX() - player.getX();
        double offsetMinY = box.getMinY() - player.getY();
        double offsetMaxY = box.getMaxY() - player.getY();
        double offsetMinZ = box.getMinZ() - player.getZ();
        double offsetMaxZ = box.getMaxZ() - player.getZ();

        int minX = floor(destination.getX() + offsetMinX + 1.0E-5);
        int maxX = floor(destination.getX() + offsetMaxX - 1.0E-5);
        int minY = floor(destination.getY() + offsetMinY + 1.0E-5);
        int maxY = floor(destination.getY() + offsetMaxY - 1.0E-5);
        int minZ = floor(destination.getZ() + offsetMinZ + 1.0E-5);
        int maxZ = floor(destination.getZ() + offsetMaxZ - 1.0E-5);

        World world = destination.getWorld();
        if (world == null || minY < world.getMinHeight() || maxY >= world.getMaxHeight()) {
            return false;
        }

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                    return false;
                }
                for (int y = minY; y <= maxY; y++) {
                    if (!world.getBlockAt(x, y, z).isPassable()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * Returns the nearest collision top below the proposed feet position.
     * NaN means the relevant chunk is not loaded; null means no landing surface
     * exists within this downward step.
     */
    private Double findLandingY(
            Player player,
            double x,
            double y,
            double z,
            double maximumDrop
    ) {
        BoundingBox box = player.getBoundingBox();
        double offsetMinX = box.getMinX() - player.getX();
        double offsetMaxX = box.getMaxX() - player.getX();
        double offsetMinY = box.getMinY() - player.getY();
        double offsetMinZ = box.getMinZ() - player.getZ();
        double offsetMaxZ = box.getMaxZ() - player.getZ();

        double feetY = y + offsetMinY;
        double minX = x + offsetMinX + 0.01;
        double maxX = x + offsetMaxX - 0.01;
        double minZ = z + offsetMinZ + 0.01;
        double maxZ = z + offsetMaxZ - 0.01;

        World world = player.getWorld();
        int startX = floor(minX);
        int endX = floor(maxX);
        int startZ = floor(minZ);
        int endZ = floor(maxZ);
        int startY = floor(feetY + supportSurfaceEpsilon);
        int endY = floor(feetY - maximumDrop - supportTolerance);

        double bestTop = Double.NEGATIVE_INFINITY;
        for (int by = startY; by >= endY; by--) {
            if (by < world.getMinHeight() || by >= world.getMaxHeight()) {
                continue;
            }
            for (int bx = startX; bx <= endX; bx++) {
                for (int bz = startZ; bz <= endZ; bz++) {
                    if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                        return Double.NaN;
                    }

                    Block block = world.getBlockAt(bx, by, bz);
                    for (BoundingBox shape : block.getCollisionShape().getBoundingBoxes()) {
                        double topY = by + shape.getMaxY();
                        if (topY > feetY + supportSurfaceEpsilon
                                || topY < feetY - maximumDrop - supportTolerance) {
                            continue;
                        }

                        boolean overlapX = bx + shape.getMaxX() > minX
                                && bx + shape.getMinX() < maxX;
                        boolean overlapZ = bz + shape.getMaxZ() > minZ
                                && bz + shape.getMinZ() < maxZ;
                        if (overlapX && overlapZ) {
                            bestTop = Math.max(bestTop, topY);
                        }
                    }
                }
            }
        }

        return Double.isFinite(bestTop) ? bestTop - offsetMinY : null;
    }

    private boolean isEligible(Player player) {
        GameMode mode = player.getGameMode();

        if (ignoreCreative && mode == GameMode.CREATIVE) return false;
        if (ignoreSpectator && mode == GameMode.SPECTATOR) return false;
        if (player.isDead() || player.isSleeping()) return false;
        if (ignoreFlightAllowed && (player.getAllowFlight() || player.isFlying())) return false;
        if (ignoreVehicles && player.isInsideVehicle()) return false;
        if (ignoreLiquids && (player.isInWater() || player.isInLava())) return false;
        if (ignorePowderedSnow && player.isInPowderedSnow()) return false;
        if (ignoreClimbing && player.isClimbing()) return false;
        if (ignoreGliding && player.isGliding()) return false;
        if (ignoreSwimming && player.isSwimming()) return false;
        if (ignoreRiptiding && player.isRiptiding()) return false;
        if (ignoreNoGravity && !player.hasGravity()) return false;
        if (ignoreLevitation && player.hasPotionEffect(PotionEffectType.LEVITATION)) return false;
        if (ignoreSlowFalling && player.hasPotionEffect(PotionEffectType.SLOW_FALLING)) return false;

        return true;
    }

    private SupportResult hasSupportAt(Player player, double x, double y, double z) {
        BoundingBox current = player.getBoundingBox();
        double offsetMinX = current.getMinX() - player.getX();
        double offsetMaxX = current.getMaxX() - player.getX();
        double offsetMinY = current.getMinY() - player.getY();
        double offsetMinZ = current.getMinZ() - player.getZ();
        double offsetMaxZ = current.getMaxZ() - player.getZ();

        double feetY = y + offsetMinY;
        double minX = x + offsetMinX + 0.01;
        double maxX = x + offsetMaxX - 0.01;
        double minZ = z + offsetMinZ + 0.01;
        double maxZ = z + offsetMaxZ - 0.01;

        World world = player.getWorld();
        int startX = floor(minX);
        int endX = floor(maxX);
        int startZ = floor(minZ);
        int endZ = floor(maxZ);
        int startY = floor(feetY - supportTolerance);
        int endY = floor(feetY + supportSurfaceEpsilon);

        for (int bx = startX; bx <= endX; bx++) {
            for (int bz = startZ; bz <= endZ; bz++) {
                if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                    return SupportResult.UNKNOWN;
                }

                for (int by = startY; by <= endY; by++) {
                    if (by < world.getMinHeight() || by >= world.getMaxHeight()) {
                        continue;
                    }

                    Block block = world.getBlockAt(bx, by, bz);
                    for (BoundingBox shape : block.getCollisionShape().getBoundingBoxes()) {
                        double topY = by + shape.getMaxY();

                        if (topY < feetY - supportTolerance
                                || topY > feetY + supportSurfaceEpsilon) {
                            continue;
                        }

                        boolean overlapX = bx + shape.getMaxX() > minX
                                && bx + shape.getMinX() < maxX;
                        boolean overlapZ = bz + shape.getMaxZ() > minZ
                                && bz + shape.getMinZ() < maxZ;

                        if (overlapX && overlapZ) {
                            return SupportResult.SUPPORTED;
                        }
                    }
                }
            }
        }

        return SupportResult.UNSUPPORTED;
    }

    private boolean isMitigated(Player player, double x, double y, double z) {
        if (ignoreLiquids && (player.isInWater() || player.isInLava())) return true;
        if (ignoreGliding && player.isGliding()) return true;
        if (ignoreSwimming && player.isSwimming()) return true;
        if (ignoreRiptiding && player.isRiptiding()) return true;
        if (ignoreClimbing && player.isClimbing()) return true;
        if (ignorePowderedSnow && player.isInPowderedSnow()) return true;
        if (ignoreLevitation && player.hasPotionEffect(PotionEffectType.LEVITATION)) return true;
        if (ignoreSlowFalling && player.hasPotionEffect(PotionEffectType.SLOW_FALLING)) return true;

        if (!ignoreMitigationBlocks) {
            return false;
        }

        BoundingBox current = player.getBoundingBox();
        double dxMin = current.getMinX() - player.getX();
        double dxMax = current.getMaxX() - player.getX();
        double dyMin = current.getMinY() - player.getY();
        double dyMax = current.getMaxY() - player.getY();
        double dzMin = current.getMinZ() - player.getZ();
        double dzMax = current.getMaxZ() - player.getZ();

        double minX = x + dxMin;
        double maxX = x + dxMax;
        double minY = y + dyMin;
        double maxY = y + dyMax;
        double minZ = z + dzMin;
        double maxZ = z + dzMax;

        World world = player.getWorld();
        for (int bx = floor(minX); bx <= floor(maxX); bx++) {
            for (int by = floor(minY); by <= floor(maxY); by++) {
                for (int bz = floor(minZ); bz <= floor(maxZ); bz++) {
                    if (by < world.getMinHeight() || by >= world.getMaxHeight()) {
                        continue;
                    }
                    if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                        return true;
                    }

                    Block block = world.getBlockAt(bx, by, bz);
                    if (block.isLiquid()) {
                        return true;
                    }
                    if (block.getBlockData() instanceof Waterlogged waterlogged
                            && waterlogged.isWaterlogged()) {
                        return true;
                    }

                    String type = block.getType().name();
                    if (isMitigationBlock(type)) {
                        return true;
                    }
                }
            }
        }

        // Include a block directly below the feet (landing surface).
        int belowY = floor(minY - 0.01);
        for (int bx = floor(minX); bx <= floor(maxX); bx++) {
            for (int bz = floor(minZ); bz <= floor(maxZ); bz++) {
                if (belowY < world.getMinHeight() || belowY >= world.getMaxHeight()) {
                    continue;
                }
                if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                    return true;
                }

                Block block = world.getBlockAt(bx, belowY, bz);
                if (isMitigationBlock(block.getType().name())) {
                    return true;
                }
            }
        }

        return false;
    }

    private boolean isMitigationBlock(String materialName) {
        if (mitigationBlockNames.contains(materialName)) {
            return true;
        }
        return materialName.endsWith("_BED");
    }

    private NoFallEvidenceTracker newTracker() {
        return new NoFallEvidenceTracker(
                minimumFallDistance,
                downwardStepEpsilon,
                upwardResetThreshold,
                minimumAirborneTicks,
                requiredGroundClaims
        );
    }

    private static double nonNegative(ConfigurationSection section, String path, double fallback) {
        double value = section.getDouble(path, fallback);
        return Double.isFinite(value) && value >= 0.0 ? value : fallback;
    }

    private static boolean bool(ConfigurationSection section, String path, boolean fallback) {
        return section == null ? fallback : section.getBoolean(path, fallback);
    }

    private static int floor(double value) {
        return (int) Math.floor(value);
    }

    private enum SupportResult {
        SUPPORTED,
        UNSUPPORTED,
        UNKNOWN
    }

    private record MovementSample(
            UUID playerId,
            boolean positionChanged,
            double x,
            double y,
            double z,
            boolean clientOnGround
    ) {}

    private static final class PunishmentState {
        private final Location origin;
        private final UUID worldId;
        private final int totalRiseTicks;
        private int risingTicks;
        private int fallTicks;
        private double riseDistance;
        private double fallDistance;

        private PunishmentState(
                Location origin,
                double detectedFallDistance,
                int riseTicks
        ) {
            this.origin = origin.clone();
            this.worldId = origin.getWorld().getUID();
            this.totalRiseTicks = riseTicks;
            this.risingTicks = riseTicks;
            this.fallDistance = detectedFallDistance;
        }
    }

    private static final class PlayerState {
        private final NoFallEvidenceTracker tracker;
        private UUID worldId;
        private boolean hasPacketPosition;
        private double packetX;
        private double packetY;
        private double packetZ;
        private int graceTicks;
        private int violations;

        private PlayerState(Player player, NoFallEvidenceTracker tracker) {
            this.tracker = tracker;
            this.worldId = player.getWorld().getUID();
        }
    }
}
