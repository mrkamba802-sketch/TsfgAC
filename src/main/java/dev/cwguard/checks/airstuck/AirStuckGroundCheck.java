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
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import org.bukkit.util.BoundingBox;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Independent ground-only AirStuck detector.
 *
 * Packet callbacks only copy immutable client observations into concurrent
 * queues. All Bukkit world, collision, player-state and alert operations run
 * on the server thread. This check is alert-only.
 */
public final class AirStuckGroundCheck implements PacketCheck {
    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;

    private final int requiredSuspiciousTicks;
    private final int maximumEvidenceGapTicks;
    private final int requiredHeartbeatTicks;
    private final int minimumClientTicksWithoutPosition;
    private final int requiredInputMismatchTicks;
    private final int minimumInputTicksWithoutPosition;
    private final int repeatFlagIntervalTicks;
    private final int velocityResponseTicks;
    private final int maximumPingMillis;
    private final int teleportGraceTicks;
    private final long maximumClientTickEndGapNanos;
    private final long maximumSampleIntervalNanos;
    private final double maximumVerticalDelta;
    private final double maximumVerticalVelocity;
    private final double supportTolerance;
    private final double supportSurfaceEpsilon;

    private final boolean ignoreCreative;
    private final boolean ignoreSpectator;
    private final boolean ignoreFlightAllowed;
    private final boolean ignoreVehicles;
    private final boolean ignoreGliding;
    private final boolean ignoreSwimming;
    private final boolean ignoreRiptiding;
    private final boolean ignoreLiquids;
    private final boolean ignoreClimbing;
    private final boolean ignorePowderedSnow;
    private final boolean ignoreSneaking;
    private final boolean ignoreSpecialBlocks;
    private final boolean debug;

    private final Map<UUID, PlayerState> players = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastInboundPacketNanos = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<PacketSample> packetSamples =
            new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<InputSample> inputSamples =
            new ConcurrentLinkedQueue<>();

    private BukkitTask samplingTask;
    private long serverTick;

