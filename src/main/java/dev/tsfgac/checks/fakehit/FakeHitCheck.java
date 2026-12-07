package dev.tsfgac.checks.fakehit;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.protocol.player.TextureProperty;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import dev.tsfgac.alerts.AlertManager;
import dev.tsfgac.checks.PacketCheck;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Packet-only decoy-player check.
 *
 * Targetable player decoys are sent only to the attacker and never added to
 * the server world. They intentionally remain render-visible: clients and
 * combat modules commonly filter entities carrying the invisible flag.
 * A hit on one of the decoy entity IDs is cancelled and flagged.
 *
 * A client melee attack packet can trigger a decoy trio with a configurable
 * random chance, including when a region/plugin cancels the later damage event.
 */
public final class FakeHitCheck implements PacketCheck, Listener {

    private static final int MIN_FAKE_ENTITY_ID = 100_000;
    private static final int MAX_FAKE_ENTITY_ID_EXCLUSIVE = 900_001;
    private static final int DEFAULT_DECOY_LIFETIME_TICKS = 20 * 6;
    private static final int DEFAULT_MAX_FAKE_PING_MS = 120;
    // Keep the base model visible, while showing only selected outer skin layers.
    private static final byte PARTIAL_SKIN_LAYERS = 0x2A;
    private static final double LOOK_DOT_THRESHOLD = 0.82;
    private static final double LOOK_MAX_DISTANCE = 10.0;
    private static final int GAZE_RETREAT_HOLD_TICKS = 10;
    private static final int FAST_TURN_HOLD_TICKS = 5;

    // Keep every decoy close enough to remain inside common melee reach.
    private static final double DECOY_BACKWARD_DISTANCE = 1.35;
    private static final double DECOY_SIDE_DISTANCE = 1.35;
    private static final long DECOY_MOVEMENT_PERIOD_TICKS = 1L;
    private static final double DECOY_MAX_STEP_PER_TICK = 0.36;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final double minimumSpawnChance;
    private final double maximumSpawnChance;
    private final int lifetimeTicks;
    private final int maximumFakePingMs;
    private final double fastTurnThresholdDegrees;
    private final boolean debug;

    private final ConcurrentHashMap<UUID, ActiveDecoys> activeDecoys =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, BotReference> decoysByEntityId =
            new ConcurrentHashMap<>();
    private final Set<UUID> pendingSpawnIds = ConcurrentHashMap.newKeySet();

    public FakeHitCheck(
            JavaPlugin plugin,
            org.bukkit.configuration.ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "FakeHit");

        this.minimumSpawnChance = bounded(
                config, "minimum-spawn-chance", 0.30, 0.30, 0.45
        );
        this.maximumSpawnChance = bounded(
                config, "maximum-spawn-chance", 0.45,
                this.minimumSpawnChance, 0.45
        );
        this.lifetimeTicks = Math.max(
                1, Math.min(1200, config.getInt(
                        "lifetime-ticks", DEFAULT_DECOY_LIFETIME_TICKS
                ))
        );
        this.maximumFakePingMs = Math.max(
                1, Math.min(DEFAULT_MAX_FAKE_PING_MS, config.getInt(
                        "maximum-fake-ping-ms", DEFAULT_MAX_FAKE_PING_MS
                ))
        );
        this.fastTurnThresholdDegrees = bounded(
                config, "fast-turn-threshold-degrees", 12.0, 1.0, 90.0
        );

