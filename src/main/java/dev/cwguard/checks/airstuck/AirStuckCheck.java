package dev.cwguard.checks.airstuck;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerInput;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
import org.bukkit.GameMode;
import org.bukkit.Location;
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

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * AirStuck check:
 * - reads client movement packets through PacketEvents;
 * - parses packets on PacketEvents' networking thread without touching Bukkit;
 * - queues immutable snapshots and evaluates them on the main server thread;
 * - uses server collision shapes and server context for the decision.
 *
 * It sends staff alerts and can return a confirmed AirStuck player to the
 * last server-confirmed grounded position from the current jump.
 */
public final class AirStuckCheck implements PacketCheck {

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final int minimumStillTicks;
    private final int minimumAirborneTicks;
    private final int repeatFlagIntervalTicks;
    private final int velocityGraceTicks;
    private final int teleportGraceTicks;
    private final int respawnGraceTicks;
    private final long maximumSampleIntervalNanos;

    private final double verticalEpsilon;
    private final double horizontalMotionThreshold;
    private final double fullStationaryDistance;
    private final double downwardEvidenceDelta;
    private final double minimumFallDistance;
    private final double supportTolerance;
    private final double supportSurfaceEpsilon;
    private final boolean groundCheckEnabled;
    private final double groundVerticalDelta;
    private final double groundVerticalVelocity;
    private final int groundRequiredTicks;
    private final int groundMaximumEvidenceGapTicks;
    private final int groundRepeatIntervalTicks;
    private final int groundHeartbeatRequiredTicks;
    private final int groundMinimumClientTicksWithoutPosition;
    private final long groundMaximumClientTickEndGapNanos;
    private final int groundInputRequiredTicks;
    private final int groundMinimumInputTicksWithoutPosition;

    private final boolean ignoreCreative;
    private final boolean ignoreSpectator;
    private final boolean ignoreFlightAllowed;
    private final boolean ignoreGliding;
    private final boolean ignoreSwimming;
    private final boolean ignoreRiptiding;
    private final boolean ignoreVehicles;
    private final boolean ignoreLiquids;
    private final boolean ignorePowderedSnow;
    private final boolean ignoreClimbing;
    private final boolean ignoreLevitation;
    private final boolean ignoreSlowFalling;
    private final boolean ignoreNoGravity;
    private final boolean ignoreSpecialBlocks;
    private final boolean debug;
    private final boolean returnToJumpOrigin;

    private final Map<UUID, PlayerState> players = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<MovementPacketSample> packetSamples =
            new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<MovementInputSample> inputSamples =
            new ConcurrentLinkedQueue<>();

    private BukkitTask samplingTask;
    private long serverTick;