    public AirStuckGroundCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "AirStuck-Ground");

        this.requiredSuspiciousTicks = clamp(
                config.getInt("required-suspicious-ticks", 8), 3, 30);
        this.maximumEvidenceGapTicks = clamp(
                config.getInt("maximum-evidence-gap-ticks", 40), 5, 100);
        this.requiredHeartbeatTicks = clamp(
                config.getInt("required-heartbeat-ticks", 4), 2, 20);
        this.minimumClientTicksWithoutPosition = clamp(
                config.getInt("minimum-client-ticks-without-position", 26), 26, 100);
        this.requiredInputMismatchTicks = clamp(
                config.getInt("required-input-mismatch-ticks", 4), 2, 20);
        this.minimumInputTicksWithoutPosition = clamp(
                config.getInt("minimum-input-ticks-without-position", 8), 3, 40);
        this.repeatFlagIntervalTicks = clamp(
                config.getInt("repeat-flag-interval-ticks", 60), 20, 600);
        this.velocityResponseTicks = clamp(config.getInt("velocity-response-ticks", 4), 2, 8);
        this.maximumPingMillis = clamp(config.getInt("maximum-ping-ms", 250), 50, 1000);
        this.teleportGraceTicks = clamp(config.getInt("grace-after-teleport-ticks", 20), 0, 100);
        this.maximumClientTickEndGapNanos = millis(
                config, "maximum-client-tick-end-gap-ms", 250L);
        this.maximumSampleIntervalNanos = millis(
                config, "maximum-sample-interval-ms", 150L);
        this.maximumVerticalDelta = nonNegative(config, "maximum-vertical-delta", 0.01);
        this.maximumVerticalVelocity = nonNegative(config, "maximum-vertical-velocity", 0.03);
        this.supportTolerance = nonNegative(config, "support-tolerance", 0.08);
        this.supportSurfaceEpsilon = nonNegative(config, "support-surface-epsilon", 0.02);

        ConfigurationSection exemptions = config.getConfigurationSection("exemptions");
        this.ignoreCreative = bool(exemptions, "creative", true);
        this.ignoreSpectator = bool(exemptions, "spectator", true);
        this.ignoreFlightAllowed = bool(exemptions, "flight-allowed", true);
        this.ignoreVehicles = bool(exemptions, "vehicles", true);
        this.ignoreGliding = bool(exemptions, "gliding", true);
        this.ignoreSwimming = bool(exemptions, "swimming", true);
        this.ignoreRiptiding = bool(exemptions, "riptiding", true);
        this.ignoreLiquids = bool(exemptions, "liquids", true);
        this.ignoreClimbing = bool(exemptions, "climbing", true);
        this.ignorePowderedSnow = bool(exemptions, "powdered-snow", true);
        this.ignoreSneaking = bool(exemptions, "sneaking", true);
        this.ignoreSpecialBlocks = bool(exemptions, "special-blocks", true);

        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = bool(debugSection, "enabled", false);
    }

    /**
     * PacketEvents callback: never call Bukkit APIs from this method.
     */
    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        long now = System.nanoTime();
        lastInboundPacketNanos.put(playerId, now);
        if (event.getPacketType() == PacketType.Play.Client.CLIENT_TICK_END) {
            packetSamples.offer(PacketSample.clientTickEnd(playerId, now));
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.PLAYER_INPUT) {
            WrapperPlayClientPlayerInput input = new WrapperPlayClientPlayerInput(event);
            inputSamples.offer(new InputSample(
                    playerId,
                    input.isForward(),
                    input.isBackward(),
                    input.isLeft(),
                    input.isRight(),
                    input.isJump(),
                    input.isShift(),
                    now
            ));
            return;
        }

        if (!WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            return;
        }

        WrapperPlayClientPlayerFlying packet = new WrapperPlayClientPlayerFlying(event);
        if (!packet.hasPositionChanged()) {
            packetSamples.offer(new PacketSample(
                    playerId, false, false, 0.0, 0.0, 0.0,
                    packet.isOnGround(), now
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

        packetSamples.offer(new PacketSample(
                playerId, false, true,
                location.getX(), location.getY(), location.getZ(),
                packet.isOnGround(), now
        ));
    }

    public void start() {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            players.put(player.getUniqueId(), new PlayerState(player, newTracker(), serverTick));
        }
        samplingTask = plugin.getServer().getScheduler().runTaskTimer(
                plugin, this::sampleOnlinePlayers, 1L, 1L
        );
    }

    public void stop() {
        if (samplingTask != null) {
            samplingTask.cancel();
            samplingTask = null;
        }
        players.clear();
        lastInboundPacketNanos.clear();
        packetSamples.clear();
        inputSamples.clear();
    }

    /**
     * Tracks a server-applied horizontal impulse while the player is grounded.
     * Effects are not exemptions: cobweb and Weaving only scale the expected
     * response so legitimate damping is not mistaken for an ignored velocity.
     */
    public void recordVelocity(Player player, Vector velocity) {
        // Only a velocity event on a supported, grounded player is relevant.
        // Airborne/unknown samples do not suspend the ordinary ground checks.
        if (player.isDead() || player.isSleeping() || !isEligible(player)
                || touchesMaterial(player, Material.COBWEB)
                || findSupport(player) != SupportResult.SUPPORTED) {
            return;
        }

        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState(player, newTracker(), serverTick));
        state.tracker.reset();
        state.tracker.resetInputEvidence();
        state.inputStartTick = Long.MIN_VALUE;
        resetMovementState(player, state);
        state.pendingVelocity = false;

        double velocityX = velocity.getX();
        double velocityZ = velocity.getZ();
        double horizontalImpulse = Math.hypot(velocityX, velocityZ);
        if (!Double.isFinite(horizontalImpulse) || horizontalImpulse <= 0.05) {
            return;
        }

        boolean inCobweb = touchesMaterial(player, Material.COBWEB);
        boolean specialContext = ignoreSpecialBlocks && touchesSpecialBlock(player);
        if (specialContext && !inCobweb) {
            return;
        }

        if (!hasClearMovementPath(player, velocityX, velocityZ)) {
            return;
        }

        double webFactor = inCobweb
                ? (player.hasPotionEffect(PotionEffectType.WEAVING) ? 0.45 : 0.20)
                : 0.85;
        double expectedMinimum = horizontalImpulse * webFactor * 0.5;
        if (!Double.isFinite(expectedMinimum) || expectedMinimum <= 0.002) {
            return;
        }

        state.pendingVelocity = true;
        state.velocityTicks = 0;
        state.velocityStartX = player.getX();
        state.velocityStartZ = player.getZ();
        state.velocityDirectionX = velocityX;
        state.velocityDirectionZ = velocityZ;
        state.expectedMinVelXZ = expectedMinimum;
        state.velocityPathClear = true;
    }

    public void grantTeleportGrace(Player player) {
        grantGrace(player, teleportGraceTicks);
    }

    public void grantRespawnGrace(Player player) {
        grantGrace(player, teleportGraceTicks);
    }

    public void remove(Player player) {
        players.remove(player.getUniqueId());
        lastInboundPacketNanos.remove(player.getUniqueId());
    }

    private void grantGrace(Player player, int ticks) {
        PlayerState state = players.computeIfAbsent(
                player.getUniqueId(), ignored -> new PlayerState(player, newTracker(), serverTick));
        state.graceTicks = Math.max(state.graceTicks, ticks);
        resetMovementState(player, state);
        state.tracker.reset();
        resetHeartbeat(state);
    }

    private void sampleOnlinePlayers() {
        serverTick++;
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            players.computeIfAbsent(
                    player.getUniqueId(), ignored -> new PlayerState(player, newTracker(), serverTick));
        }

        drainInputSamples();
        drainPacketSamples();

        long now = System.nanoTime();
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            PlayerState state = players.get(player.getUniqueId());
            if (state == null) {
                continue;
            }

            UUID currentWorld = player.getWorld().getUID();
            if (!state.worldId.equals(currentWorld)) {
                state.worldId = currentWorld;
                state.graceTicks = teleportGraceTicks;
                state.tracker.reset();
                resetHeartbeat(state);
                resetMovementState(player, state);
                continue;
            }

            if (state.graceTicks > 0) {
                state.graceTicks--;
                state.tracker.reset();
                resetHeartbeat(state);
                resetMovementState(player, state);
                continue;
            }

            if (!isEligible(player)) {
                state.tracker.reset();
                resetHeartbeat(state);
                resetMovementState(player, state);
                continue;
            }

            if (state.lastSampleNanos != 0L
                    && now >= state.lastSampleNanos
                    && now - state.lastSampleNanos > maximumSampleIntervalNanos) {
                // A long server tick or a scheduling pause is inconclusive.
                state.tracker.reset();
                resetHeartbeat(state);
                resetMovementState(player, state);
                continue;
            }

            // Cobweb movement has its own slowdown physics and position cadence.
            // Do not accumulate ground-state, heartbeat, or input evidence there.
            if (touchesMaterial(player, Material.COBWEB)) {
                state.tracker.reset();
                resetHeartbeat(state);
                resetMovementState(player, state);
                continue;
            }

            // Evaluate a velocity that was sent while grounded before requiring
            // support again: a legitimate knockback may lift the player briefly.
            boolean velocityViolation = state.pendingVelocity
                    && observePendingVelocity(player, state);

            SupportResult support = findSupport(player);
            if (support != SupportResult.SUPPORTED) {
                if (velocityViolation) {
                    alerts.recordViolation(player, checkName,
                            "&7reason=&cignored-velocity-on-ground"
                                    + " &7responseTicks=&e" + state.velocityTicks
                                    + " &7expectedXZ=&f" + round(state.expectedMinVelXZ));
                }
                boolean velocityStillPending = state.pendingVelocity;
                state.tracker.reset();
                resetHeartbeat(state);
                // Keep the short knockback observation alive if the impulse
                // itself temporarily lifted the player off the support block.
                state.pendingVelocity = velocityStillPending;
                resetMovementState(player, state);
                continue;
            }
            // Block effects do not disable packet/ground-sync detection. Special
            // movement blocks only suppress the directional-input heuristic;
            // velocity response in cobweb is modeled separately below.
            boolean specialMovementContext =
                    ignoreSpecialBlocks && touchesSpecialBlock(player);

            double deltaY = player.getY() - state.lastY;
            double verticalVelocity = player.getVelocity().getY();
            boolean verticallyStable = Math.abs(deltaY) <= maximumVerticalDelta
                    && Math.abs(verticalVelocity) <= maximumVerticalVelocity;

            boolean hasClientMovementSample = state.lastPacketCount > 0;
            boolean clientClaimsAirborne = hasClientMovementSample
                    && state.pendingAirbornePackets > 0
                    && state.pendingGroundPackets == 0;

            boolean violation = state.tracker.observe(
                    true,
                    hasClientMovementSample,
                    clientClaimsAirborne,
                    verticallyStable,
                    serverTick
            );

            int pingMillis = player.getPing();
            boolean networkStable = pingMillis >= 0 && pingMillis < maximumPingMillis;
            boolean clientTickStreamActive = state.lastClientTickEndNanos > 0L
                    && now >= state.lastClientTickEndNanos
                    && now - state.lastClientTickEndNanos <= maximumClientTickEndGapNanos;
            long lastInbound = lastInboundPacketNanos.getOrDefault(player.getUniqueId(), 0L);
            boolean recentClientActivity = lastInbound > 0L
                    && now >= lastInbound
                    && now - lastInbound <= Math.max(1_000_000_000L,
                            maximumClientTickEndGapNanos * 4L);
            long serverTicksWithoutPosition = Math.max(
                    0L, serverTick - state.lastPositionServerTick);
            // Prefer client ticks while their stream is present, because the
            // client may tick slower than the server. Fall back to server ticks
            // when a cheat has stopped sending CLIENT_TICK_END.
            long ticksWithoutPosition = clientTickStreamActive
                    ? state.clientTicksSincePositionPacket
                    : serverTicksWithoutPosition;

            String evidenceType = violation ? "ground-state-mismatch" : "";
            if (!violation) {
                boolean heartbeatViolation = state.tracker.observeMissingPositionHeartbeat(
                        true,
                        ticksWithoutPosition,
                        minimumClientTicksWithoutPosition,
                        networkStable && recentClientActivity,
                        verticallyStable,
                        serverTick
                );
                if (heartbeatViolation) {
                    violation = true;
                    evidenceType = "missing-position-sync";
                }
            }

            boolean clientTickEndMissing = state.lastClientTickEndNanos > 0L
                    && now >= state.lastClientTickEndNanos
                    && now - state.lastClientTickEndNanos > maximumClientTickEndGapNanos;
            if (!violation) {
                boolean freezeViolation = state.tracker.observeClientTickFreeze(
                        true, clientTickEndMissing, networkStable, verticallyStable, serverTick
                );
                if (freezeViolation) {
                    violation = true;
                    evidenceType = "client-tick-freeze";
                }
            }

            double horizontalDelta = Math.hypot(
                    player.getX() - state.lastX,
                    player.getZ() - state.lastZ
            );
            boolean horizontalStable = horizontalDelta <= 0.001;
            boolean directionalInput = state.hasDirectionalInput()
                    && !state.inputJump
                    && !(ignoreSneaking && state.inputShift)
                    && state.inputStartTick != Long.MIN_VALUE
                    && serverTick - state.inputStartTick >= 2L;
            boolean clearPath = directionalInput && hasClearMovementPath(player, state);
            boolean inputSuppressionCandidate = !specialMovementContext
                    && recentClientActivity
                    && ticksWithoutPosition >= minimumInputTicksWithoutPosition
                    && directionalInput
                    && horizontalStable
                    && verticallyStable
                    && clearPath;

            if (!violation) {
                boolean inputViolation = state.tracker.observeSuppressedMovementInput(
                        true, inputSuppressionCandidate, serverTick
                );
                if (inputViolation) {
                    violation = true;
                    evidenceType = "suppressed-directional-input";
                }
            }

            if (velocityViolation) {
                violation = true;
                evidenceType = "ignored-velocity-on-ground";
            }

            if (debug && serverTick - state.lastDebugTick >= 60L) {
                state.lastDebugTick = serverTick;
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " clientTicksWithoutPosition=" + state.clientTicksSincePositionPacket
                        + " packetCount=" + state.lastPacketCount
                        + " clientOnGround=" + state.lastPacketOnGround
                        + " input=(" + state.inputForward + "," + state.inputBackward
                        + "," + state.inputLeft + "," + state.inputRight + ")"
                        + " potionEffects=" + player.getActivePotionEffects().size()
                        + " ping=" + pingMillis
                        + " specialMovementContext=" + specialMovementContext
                        + " pendingVelocity=" + state.pendingVelocity
                        + " velocityTicks=" + state.velocityTicks
                        + " velocityExpected=" + round(state.expectedMinVelXZ)
                        + " clearPath=" + clearPath
                        + " horizontalDelta=" + round(horizontalDelta));
            }

            if (violation) {
                int vl = alerts.recordViolation(player, checkName,
                        "&7reason=&c" + evidenceType
                                + " &7suspiciousTicks=&e" + state.tracker.getSuspiciousTicks()
                                + " &7heartbeatTicks=&f" + state.tracker.getHeartbeatSuspiciousTicks()
                                + " &7noPositionTicks=&f" + state.clientTicksSincePositionPacket
                                + " &7ping=&f" + pingMillis
                                + " &7clearPath=&e" + clearPath);
                if (debug) {
                    plugin.getLogger().info("[CWguard debug] " + player.getName()
                            + " check=" + checkName + " vl=" + vl
                            + " ticksWithoutPosition=" + state.clientTicksSincePositionPacket
                            + " tickStreamActive=" + clientTickStreamActive
                            + " packetCount=" + state.lastPacketCount);
                }
            }

            state.lastX = player.getX();
            state.lastY = player.getY();
            state.lastZ = player.getZ();
            state.lastSampleNanos = now;
            state.lastPacketCount = 0;
            state.pendingGroundPackets = 0;
            state.pendingAirbornePackets = 0;
        }
    }

    private void drainInputSamples() {
        InputSample sample;
        while ((sample = inputSamples.poll()) != null) {
            PlayerState state = players.get(sample.playerId());
            if (state == null) {
                continue;
            }

            boolean hadInput = state.hasDirectionalInput();
            state.inputForward = sample.forward();
            state.inputBackward = sample.backward();
            state.inputLeft = sample.left();
            state.inputRight = sample.right();
            state.inputJump = sample.jump();
            state.inputShift = sample.shift();

            boolean hasInput = state.hasDirectionalInput();
            if (!hasInput || sample.jump() || (ignoreSneaking && sample.shift())) {
                state.inputStartTick = Long.MIN_VALUE;
                state.tracker.resetInputEvidence();
            } else if (!hadInput) {
                state.inputStartTick = serverTick;
            }
        }
    }

    private void drainPacketSamples() {
        PacketSample sample;
        while ((sample = packetSamples.poll()) != null) {
            PlayerState state = players.get(sample.playerId());
            if (state == null) {
                continue;
            }

            if (sample.clientTickEnd()) {
                long previousTickEnd = state.lastClientTickEndNanos;
                if (previousTickEnd == 0L
                        || sample.receivedAtNanos() < previousTickEnd
                        || sample.receivedAtNanos() - previousTickEnd
                                > maximumClientTickEndGapNanos) {
                    state.clientTicksSincePositionPacket = 1;
                } else if (state.clientTicksSincePositionPacket
                        < minimumClientTicksWithoutPosition) {
                    state.clientTicksSincePositionPacket++;
                }
                state.lastClientTickEndNanos = sample.receivedAtNanos();
                continue;
            }

            state.lastPacketOnGround = sample.clientOnGround();
            state.lastPacketCount++;
            if (sample.clientOnGround()) {
                state.pendingGroundPackets++;
            } else {
                state.pendingAirbornePackets++;
            }

            if (sample.positionChanged()) {
                state.clientTicksSincePositionPacket = 0;
                state.packetX = sample.x();
                state.packetY = sample.y();
                state.packetZ = sample.z();
                state.packetPositionInitialized = true;
                state.lastPositionServerTick = serverTick;
            }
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
        if (ignoreVehicles && player.isInsideVehicle()) {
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
        if (ignoreLiquids && (player.isInWater() || player.isInLava())) {
            return false;
        }
        if (ignoreClimbing && player.isClimbing()) {
            return false;
        }
        if (ignorePowderedSnow && player.isInPowderedSnow()) {
            return false;
        }
        // Sneaking does not suppress packet synchronization checks. It only
        // prevents the directional-input heuristic from considering Shift.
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
                    if (y < world.getMinHeight() || y >= world.getMaxHeight()
                            || !world.isChunkLoaded(x >> 4, z >> 4)) {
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
                    if (isSpecialType(block.getType().name())) {
                        return true;
                    }
                }
            }
        }

        // Include the blocks directly supporting the player (ice, soul sand,
        // honey/slime, beds, etc.) even when the feet do not overlap them.
        int supportY = floor(box.getMinY() - 0.01);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)
                        || supportY < world.getMinHeight()
                        || supportY >= world.getMaxHeight()) {
                    return true;
                }
                String type = world.getBlockAt(x, supportY, z).getType().name();
                if (isSpecialType(type)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasClearMovementPath(Player player, PlayerState state) {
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
        return hasClearMovementPath(
                player,
                forward * forwardX + strafe * rightX,
                forward * forwardZ + strafe * rightZ
        );
    }

    private boolean hasClearMovementPath(Player player, double directionX, double directionZ) {
        double length = Math.hypot(directionX, directionZ);
        if (!Double.isFinite(length) || length < 1.0E-6) {
            return false;
        }
        double dx = directionX / length * 0.25;
        double dz = directionZ / length * 0.25;

        BoundingBox box = player.getBoundingBox();
        BoundingBox probe = new BoundingBox(
                box.getMinX() + dx, box.getMinY(), box.getMinZ() + dz,
                box.getMaxX() + dx, box.getMaxY(), box.getMaxZ() + dz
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
                                x + local.getMinX(), y + local.getMinY(), z + local.getMinZ(),
                                x + local.getMaxX(), y + local.getMaxY(), z + local.getMaxZ()
                        );
                        if (collision.overlaps(probe)) {
                            return false;
                        }
                    }
                }
            }
        }
        for (org.bukkit.entity.Entity entity : player.getNearbyEntities(0.8, 1.8, 0.8)) {
            if (entity.isValid() && entity.getBoundingBox().overlaps(probe)) {
                return false;
            }
        }
        return true;
    }

    private void resetHeartbeat(PlayerState state) {
        state.lastPositionServerTick = serverTick;
        state.clientTicksSincePositionPacket = 0;
        state.lastClientTickEndNanos = 0L;
        state.inputStartTick = Long.MIN_VALUE;
        state.pendingVelocity = false;
        state.tracker.resetClientTickFreezeEvidence();
        state.tracker.resetInputEvidence();
        state.inputForward = false;
        state.inputBackward = false;
        state.inputLeft = false;
        state.inputRight = false;
        state.inputJump = false;
        state.inputShift = false;
    }

    private boolean observePendingVelocity(Player player, PlayerState state) {
        if (!state.pendingVelocity) {
            return false;
        }

        state.velocityTicks++;
        double moved = Math.hypot(
                player.getX() - state.velocityStartX,
                player.getZ() - state.velocityStartZ
        );
        if (moved >= state.expectedMinVelXZ) {
            state.pendingVelocity = false;
            return false;
        }

        if (state.velocityTicks <= velocityResponseTicks) {
            return false;
        }

        // Recheck the direction for obstructions at the player's current
        // location. A wall/entity collision makes the impulse inconclusive.
        boolean clearPath = state.velocityPathClear
                && hasClearMovementPath(player,
                        state.velocityDirectionX, state.velocityDirectionZ);
        state.pendingVelocity = false;
        return clearPath;
    }

    private boolean touchesMaterial(Player player, Material material) {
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
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                        return false;
                    }
                    if (y >= world.getMinHeight() && y < world.getMaxHeight()
                            && world.getBlockAt(x, y, z).getType() == material) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void resetMovementState(Player player, PlayerState state) {
        state.lastPositionServerTick = serverTick;
        state.lastX = player.getX();
        state.lastY = player.getY();
        state.lastZ = player.getZ();
        state.lastSampleNanos = System.nanoTime();
        state.lastPacketCount = 0;
        state.pendingGroundPackets = 0;
        state.pendingAirbornePackets = 0;
    }

    public void clear() {
        stop();
    }

    private AirStuckGroundEvidenceTracker newTracker() {
        return new AirStuckGroundEvidenceTracker(
                requiredSuspiciousTicks,
                repeatFlagIntervalTicks,
                maximumEvidenceGapTicks,
                requiredHeartbeatTicks,
                requiredInputMismatchTicks
        );
    }

    private static boolean isSpecialType(String type) {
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
                || type.equals("BED")
                || type.equals("NETHER_PORTAL")
                || type.equals("END_PORTAL")
                || type.equals("END_GATEWAY")
                || type.equals("VINE")
                || type.endsWith("_LADDER")
                || type.endsWith("_VINES");
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static int floor(double value) {
        return (int) Math.floor(value);
    }

    private static long millis(ConfigurationSection config, String path, long fallback) {
        return Math.max(50L, config.getLong(path, fallback)) * 1_000_000L;
    }

    private static double nonNegative(
            ConfigurationSection config, String path, double fallback
    ) {
        double value = config.getDouble(path, fallback);
        return Double.isFinite(value) && value >= 0.0 ? value : fallback;
    }

    private static boolean bool(
            ConfigurationSection section, String path, boolean fallback
    ) {
        return section == null ? fallback : section.getBoolean(path, fallback);
    }

    private static final class PlayerState {
        private final AirStuckGroundEvidenceTracker tracker;
        private UUID worldId;
        private double lastX;
        private double lastY;
        private double lastZ;
        private long lastSampleNanos;
        private int graceTicks;

        private int clientTicksSincePositionPacket;
        private long lastClientTickEndNanos;
        private long lastPositionServerTick;
        private boolean pendingVelocity;
        private int velocityTicks;
        private double velocityStartX;
        private double velocityStartZ;
        private double velocityDirectionX;
        private double velocityDirectionZ;
        private double expectedMinVelXZ;
        private boolean velocityPathClear;
        private int lastPacketCount;
        private int pendingGroundPackets;
        private int pendingAirbornePackets;
        private boolean lastPacketOnGround;
        private boolean packetPositionInitialized;
        private double packetX;
        private double packetY;
        private double packetZ;

        private boolean inputForward;
        private boolean inputBackward;
        private boolean inputLeft;
        private boolean inputRight;
        private boolean inputJump;
        private boolean inputShift;
        private long inputStartTick = Long.MIN_VALUE;
        private long lastDebugTick;

        private PlayerState(
                Player player,
                AirStuckGroundEvidenceTracker tracker,
                long currentServerTick
        ) {
            this.tracker = tracker;
            this.lastPositionServerTick = currentServerTick;
            this.worldId = player.getWorld().getUID();
            this.lastX = player.getX();
            this.lastY = player.getY();
            this.lastZ = player.getZ();
            this.lastSampleNanos = System.nanoTime();
        }

        private boolean hasDirectionalInput() {
            return inputForward || inputBackward || inputLeft || inputRight;
        }
    }

    private record PacketSample(
            UUID playerId,
            boolean clientTickEnd,
            boolean positionChanged,
            double x,
            double y,
            double z,
            boolean clientOnGround,
            long receivedAtNanos
    ) {
        private static PacketSample clientTickEnd(UUID playerId, long now) {
            return new PacketSample(playerId, true, false,
                    0.0, 0.0, 0.0, false, now);
        }
    }

    private record InputSample(
            UUID playerId,
            boolean forward,
            boolean backward,
            boolean left,
            boolean right,
            boolean jump,
            boolean shift,
            long receivedAtNanos
    ) {
    }

    private enum SupportResult {
        SUPPORTED,
        UNSUPPORTED,
        UNKNOWN
    }
}