        org.bukkit.configuration.ConfigurationSection debugSection =
                config.getConfigurationSection("debug");
        this.debug = debugSection != null && debugSection.getBoolean("enabled", false);
    }

    /**
     * PacketEvents invokes this method on its packet-processing thread.
     * Only immutable packet data and concurrent maps are accessed here.
     * Bukkit player/world operations are deferred to the server thread.
     */
    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() != PacketType.Play.Client.INTERACT_ENTITY) {
            return;
        }

        WrapperPlayClientInteractEntity packet =
                new WrapperPlayClientInteractEntity(event);

        if (packet.getAction()
                != WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
            return;
        }

        UUID attackerId = event.getUser().getUUID();
        int attackedEntityId = packet.getEntityId();

        BotReference reference = decoysByEntityId.get(attackedEntityId);
        if (reference != null && reference.ownerId().equals(attackerId)) {
            // Do not let the fake entity ID reach the server's real entity
            // attack handler. Cancel it immediately on the packet thread.
            event.setCancelled(true);

            if (reference.pair().hitDetected.compareAndSet(false, true)) {
                plugin.getServer().getScheduler().runTask(plugin,
                        () -> handleDecoyHit(attackerId, reference));
            }
            return;
        }

        // Spawn bait from the actual client attack packet rather than Bukkit
        // damage events. This still works in protected regions where damage
        // events may be cancelled before they reach MONITOR listeners.
        if (activeDecoys.containsKey(attackerId) || !pendingSpawnIds.add(attackerId)) {
            return;
        }

        plugin.getServer().getScheduler().runTask(plugin, () -> {
            pendingSpawnIds.remove(attackerId);
            Player attacker = plugin.getServer().getPlayer(attackerId);
            if (attacker == null || !attacker.isOnline()
                    || activeDecoys.containsKey(attackerId)) {
                return;
            }

            double selectedChance = ThreadLocalRandom.current().nextDouble(
                    minimumSpawnChance, Math.nextUp(maximumSpawnChance)
            );
            if (ThreadLocalRandom.current().nextDouble() < selectedChance) {
                spawnDecoyPair(attacker);
            }
        });
    }

    private void spawnDecoyPair(Player player) {
        UUID ownerId = player.getUniqueId();
        if (activeDecoys.containsKey(ownerId) || !player.isOnline()) {
            return;
        }

        Set<Integer> reservedIds = new HashSet<>();
        FakeBot behindBot = createFakeBot(
                reservedIds, DECOY_BACKWARD_DISTANCE, 0.0
        );
        FakeBot leftBot = createFakeBot(
                reservedIds, 0.95, -0.95
        );
        FakeBot rightBot = createFakeBot(
                reservedIds, 0.95, 0.95
        );

        // Track the player's horizontal movement direction rather than camera yaw.
        // Head turns while stationary therefore cannot pull the bots in front.
        Vector initialBackward = initialBackwardDirection(player);
        Location initialPosition = player.getLocation();
        ActiveDecoys pair = new ActiveDecoys(
                List.of(behindBot, leftBot, rightBot),
                initialBackward.getX(),
                initialBackward.getZ(),
                initialPosition.getYaw(),
                initialPosition.getX(),
                initialPosition.getY(),
                initialPosition.getZ()
        );
        if (activeDecoys.putIfAbsent(ownerId, pair) != null) {
            return;
        }

        BotReference behindReference = new BotReference(ownerId, behindBot, pair);
        BotReference leftReference = new BotReference(ownerId, leftBot, pair);
        BotReference rightReference = new BotReference(ownerId, rightBot, pair);
        decoysByEntityId.put(behindBot.entityId(), behindReference);
        decoysByEntityId.put(leftBot.entityId(), leftReference);
        decoysByEntityId.put(rightBot.entityId(), rightReference);

        try {
            for (FakeBot bot : pair.bots) {
                sendFakePlayer(player, bot, pair);
                plugin.getServer().getScheduler().runTaskLater(
                        plugin,
                        () -> resendPartialSkinMetadata(ownerId, pair, bot),
                        2L
                );
            }

            // Keep the decoys in formation around the suspect while they live.
            pair.movementTask = plugin.getServer().getScheduler().runTaskTimer(
                    plugin,
                    () -> updateDecoyPositions(ownerId, pair),
                    1L,
                    DECOY_MOVEMENT_PERIOD_TICKS
            );

            // Six seconds at the normal 20 server ticks per second.
            // Decoy latency is randomized separately and never extends lifetime.
            pair.removalTask = plugin.getServer().getScheduler().runTaskLater(
                    plugin,
                    () -> removeDecoys(ownerId, pair, true),
                    lifetimeTicks
            );

            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " spawned=3"
                        + " ping1=" + pair.bots.get(0).pingMs()
                        + " ping2=" + pair.bots.get(1).pingMs()
                        + " ping3=" + pair.bots.get(2).pingMs()
                        + " entityIds=" + behindBot.entityId() + ","
                        + leftBot.entityId() + "," + rightBot.entityId()
                        + " lifetimeTicks=" + lifetimeTicks);
            }
        } catch (RuntimeException exception) {
            plugin.getLogger().warning("Could not spawn FakeHit decoys for "
                    + player.getName() + ": " + exception.getMessage());
            removeDecoys(ownerId, pair, false);
        }
    }

    private FakeBot createFakeBot(
            Set<Integer> reservedIds,
            double backwardOffset,
            double sideOffset
    ) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int entityId;
        do {
            entityId = random.nextInt(
                    MIN_FAKE_ENTITY_ID, MAX_FAKE_ENTITY_ID_EXCLUSIVE
            );
        } while (decoysByEntityId.containsKey(entityId)
                || !reservedIds.add(entityId));

        UUID profileId = UUID.randomUUID();
        String profileName = "Player" + random.nextInt(100_000, 1_000_000);
        int pingMs = random.nextInt(1, maximumFakePingMs + 1);
        return new FakeBot(
                entityId,
                profileId,
                profileName,
                pingMs,
                backwardOffset,
                sideOffset
        );
    }

    private void sendFakePlayer(Player viewer, FakeBot bot, ActiveDecoys pair) {
        List<TextureProperty> skinProperties = List.of();
        User viewerUser = PacketEvents.getAPI().getPlayerManager().getUser(viewer);
        if (viewerUser != null && viewerUser.getProfile() != null
                && viewerUser.getProfile().getTextureProperties() != null) {
            skinProperties = List.copyOf(
                    viewerUser.getProfile().getTextureProperties()
            );
        }

        UserProfile profile = new UserProfile(
                bot.profileId(), bot.profileName(), skinProperties
        );

        WrapperPlayServerPlayerInfoUpdate.PlayerInfo playerInfo =
                new WrapperPlayServerPlayerInfoUpdate.PlayerInfo(
                        profile,
                        true,
                        bot.pingMs(),
                        GameMode.SURVIVAL,
                        null,
                        null,
                        0,
                        true
                );

        // Follow PacketEvents' own NPC sequence: ADD_PLAYER is sent first,
        // followed by distinct updates, then the actual player entity spawn.
        sendPlayerInfoUpdate(viewer,
                WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER, playerInfo);
        sendPlayerInfoUpdate(viewer,
                WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_GAME_MODE, playerInfo);
        sendPlayerInfoUpdate(viewer,
                WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED, playerInfo);
        sendPlayerInfoUpdate(viewer,
                WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LATENCY, playerInfo);
        sendPlayerInfoUpdate(viewer,
                WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LIST_ORDER, playerInfo);
        sendPlayerInfoUpdate(viewer,
                WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_HAT, playerInfo);

        Location location = getDecoyLocation(viewer.getLocation(), bot, pair);
        bot.x = location.getX();
        bot.y = location.getY();
        bot.z = location.getZ();

        PacketEvents.getAPI().getPlayerManager().sendPacket(
                viewer,
                new WrapperPlayServerSpawnEntity(
                        bot.entityId(),
                        bot.profileId(),
                        EntityTypes.PLAYER,
                        new com.github.retrooper.packetevents.protocol.world.Location(
                                bot.x, bot.y, bot.z, location.getYaw(), 0.0f
                        ),
                        location.getYaw(),
                        0,
                        null
                )
        );

        // In 1.20.2+ player entities are created with Spawn Entity. Their
        // skin-part customization is sent as a separate entity metadata packet.
        PacketEvents.getAPI().getPlayerManager().sendPacket(
                viewer,
                new WrapperPlayServerEntityMetadata(
                        bot.entityId(), partialSkinMetadata()
                )
        );
    }

    private void sendPlayerInfoUpdate(
            Player viewer,
            WrapperPlayServerPlayerInfoUpdate.Action action,
            WrapperPlayServerPlayerInfoUpdate.PlayerInfo info
    ) {
        PacketEvents.getAPI().getPlayerManager().sendPacket(
                viewer,
                new WrapperPlayServerPlayerInfoUpdate(action, info)
        );
    }

    private Vector initialBackwardDirection(Player player) {
        Vector movement = player.getVelocity().clone().setY(0.0);
        if (movement.lengthSquared() > 0.0004) {
            return movement.normalize().multiply(-1.0);
        }

        // Initial fallback only. After spawn, head yaw is never used again
        // to position the decoys.
        double yawRadians = Math.toRadians(player.getLocation().getYaw());
        return new Vector(
                Math.sin(yawRadians), 0.0, -Math.cos(yawRadians)
        );
    }

    private Location getDecoyLocation(
            Location base,
            FakeBot bot,
            ActiveDecoys pair
    ) {
        double rightX = -pair.backwardZ;
        double rightZ = pair.backwardX;
        double offsetX = pair.backwardX * bot.backwardOffset
                + rightX * bot.sideOffset;
        double offsetZ = pair.backwardZ * bot.backwardOffset
                + rightZ * bot.sideOffset;

        Location location = base.clone().add(offsetX, 0.0, offsetZ);
        // Keep the fake player's body facing the stored movement direction,
        // never the suspect's live camera/head yaw.
        float movementYaw = (float) Math.toDegrees(
                Math.atan2(pair.backwardX, -pair.backwardZ)
        );
        location.setYaw(movementYaw);
        location.setPitch(0.0f);
        return location;
    }

    private void updateDecoyPositions(UUID ownerId, ActiveDecoys pair) {
        if (activeDecoys.get(ownerId) != pair || pair.hitDetected.get()) {
            return;
        }

        Player viewer = plugin.getServer().getPlayer(ownerId);
        if (viewer == null || !viewer.isOnline()) {
            removeDecoys(ownerId, pair, false);
            return;
        }

        Location base = viewer.getLocation();

        // Follow sharp camera turns immediately. The formation stays behind
        // the current view direction, so a legitimate flick/spin does not leave
        // the decoys sweeping across the player's screen. Entity IDs are kept.
        double yawDelta = wrappedYawDelta(base.getYaw() - pair.lastPlayerYaw);
        pair.lastPlayerYaw = base.getYaw();
        if (Math.abs(yawDelta) >= fastTurnThresholdDegrees) {
            Vector look = viewer.getEyeLocation().getDirection().setY(0.0);
            if (look.lengthSquared() > 0.0004) {
                look.normalize().multiply(-1.0);
                pair.backwardX = look.getX();
                pair.backwardZ = look.getZ();
                pair.gazeRetreatTicks = FAST_TURN_HOLD_TICKS;
                teleportDecoyFormation(viewer, base, pair);
                pair.lastPlayerX = base.getX();
                pair.lastPlayerY = base.getY();
                pair.lastPlayerZ = base.getZ();

                if (debug) {
                    plugin.getLogger().info("[CWguard debug] " + viewer.getName()
                            + " check=" + checkName
                            + " result=fast-turn-follow"
                            + " yawDelta=" + String.format(java.util.Locale.ROOT, "%.1f", yawDelta)
                            + " threshold=" + fastTurnThresholdDegrees);
                }
                return;
            }
        }

        // When the player's view cone reaches a decoy, instantly move the
        // entire group to the opposite side of the camera direction. This keeps
        // the bait out of a legitimate player's screen while preserving IDs.
        if (isLookingAtAnyDecoy(viewer, pair)) {
            Vector look = viewer.getEyeLocation().getDirection().setY(0.0);
            if (look.lengthSquared() > 0.0004) {
                look.normalize().multiply(-1.0);
                pair.backwardX = look.getX();
                pair.backwardZ = look.getZ();
                pair.gazeRetreatTicks = GAZE_RETREAT_HOLD_TICKS;
                teleportDecoyFormation(viewer, base, pair);
                pair.lastPlayerX = base.getX();
                pair.lastPlayerY = base.getY();
                pair.lastPlayerZ = base.getZ();

                if (debug) {
                    plugin.getLogger().info("[CWguard debug] " + viewer.getName()
                            + " check=" + checkName
                            + " result=gaze-retreat"
                            + " holdTicks=" + pair.gazeRetreatTicks);
                }
                return;
            }
        }

        double playerDeltaX = base.getX() - pair.lastPlayerX;
        double playerDeltaZ = base.getZ() - pair.lastPlayerZ;
        double playerDistanceSquared =
                playerDeltaX * playerDeltaX + playerDeltaZ * playerDeltaZ;

        if (pair.gazeRetreatTicks > 0) {
            pair.gazeRetreatTicks--;
        } else if (playerDistanceSquared > 0.0004 && playerDistanceSquared < 16.0) {
            double inverseLength = 1.0 / Math.sqrt(playerDistanceSquared);
            pair.backwardX = -playerDeltaX * inverseLength;
            pair.backwardZ = -playerDeltaZ * inverseLength;
        }

        pair.lastPlayerX = base.getX();
        pair.lastPlayerY = base.getY();
        pair.lastPlayerZ = base.getZ();

        for (FakeBot bot : pair.bots) {
            Location next = getDecoyLocation(base, bot, pair);
            double desiredDeltaX = next.getX() - bot.x;
            double desiredDeltaY = next.getY() - bot.y;
            double desiredDeltaZ = next.getZ() - bot.z;
            double distance = Math.sqrt(
                    desiredDeltaX * desiredDeltaX
                            + desiredDeltaY * desiredDeltaY
                            + desiredDeltaZ * desiredDeltaZ
            );
            double movementFactor = distance <= DECOY_MAX_STEP_PER_TICK
                    || distance < 1.0E-8
                    ? 1.0 : DECOY_MAX_STEP_PER_TICK / distance;
            double newX = bot.x + desiredDeltaX * movementFactor;
            double newY = bot.y + desiredDeltaY * movementFactor;
            double newZ = bot.z + desiredDeltaZ * movementFactor;
            double deltaX = newX - bot.x;
            double deltaY = newY - bot.y;
            double deltaZ = newZ - bot.z;

            if (Math.abs(deltaX) > 7.5
                    || Math.abs(deltaY) > 7.5
                    || Math.abs(deltaZ) > 7.5) {
                // A teleport/large server correction is rare; resync the
                // client-side remote entity rather than overflowing relative move.
                PacketEvents.getAPI().getPlayerManager().sendPacket(
                        viewer,
                        new WrapperPlayServerEntityTeleport(
                                bot.entityId(),
                                new Vector3d(newX, newY, newZ),
                                next.getYaw(),
                                0.0f,
                                true
                        )
                );
            } else {
                PacketEvents.getAPI().getPlayerManager().sendPacket(
                        viewer,
                        new WrapperPlayServerEntityRelativeMoveAndRotation(
                                bot.entityId(),
                                deltaX,
                                deltaY,
                                deltaZ,
                                next.getYaw(),
                                0.0f,
                                true
                        )
                );
            }

            bot.x = newX;
            bot.y = newY;
            bot.z = newZ;
        }

    }

    private double wrappedYawDelta(double delta) {
        while (delta <= -180.0) delta += 360.0;
        while (delta > 180.0) delta -= 360.0;
        return delta;
    }

    private boolean isLookingAtAnyDecoy(Player viewer, ActiveDecoys pair) {
        Location eyes = viewer.getEyeLocation();
        Vector look = eyes.getDirection().normalize();
        double maximumDistanceSquared = LOOK_MAX_DISTANCE * LOOK_MAX_DISTANCE;

        for (FakeBot bot : pair.bots) {
            Vector toBot = new Vector(
                    bot.x - eyes.getX(),
                    bot.y + 0.9 - eyes.getY(),
                    bot.z - eyes.getZ()
            );
            double distanceSquared = toBot.lengthSquared();
            if (distanceSquared < 0.01 || distanceSquared > maximumDistanceSquared) {
                continue;
            }

            toBot.multiply(1.0 / Math.sqrt(distanceSquared));
            if (look.dot(toBot) >= LOOK_DOT_THRESHOLD) {
                return true;
            }
        }
        return false;
    }

    private void teleportDecoyFormation(
            Player viewer,
            Location base,
            ActiveDecoys pair
    ) {
        for (FakeBot bot : pair.bots) {
            Location next = getDecoyLocation(base, bot, pair);
            PacketEvents.getAPI().getPlayerManager().sendPacket(
                    viewer,
                    new WrapperPlayServerEntityTeleport(
                            bot.entityId(),
                            new Vector3d(next.getX(), next.getY(), next.getZ()),
                            next.getYaw(),
                            0.0f,
                            true
                    )
            );
            bot.x = next.getX();
            bot.y = next.getY();
            bot.z = next.getZ();
        }
    }

    private List<EntityData<?>> partialSkinMetadata() {
        // Player model-part customization is BYTE metadata index 17 in 1.21.4.
        // Entity flags index 0 is intentionally omitted: bots are never invisible.
        return List.of(
                new EntityData<>(17, EntityDataTypes.BYTE, PARTIAL_SKIN_LAYERS)
        );
    }

    private void resendPartialSkinMetadata(
            UUID ownerId,
            ActiveDecoys pair,
            FakeBot bot
    ) {
        if (activeDecoys.get(ownerId) != pair || pair.hitDetected.get()) {
            return;
        }
        Player viewer = plugin.getServer().getPlayer(ownerId);
        if (viewer != null && viewer.isOnline()) {
            PacketEvents.getAPI().getPlayerManager().sendPacket(
                    viewer,
                    new WrapperPlayServerEntityMetadata(
                            bot.entityId(), partialSkinMetadata()
                    )
            );
        }
    }

    private void handleDecoyHit(UUID attackerId, BotReference reference) {
        ActiveDecoys pair = reference.pair();
        if (activeDecoys.get(attackerId) != pair) {
            return;
        }

        Player attacker = plugin.getServer().getPlayer(attackerId);
        if (attacker != null && attacker.isOnline()) {
            int violation = alerts.recordViolation(attacker, checkName);

            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + attacker.getName()
                        + " check=" + checkName
                        + " result=decoy-attacked"
                        + " fakeName=" + reference.bot().profileName()
                        + " entityId=" + reference.bot().entityId()
                        + " vl=" + violation);
            }
        }

        removeDecoys(attackerId, pair, true);
    }

    private void removeDecoys(UUID ownerId, ActiveDecoys pair, boolean sendPackets) {
        if (!activeDecoys.remove(ownerId, pair)) {
            return;
        }

        BukkitTask removalTask = pair.removalTask;
        if (removalTask != null && !removalTask.isCancelled()) {
            removalTask.cancel();
        }
        BukkitTask movementTask = pair.movementTask;
        if (movementTask != null && !movementTask.isCancelled()) {
            movementTask.cancel();
        }

        Player viewer = sendPackets ? plugin.getServer().getPlayer(ownerId) : null;
        List<Integer> entityIds = new ArrayList<>(pair.bots.size());
        List<UUID> profileIds = new ArrayList<>(pair.bots.size());

        for (FakeBot bot : pair.bots) {
            entityIds.add(bot.entityId());
            profileIds.add(bot.profileId());
            decoysByEntityId.remove(bot.entityId());
        }

        if (viewer != null && viewer.isOnline()) {
            int[] ids = entityIds.stream().mapToInt(Integer::intValue).toArray();
            PacketEvents.getAPI().getPlayerManager().sendPacket(
                    viewer, new WrapperPlayServerDestroyEntities(ids)
            );
            PacketEvents.getAPI().getPlayerManager().sendPacket(
                    viewer, new WrapperPlayServerPlayerInfoRemove(profileIds)
            );
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        pendingSpawnIds.remove(playerId);
        ActiveDecoys pair = activeDecoys.get(playerId);
        if (pair != null) {
            removeDecoys(playerId, pair, false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        ActiveDecoys pair = activeDecoys.get(playerId);
        if (pair != null) {
            removeDecoys(playerId, pair, true);
        }
    }

    public void clear() {
        for (var entry : activeDecoys.entrySet()) {
            removeDecoys(entry.getKey(), entry.getValue(), true);
        }
        activeDecoys.clear();
        decoysByEntityId.clear();
        pendingSpawnIds.clear();
    }

    private static double bounded(
            org.bukkit.configuration.ConfigurationSection section,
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

    private static final class FakeBot {
        private final int entityId;
        private final UUID profileId;
        private final String profileName;
        private final int pingMs;
        private final double backwardOffset;
        private final double sideOffset;
        private double x;
        private double y;
        private double z;

        private FakeBot(
                int entityId,
                UUID profileId,
                String profileName,
                int pingMs,
                double backwardOffset,
                double sideOffset
        ) {
            this.entityId = entityId;
            this.profileId = profileId;
            this.profileName = profileName;
            this.pingMs = pingMs;
            this.backwardOffset = backwardOffset;
            this.sideOffset = sideOffset;
        }

        private int entityId() { return entityId; }
        private UUID profileId() { return profileId; }
        private String profileName() { return profileName; }
        private int pingMs() { return pingMs; }
    }

    private record BotReference(UUID ownerId, FakeBot bot, ActiveDecoys pair) {}

    private static final class ActiveDecoys {
        private final List<FakeBot> bots;
        private final AtomicBoolean hitDetected = new AtomicBoolean(false);
        private volatile BukkitTask removalTask;
        private volatile BukkitTask movementTask;
        private double backwardX;
        private double backwardZ;
        private double lastPlayerX;
        private double lastPlayerY;
        private double lastPlayerZ;
        private float lastPlayerYaw;
        private int gazeRetreatTicks;
        private ActiveDecoys(
                List<FakeBot> bots,
                double backwardX,
                double backwardZ,
                float playerYaw,
                double playerX,
                double playerY,
                double playerZ
        ) {
            this.bots = bots;
            this.backwardX = backwardX;
            this.backwardZ = backwardZ;
            this.lastPlayerYaw = playerYaw;
            this.lastPlayerX = playerX;
            this.lastPlayerY = playerY;
            this.lastPlayerZ = playerZ;
        }
    }
}