    public AirStuckCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "AirStuck");

        this.minimumStillTicks = Math.max(2, config.getInt("minimum-still-ticks", 8));
        this.minimumAirborneTicks = Math.max(1, config.getInt("minimum-airborne-ticks", 4));
        this.repeatFlagIntervalTicks = Math.max(1, config.getInt("repeat-flag-interval-ticks", 20));
        this.velocityGraceTicks = Math.max(0, config.getInt("grace-after-velocity-ticks", 10));
        this.teleportGraceTicks = Math.max(0, config.getInt("grace-after-teleport-ticks", 20));
        this.respawnGraceTicks = Math.max(0, config.getInt("grace-after-respawn-ticks", 20));
        this.maximumSampleIntervalNanos = Math.max(
                50L,
                config.getLong("maximum-sample-interval-ms", 150L)
        ) * 1_000_000L;

        this.verticalEpsilon = nonNegative(config, "vertical-delta-epsilon", 0.0001);
        this.horizontalMotionThreshold = nonNegative(
                config, "horizontal-motion-threshold", 0.01
        );
        this.fullStationaryDistance = nonNegative(
                config, "full-stationary-distance", 0.0001
        );
        this.downwardEvidenceDelta = nonNegative(
                config, "downward-evidence-delta", 0.02
        );
        this.minimumFallDistance = nonNegative(
                config, "minimum-fall-distance", 0.25
        );
        this.supportTolerance = nonNegative(config, "support-tolerance", 0.08);
        this.supportSurfaceEpsilon = nonNegative(
                config, "support-surface-epsilon", 0.02
        );

        ConfigurationSection ground = config.getConfigurationSection("ground");
        // Ground evidence is handled by the dedicated AirStuck-Ground check.
        // Keep this legacy path disabled even when an old config still has it.
        this.groundCheckEnabled = false;
        this.groundVerticalDelta = nonNegative(ground, "maximum-vertical-delta", 0.01);
        this.groundVerticalVelocity = nonNegative(ground, "maximum-vertical-velocity", 0.03);
        this.groundRequiredTicks = Math.max(3, integer(ground, "required-suspicious-ticks", 8));
        this.groundMaximumEvidenceGapTicks = Math.max(1, integer(ground, "maximum-evidence-gap-ticks", 40));
        this.groundRepeatIntervalTicks = Math.max(20, integer(ground, "repeat-flag-interval-ticks", 60));
        this.groundHeartbeatRequiredTicks = Math.max(2, integer(ground, "required-heartbeat-ticks", 4));
        this.groundMinimumClientTicksWithoutPosition = Math.max(
                22, integer(ground, "minimum-client-ticks-without-position", 30)
        );
        this.groundMaximumClientTickEndGapNanos = Math.max(
                100L, ground == null ? 250L : ground.getLong("maximum-client-tick-end-gap-ms", 250L)
        ) * 1_000_000L;
        this.groundInputRequiredTicks = Math.max(2, integer(ground, "required-input-mismatch-ticks", 4));
        this.groundMinimumInputTicksWithoutPosition = Math.max(
                3, integer(ground, "minimum-input-ticks-without-position", 8)
        );

        ConfigurationSection exemptions = config.getConfigurationSection("exemptions");
        this.ignoreCreative = bool(exemptions, "creative", true);
        this.ignoreSpectator = bool(exemptions, "spectator", true);
        this.ignoreFlightAllowed = bool(exemptions, "flight-allowed", true);
        this.ignoreGliding = bool(exemptions, "gliding", true);
        this.ignoreSwimming = bool(exemptions, "swimming", true);
        this.ignoreRiptiding = bool(exemptions, "riptiding", true);
        this.ignoreVehicles = bool(exemptions, "vehicles", true);
        this.ignoreLiquids = bool(exemptions, "liquids", true);
        this.ignorePowderedSnow = bool(exemptions, "powdered-snow", true);
        this.ignoreClimbing = bool(exemptions, "climbing", true);
        this.ignoreLevitation = bool(exemptions, "levitation", true);
        this.ignoreSlowFalling = bool(exemptions, "slow-falling", true);
        this.ignoreNoGravity = bool(exemptions, "no-gravity", true);
        this.ignoreSpecialBlocks = bool(exemptions, "special-blocks", true);

        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = bool(debugSection, "enabled", false);

        ConfigurationSection punishment = config.getConfigurationSection("punishment");
        this.returnToJumpOrigin = bool(punishment, "return-to-jump-origin", true);
    }

    /**
     * Called on PacketEvents' networking thread. Never use Bukkit objects here.
     */
    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        long receivedAtNanos = System.nanoTime();
        if (event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END) {
            packetSamples.offer(MovementPacketSample.clientTickEnd(playerId, receivedAtNanos));
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.PLAYER_INPUT) {
            WrapperPlayClientPlayerInput input = new WrapperPlayClientPlayerInput(event);
            inputSamples.offer(new MovementInputSample(
                    playerId,
                    input.isForward(),
                    input.isBackward(),
                    input.isLeft(),
                    input.isRight(),
                    input.isJump(),
                    input.isShift(),
                    receivedAtNanos
            ));
            return;
        }

        if (!WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            return;
        }

        WrapperPlayClientPlayerFlying packet = new WrapperPlayClientPlayerFlying(event);

        if (!packet.hasPositionChanged()) {
            packetSamples.offer(new MovementPacketSample(
                    playerId, false, false, 0.0, 0.0, 0.0, packet.isOnGround(), receivedAtNanos
            ));
            return;
        }

        com.github.retrooper.packetevents.protocol.world.Location location =
                packet.getLocation();

        if (location == null
                || !Double.isFinite(location.getX())
                || !Double.isFinite(location.getY())
                || !Double.isFinite(location.getZ())) {
            return;
        }

        packetSamples.offer(new MovementPacketSample(
                playerId,
                false,
                true,
                location.getX(),
                location.getY(),
                location.getZ(),
                packet.isOnGround(),
                receivedAtNanos
        ));
    }

    public void start() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            players.put(player.getUniqueId(), new PlayerState(player, newTracker(), newGroundTracker()));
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
        packetSamples.clear();
        inputSamples.clear();
    }

    public void grantVelocityGrace(Player player) {
        grantGrace(player, velocityGraceTicks);
    }

    public void grantTeleportGrace(Player player) {
        grantGrace(player, teleportGraceTicks);
        PlayerState state = players.get(player.getUniqueId());
        if (state != null) {
            state.lastGroundedLocation = null;
        }
    }

    public void grantRespawnGrace(Player player) {
        grantGrace(player, respawnGraceTicks);
        PlayerState state = players.get(player.getUniqueId());
        if (state != null) {
            state.lastGroundedLocation = null;
        }
    }

    public void remove(Player player) {
        players.remove(player.getUniqueId());
    }

    private void grantGrace(Player player, int ticks) {
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(),
                ignored -> new PlayerState(player, newTracker(), newGroundTracker())
        );
        state.graceTicks = Math.max(state.graceTicks, ticks);
        state.groundTracker.reset();
        state.inputMismatchTrackerReset();
        state.packetPositionInitialized = false;
        state.pendingPacketSamples = 0;
        state.pendingPacketDeltaX = 0.0;
        state.pendingPacketDeltaY = 0.0;
        state.pendingPacketDeltaZ = 0.0;
        resetMovementState(player, state);
    }

    private void sampleOnlinePlayers() {
        serverTick++;

        for (Player player : plugin.getServer().getOnlinePlayers()) {
            players.computeIfAbsent(
                    player.getUniqueId(),
                    ignored -> new PlayerState(player, newTracker(), newGroundTracker())
            );
        }

        drainInputSamples();
        drainPacketSamples();

        for (Player player : plugin.getServer().getOnlinePlayers()) {
            long nowNanos = System.nanoTime();
            PlayerState state = players.get(player.getUniqueId());
            if (state == null) {
                continue;
            }

            if (!state.worldId.equals(player.getWorld().getUID())) {
                    state.worldId = player.getWorld().getUID();
                state.graceTicks = teleportGraceTicks;
                state.groundTracker.reset();
                state.packetPositionInitialized = false;
                resetClientPositionHeartbeat(state);
                resetMovementState(player, state);
                continue;
            }

            if (state.graceTicks > 0) {
                state.graceTicks--;
                state.groundTracker.reset();
                resetClientPositionHeartbeat(state);
                resetMovementState(player, state);
                continue;
            }

            if (!isEligible(player)) {
                state.groundTracker.reset();
                resetClientPositionHeartbeat(state);
                resetMovementState(player, state);
                continue;
            }

            if (state.lastSampleNanos != 0L
                    && nowNanos - state.lastSampleNanos > maximumSampleIntervalNanos) {
                // A long server tick is inconclusive; do not treat it as player freeze.
                state.groundTracker.reset();
                resetClientPositionHeartbeat(state);
                resetMovementState(player, state);
                continue;
            }

            SupportResult support = findSupport(player);
            if (support != SupportResult.UNSUPPORTED) {
                // Save the last server-confirmed support position. This is the launch
                // point to return to if the player later freezes in mid-air.
                if (support == SupportResult.SUPPORTED) {
                    state.lastGroundedLocation = player.getLocation().clone();
                    evaluateGroundCheck(player, state, serverTick);
                } else {
                    state.groundTracker.reset();
                    resetClientPositionHeartbeat(state);
                }
                // Supported or unknown (e.g. unloaded neighboring chunk): no AirStuck evidence.
                resetMovementState(player, state);
                continue;
            }

            state.groundTracker.reset();
            if (ignoreSpecialBlocks && touchesSpecialBlock(player)) {
                resetClientPositionHeartbeat(state);
                resetMovementState(player, state);
                continue;
            }

            double x = player.getX();
            double y = player.getY();
            double z = player.getZ();

            double deltaX = x - state.lastX;
            double deltaY = y - state.lastY;
            double deltaZ = z - state.lastZ;

            // Prefer movement deltas reported by PacketEvents when available.
            // These are client claims, so they are combined with server-side
            // collision and player-state checks rather than trusted in isolation.
            if (state.pendingPacketSamples > 0) {
                deltaX = state.pendingPacketDeltaX;
                deltaY = state.pendingPacketDeltaY;
                deltaZ = state.pendingPacketDeltaZ;
            }

            state.pendingPacketSamples = 0;
            state.pendingPacketDeltaX = 0.0;
            state.pendingPacketDeltaY = 0.0;
            state.pendingPacketDeltaZ = 0.0;

            state.airborneTicks++;

            boolean hasFallDistanceEvidence =
                    player.getFallDistance() >= minimumFallDistance;

            boolean candidate = state.tracker.observe(
                    deltaX,
                    deltaY,
                    deltaZ,
                    false,
                    true,
                    hasFallDistanceEvidence,
                    state.airborneTicks >= minimumAirborneTicks,
                    serverTick
            );

            if (candidate) {
                state.violations = alerts.recordViolation(player, checkName + " (Air)",
                        "&7frozenTicks=&e" + state.tracker.getFrozenTicks()
                                + " &7fallDistance=&f" + String.format(java.util.Locale.ROOT, "%.2f", player.getFallDistance())
                                + " &7airborneTicks=&f" + state.airborneTicks);

                Location launchPosition = state.lastGroundedLocation;
                if (returnToJumpOrigin
                        && launchPosition != null
                        && launchPosition.getWorld() != null
                        && launchPosition.getWorld().getUID().equals(player.getWorld().getUID())) {
                    player.teleport(
                            launchPosition.clone(),
                            PlayerTeleportEvent.TeleportCause.PLUGIN
                    );
                }

                if (debug) {
                    plugin.getLogger().info(
                            "[CWguard debug] " + player.getName()
                                    + " check=" + checkName + " (Air)"
                                    + " vl=" + state.violations
                                    + " frozenTicks=" + state.tracker.getFrozenTicks()
                                    + " fallDistance=" + player.getFallDistance()
                                    + " packetGround=" + state.lastPacketOnGround
                                    + " packetSamples=" + state.lastPacketCount
                                    + " delta=(" + deltaX + "," + deltaY + "," + deltaZ + ")"
                    );
                }
            }

            state.lastX = x;
            state.lastY = y;
            state.lastZ = z;
            state.lastSampleNanos = nowNanos;
            state.lastPacketCount = 0;
            state.pendingClientGroundPackets = 0;
            state.pendingClientAirbornePackets = 0;
        }
    }

    private void drainInputSamples() {
        MovementInputSample sample;
        while ((sample = inputSamples.poll()) != null) {
            PlayerState state = players.get(sample.playerId());
            if (state == null) {
                continue;
            }

            boolean hadDirectionalInput = state.hasDirectionalInput();
            state.inputForward = sample.forward();
            state.inputBackward = sample.backward();
            state.inputLeft = sample.left();
            state.inputRight = sample.right();
            state.inputJump = sample.jump();
            state.inputShift = sample.shift();

            boolean hasDirectionalInput = state.hasDirectionalInput();
            if (!hasDirectionalInput || sample.jump()) {
                state.inputStartTick = Long.MIN_VALUE;
                state.groundTracker.resetInputEvidence();
            } else if (!hadDirectionalInput) {
                state.inputStartTick = serverTick;
            }
        }
    }

    private void drainPacketSamples() {
        MovementPacketSample sample;
        while ((sample = packetSamples.poll()) != null) {
            PlayerState state = players.get(sample.playerId());
            if (state == null) {
                continue;
            }

            if (sample.clientTickEnd()) {
                // Vanilla clients emit CLIENT_TICK_END every client tick.
                // Count consecutive active client ticks without a position packet.
                long previousTickEnd = state.lastClientTickEndNanos;
                if (previousTickEnd == 0L
                        || sample.receivedAtNanos() - previousTickEnd
                        > groundMaximumClientTickEndGapNanos) {
                    state.clientTicksSincePositionPacket = 1;
                } else if (state.clientTicksSincePositionPacket
                        < groundMinimumClientTicksWithoutPosition) {
                    state.clientTicksSincePositionPacket++;
                }
                state.lastClientTickEndNanos = sample.receivedAtNanos();
                continue;
            }

            state.lastPacketOnGround = sample.clientOnGround();
            state.lastPacketCount++;
            if (sample.clientOnGround()) {
                state.pendingClientGroundPackets++;
            } else {
                state.pendingClientAirbornePackets++;
            }

            if (!sample.positionChanged()) {
                continue;
            }

            // A real position packet resets the heartbeat timer. Rotation-only
            // and status-only packets do not, so an AirStuck module that suppresses
            // position updates can still be noticed while the camera is rotating.
            state.clientTicksSincePositionPacket = 0;

            if (state.packetPositionInitialized) {
                state.pendingPacketDeltaX += sample.x() - state.packetX;
                state.pendingPacketDeltaY += sample.y() - state.packetY;
                state.pendingPacketDeltaZ += sample.z() - state.packetZ;
                state.pendingPacketSamples++;
            }

            state.packetX = sample.x();
            state.packetY = sample.y();
            state.packetZ = sample.z();
            state.packetPositionInitialized = true;
        }
    }

    private boolean isEligible(Player player) {
        GameMode mode = player.getGameMode();

        if (ignoreCreative && mode == GameMode.CREATIVE) {
            return false;
        }
        if (ignoreSpectator && mode == GameMode.SPECTATOR) {
            return false;
        }
        if (player.isDead() || player.isSleeping()) {
            return false;
        }
        if (ignoreFlightAllowed && (player.getAllowFlight() || player.isFlying())) {
            return false;
        }
        if (ignoreGliding && player.isGliding()) {
            return false;
        }
        if (ignoreSwimming && player.isSwimming()) {
            return false;
        }
        if (ignoreRiptiding && player.isRiptiding()) {
            return false;
        }
        if (ignoreVehicles && player.isInsideVehicle()) {
            return false;
        }
        if (ignoreLiquids && (player.isInWater() || player.isInLava())) {
            return false;
        }
        if (ignorePowderedSnow && player.isInPowderedSnow()) {
            return false;
        }
        if (ignoreClimbing && player.isClimbing()) {
            return false;
        }
        if (ignoreNoGravity && !player.hasGravity()) {
            return false;
        }
        if (ignoreLevitation && player.hasPotionEffect(PotionEffectType.LEVITATION)) {
            return false;
        }
        if (ignoreSlowFalling && player.hasPotionEffect(PotionEffectType.SLOW_FALLING)) {
            return false;
        }

        return true;
    }

    private SupportResult findSupport(Player player) {
        BoundingBox box = player.getBoundingBox();
        World world = player.getWorld();
        double feetY = box.getMinY();

        int minX = floor(box.getMinX() + 1.0E-5);
        int maxX = floor(box.getMaxX() - 1.0E-5);
        int minZ = floor(box.getMinZ() + 1.0E-5);
        int maxZ = floor(box.getMaxZ() - 1.0E-5);

        int minY = floor(feetY - supportTolerance);
        int maxY = floor(feetY + supportSurfaceEpsilon);

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                    return SupportResult.UNKNOWN;
                }

                for (int y = minY; y <= maxY; y++) {
                    if (y < world.getMinHeight() || y >= world.getMaxHeight()) {
                        continue;
                    }

                    Block block = world.getBlockAt(x, y, z);

                    for (BoundingBox local : block.getCollisionShape().getBoundingBoxes()) {
                        double topY = y + local.getMaxY();

                        if (topY < feetY - supportTolerance
                                || topY > feetY + supportSurfaceEpsilon) {
                            continue;
                        }

                        boolean overlapX = x + local.getMaxX() > box.getMinX()
                                && x + local.getMinX() < box.getMaxX();
                        boolean overlapZ = z + local.getMaxZ() > box.getMinZ()
                                && z + local.getMinZ() < box.getMaxZ();

                        if (overlapX && overlapZ) {
                            return SupportResult.SUPPORTED;
                        }
                    }
                }
            }
        }

        return SupportResult.UNSUPPORTED;
    }

    private boolean touchesSpecialBlock(Player player) {
        BoundingBox box = player.getBoundingBox();
        World world = player.getWorld();

        int minX = floor(box.getMinX() + 1.0E-5);
        int maxX = floor(box.getMaxX() - 1.0E-5);
        int minY = floor(box.getMinY() + 1.0E-5);
        int maxY = floor(box.getMaxY() - 1.0E-5);
        int minZ = floor(box.getMinZ() + 1.0E-5);
        int maxZ = floor(box.getMaxZ() - 1.0E-5);

        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (y < world.getMinHeight() || y >= world.getMaxHeight()) {
                        continue;
                    }
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                        return true;
                    }

                    Block block = world.getBlockAt(x, y, z);

                    if (block.isLiquid()) {
                        return true;
                    }

                    if (block.getBlockData() instanceof Waterlogged waterlogged
                            && waterlogged.isWaterlogged()) {
                        return true;
                    }

                    String type = block.getType().name();
                    if (type.equals("COBWEB")
                            || type.equals("SCAFFOLDING")
                            || type.equals("BUBBLE_COLUMN")
                            || type.equals("HONEY_BLOCK")
                            || type.equals("SLIME_BLOCK")
                            || type.equals("SWEET_BERRY_BUSH")
                            || type.equals("POWDER_SNOW")
                            || type.equals("NETHER_PORTAL")
                            || type.equals("END_PORTAL")
                            || type.equals("END_GATEWAY")
                            || type.endsWith("_LADDER")
                            || type.endsWith("_VINES")
                            || type.equals("VINE")) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    private void evaluateGroundCheck(Player player, PlayerState state, long tick) {
        if (!groundCheckEnabled) {
            state.groundTracker.reset();
            return;
        }

        // First evidence source: the client explicitly claims airborne while
        // the server's collision shapes prove that the player is standing.
        boolean hasClientMovementSample = state.lastPacketCount > 0;
        boolean clientClaimsAirborne = hasClientMovementSample
                && state.pendingClientAirbornePackets > 0
                && state.pendingClientGroundPackets == 0;

        double serverDeltaY = player.getY() - state.lastY;
        double verticalVelocity = player.getVelocity().getY();
        boolean verticallyStable = Math.abs(serverDeltaY) <= groundVerticalDelta
                && Math.abs(verticalVelocity) <= groundVerticalVelocity;

        boolean violation = state.groundTracker.observe(
                true,
                hasClientMovementSample,
                clientClaimsAirborne,
                verticallyStable,
                tick
        );

        // CLIENT_TICK_END proves that the client is still ticking. Vanilla
        // sends a position heartbeat at least every 20 ticks while idle.
        boolean clientTickStreamActive = state.lastClientTickEndNanos > 0L
                && System.nanoTime() - state.lastClientTickEndNanos
                <= groundMaximumClientTickEndGapNanos;
        boolean positionHeartbeatMissing = clientTickStreamActive
                && state.clientTicksSincePositionPacket >= groundMinimumClientTicksWithoutPosition;

        if (!violation) {
            violation = state.groundTracker.observeMissingPositionHeartbeat(
                    true,
                    positionHeartbeatMissing,
                    verticallyStable,
                    tick
            );
        }

        // Some AirStuck variants only suppress movement while a key is held.
        // PLAYER_INPUT is sent when the key state changes, so retain that state
        // and compare it with real position updates on a clear server-side path.
        double horizontalDelta = Math.hypot(
                player.getX() - state.lastX,
                player.getZ() - state.lastZ
        );
        boolean horizontalStable = horizontalDelta <= 0.001;
        boolean directionalInput = state.hasDirectionalInput()
                && !state.inputJump
                && state.inputStartTick != Long.MIN_VALUE
                && tick - state.inputStartTick >= 2L;
        boolean clearMovementPath = directionalInput && hasClearGroundMovementPath(player, state);
        boolean inputSuppressionCandidate = clientTickStreamActive
                && state.clientTicksSincePositionPacket >= groundMinimumInputTicksWithoutPosition
                && directionalInput
                && horizontalStable
                && verticallyStable
                && clearMovementPath;

        if (!violation) {
            violation = state.groundTracker.observeSuppressedMovementInput(
                    true,
                    inputSuppressionCandidate,
                    tick
            );
        }

        if (debug && tick - state.lastGroundDebugTick >= 60L) {
            state.lastGroundDebugTick = tick;
            plugin.getLogger().info(
                    "[CWguard debug] " + player.getName()
                            + " check=" + checkName + " (Ground probe)"
                            + " tickStreamActive=" + clientTickStreamActive
                            + " clientTicksWithoutPosition=" + state.clientTicksSincePositionPacket
                            + " packetCount=" + state.lastPacketCount
                            + " clientOnGround=" + state.lastPacketOnGround
                            + " input=(" + state.inputForward + "," + state.inputBackward
                            + "," + state.inputLeft + "," + state.inputRight + ")"
                            + " clearPath=" + clearMovementPath
                            + " horizontalDelta=" + horizontalDelta
            );
        }

        if (violation) {
            int violations = alerts.recordViolation(player, checkName + " (Ground)",
                    "&7suspiciousTicks=&e" + state.groundTracker.getSuspiciousTicks()
                            + " &7heartbeatTicks=&f" + state.groundTracker.getHeartbeatSuspiciousTicks()
                            + " &7noPositionTicks=&f" + state.clientTicksSincePositionPacket
                            + " &7clearPath=&e" + clearMovementPath);
            if (debug) {
                plugin.getLogger().info(
                        "[CWguard debug] " + player.getName()
                                + " check=" + checkName + " (Ground)"
                                + " vl=" + violations
                                + " suspiciousTicks=" + state.groundTracker.getSuspiciousTicks()
                                + " heartbeatTicks=" + state.groundTracker.getHeartbeatSuspiciousTicks()
                                + " clientTicksWithoutPosition=" + state.clientTicksSincePositionPacket
                                + " tickStreamActive=" + clientTickStreamActive
                                + " packetCount=" + state.lastPacketCount
                );
            }
        }
    }

    private void resetClientPositionHeartbeat(PlayerState state) {
        state.clientTicksSincePositionPacket = 0;
        state.lastClientTickEndNanos = 0L;
        state.inputStartTick = Long.MIN_VALUE;
        state.groundTracker.resetInputEvidence();
    }

    private boolean hasClearGroundMovementPath(Player player, PlayerState state) {
        double forward = (state.inputForward ? 1.0 : 0.0)
                - (state.inputBackward ? 1.0 : 0.0);
        double strafe = (state.inputRight ? 1.0 : 0.0)
                - (state.inputLeft ? 1.0 : 0.0);
        if (forward == 0.0 && strafe == 0.0) {
            return false;
        }

        double yaw = Math.toRadians(player.getLocation().getYaw());
        double forwardX = -Math.sin(yaw);
        double forwardZ = Math.cos(yaw);
        double rightX = -forwardZ;
        double rightZ = forwardX;

        double dx = forward * forwardX + strafe * rightX;
        double dz = forward * forwardZ + strafe * rightZ;
        double length = Math.hypot(dx, dz);
        if (length < 1.0E-6) {
            return false;
        }

        dx = dx / length * 0.25;
        dz = dz / length * 0.25;

        BoundingBox box = player.getBoundingBox();
        BoundingBox probe = new BoundingBox(
                box.getMinX() + dx,
                box.getMinY(),
                box.getMinZ() + dz,
                box.getMaxX() + dx,
                box.getMaxY(),
                box.getMaxZ() + dz
        );

        World world = player.getWorld();
        int minX = floor(probe.getMinX() + 1.0E-5);
        int maxX = floor(probe.getMaxX() - 1.0E-5);
        int minY = floor(probe.getMinY() + 1.0E-5);
        int maxY = floor(probe.getMaxY() - 1.0E-5);
        int minZ = floor(probe.getMinZ() + 1.0E-5);
        int maxZ = floor(probe.getMaxZ() - 1.0E-5);

        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (y < world.getMinHeight() || y >= world.getMaxHeight()
                            || !world.isChunkLoaded(x >> 4, z >> 4)) {
                        return false;
                    }

                    Block block = world.getBlockAt(x, y, z);
                    for (BoundingBox local : block.getCollisionShape().getBoundingBoxes()) {
                        BoundingBox collision = new BoundingBox(
                                x + local.getMinX(),
                                y + local.getMinY(),
                                z + local.getMinZ(),
                                x + local.getMaxX(),
                                y + local.getMaxY(),
                                z + local.getMaxZ()
                        );
                        if (collision.overlaps(probe)) {
                            return false;
                        }
                    }
                }
            }
        }

        // Nearby entities can legitimately block a player's movement.
        return player.getNearbyEntities(0.8, 1.8, 0.8).isEmpty();
    }

    private void resetMovementState(Player player, PlayerState state) {
        state.tracker.reset();
        state.airborneTicks = 0;
        state.lastX = player.getX();
        state.lastY = player.getY();
        state.lastZ = player.getZ();
        state.lastSampleNanos = System.nanoTime();
        state.pendingPacketSamples = 0;
        state.pendingPacketDeltaX = 0.0;
        state.pendingPacketDeltaY = 0.0;
        state.pendingPacketDeltaZ = 0.0;
        state.pendingClientGroundPackets = 0;
        state.pendingClientAirbornePackets = 0;
        state.lastPacketCount = 0;
    }

    private AirStuckEvidenceTracker newTracker() {
        return new AirStuckEvidenceTracker(
                minimumStillTicks,
                verticalEpsilon,
                horizontalMotionThreshold,
                fullStationaryDistance,
                downwardEvidenceDelta,
                repeatFlagIntervalTicks
        );
    }

    private AirStuckGroundEvidenceTracker newGroundTracker() {
        return new AirStuckGroundEvidenceTracker(
                groundRequiredTicks,
                groundRepeatIntervalTicks,
                groundMaximumEvidenceGapTicks,
                groundHeartbeatRequiredTicks,
                groundInputRequiredTicks
        );
    }

    private static int integer(ConfigurationSection section, String path, int fallback) {
        return section == null ? fallback : section.getInt(path, fallback);
    }

    static double nonNegative(ConfigurationSection section, String path, double fallback) {
        if (section == null) {
            return fallback;
        }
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

    private record MovementInputSample(
            UUID playerId,
            boolean forward,
            boolean backward,
            boolean left,
            boolean right,
            boolean jump,
            boolean shift,
            long receivedAtNanos
    ) {}

    private record MovementPacketSample(
            UUID playerId,
            boolean clientTickEnd,
            boolean positionChanged,
            double x,
            double y,
            double z,
            boolean clientOnGround,
            long receivedAtNanos
    ) {
        private static MovementPacketSample clientTickEnd(UUID playerId, long receivedAtNanos) {
            return new MovementPacketSample(
                    playerId, true, false, 0.0, 0.0, 0.0, false, receivedAtNanos
            );
        }
    }

    private static final class PlayerState {
        private final AirStuckEvidenceTracker tracker;
        private final AirStuckGroundEvidenceTracker groundTracker;
        private UUID worldId;
        private double lastX;
        private double lastY;
        private double lastZ;
        private long lastSampleNanos;
        private Location lastGroundedLocation;
        private int graceTicks;
        private int airborneTicks;
        private int violations;

        // Accessed only by the main thread. Packet thread writes to packetSamples.
        private boolean packetPositionInitialized;
        private double packetX;
        private double packetY;
        private double packetZ;
        private double pendingPacketDeltaX;
        private double pendingPacketDeltaY;
        private double pendingPacketDeltaZ;
        private int pendingPacketSamples;
        private boolean lastPacketOnGround;
        private int lastPacketCount;
        private int pendingClientGroundPackets;
        private int pendingClientAirbornePackets;
        private int clientTicksSincePositionPacket;
        private long lastClientTickEndNanos;
        private boolean inputForward;
        private boolean inputBackward;
        private boolean inputLeft;
        private boolean inputRight;
        private boolean inputJump;
        private boolean inputShift;
        private long inputStartTick = Long.MIN_VALUE;
        private long lastGroundDebugTick;

        private boolean hasDirectionalInput() {
            return inputForward || inputBackward || inputLeft || inputRight;
        }

        private void inputMismatchTrackerReset() {
            inputStartTick = Long.MIN_VALUE;
            inputForward = false;
            inputBackward = false;
            inputLeft = false;
            inputRight = false;
            inputJump = false;
            inputShift = false;
        }

        private PlayerState(
                Player player,
                AirStuckEvidenceTracker tracker,
                AirStuckGroundEvidenceTracker groundTracker
        ) {
            this.tracker = tracker;
            this.groundTracker = groundTracker;
            this.worldId = player.getWorld().getUID();
            this.lastX = player.getX();
            this.lastY = player.getY();
            this.lastZ = player.getZ();
            this.lastSampleNanos = System.nanoTime();
        }
    }
}
