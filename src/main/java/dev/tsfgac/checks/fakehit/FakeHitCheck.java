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
import org.bukkit.event.player.PlayerMoveEvent;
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
    // A small angular threshold avoids excessive packet churn while keeping
    // all three decoys safely in the rear half-plane during gradual turns.
    private static final double DECOY_HEADING_CHANGE_DOT =
            Math.cos(Math.toRadians(2.0));
    private static final double MAX_RELATIVE_MOVE_DISTANCE = 2.0;

    // Keep every decoy close enough to remain inside common melee reach.
    private static final double DECOY_BACKWARD_DISTANCE = 1.35;
    private static final double DECOY_SIDE_DISTANCE = 1.35;
    private static final long DECOY_MOVEMENT_PERIOD_TICKS = 1L;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final double minimumSpawnChance;
    private final double maximumSpawnChance;
    private final int lifetimeTicks;
    private final int maximumFakePingMs;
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

        // The formation is always placed opposite the viewer's horizontal
        // camera direction, including when the player is standing still.
        Vector initialBackward = initialBackwardDirection(player);
        ActiveDecoys pair = new ActiveDecoys(
                List.of(behindBot, leftBot, rightBot),
                initialBackward.getX(),
                initialBackward.getZ(),
                player.getLocation().getYaw()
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

            // Recompute the behind-player formation every server tick.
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
        return backwardDirection(player.getLocation().getYaw());
    }

    private Vector backwardDirection(float yaw) {
        // Bukkit's yaw convention: sin(yaw), -cos(yaw) is opposite
        // the horizontal camera direction.
        double yawRadians = Math.toRadians(yaw);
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
        // PlayerMoveEvent captures the actual rotation from incoming movement
        // packets. This avoids relying only on a periodically sampled Bukkit
        // location, which can lag behind rotation-only client packets.
        Vector desiredBackward = backwardDirection(pair.latestYaw);
        double headingDot = pair.backwardX * desiredBackward.getX()
                + pair.backwardZ * desiredBackward.getZ();

        if (headingDot < DECOY_HEADING_CHANGE_DOT) {
            // Do not teleport an existing client entity across the screen:
            // vanilla interpolates entity teleports, which can visibly sweep
            // the decoys through the camera's forward view during a 180 turn.
            // Destroy + respawn at the same entity IDs makes the reposition
            // discrete while preserving the IDs used by the FakeHit detector.
            pair.backwardX = desiredBackward.getX();
            pair.backwardZ = desiredBackward.getZ();
            respawnDecoyFormation(viewer, base, pair);
            return;
        }

        // Recompute exact world positions every tick. There is deliberately no
        // movement speed cap: relative packets use the full player delta.
        for (FakeBot bot : pair.bots) {
            Location next = getDecoyLocation(base, bot, pair);
            double deltaX = next.getX() - bot.x;
            double deltaY = next.getY() - bot.y;
            double deltaZ = next.getZ() - bot.z;
            double distanceSquared = deltaX * deltaX
                    + deltaY * deltaY + deltaZ * deltaZ;

            if (Math.abs(deltaX) > 7.5
                    || Math.abs(deltaY) > 7.5
                    || Math.abs(deltaZ) > 7.5
                    || distanceSquared > MAX_RELATIVE_MOVE_DISTANCE
                    * MAX_RELATIVE_MOVE_DISTANCE) {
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
            } else if (distanceSquared > 1.0E-8) {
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

            bot.x = next.getX();
            bot.y = next.getY();
            bot.z = next.getZ();
        }
    }

    private void respawnDecoyFormation(
            Player viewer,
            Location base,
            ActiveDecoys pair
    ) {
        int[] entityIds = pair.bots.stream()
                .mapToInt(FakeBot::entityId)
                .toArray();
        PacketEvents.getAPI().getPlayerManager().sendPacket(
                viewer,
                new WrapperPlayServerDestroyEntities(entityIds)
        );

        // Keep the profile UUIDs and entity IDs stable so a combat module that
        // already selected a decoy continues targeting the same ID.
        for (FakeBot bot : pair.bots) {
            Location next = getDecoyLocation(base, bot, pair);
            bot.x = next.getX();
            bot.y = next.getY();
            bot.z = next.getZ();

            PacketEvents.getAPI().getPlayerManager().sendPacket(
                    viewer,
                    new WrapperPlayServerSpawnEntity(
                            bot.entityId(),
                            bot.profileId(),
                            EntityTypes.PLAYER,
                            new com.github.retrooper.packetevents.protocol.world.Location(
                                    bot.x, bot.y, bot.z, next.getYaw(), 0.0f
                            ),
                            next.getYaw(),
                            0,
                            null
                    )
            );
            PacketEvents.getAPI().getPlayerManager().sendPacket(
                    viewer,
                    new WrapperPlayServerEntityMetadata(
                            bot.entityId(), partialSkinMetadata()
                    )
            );
        }

        if (debug) {
            plugin.getLogger().info("[CWguard debug] " + viewer.getName()
                    + " check=" + checkName
                    + " result=formation-respawn-behind"
                    + " entityIds=" + entityIds[0] + ","
                    + entityIds[1] + "," + entityIds[2]);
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

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        ActiveDecoys pair = activeDecoys.get(event.getPlayer().getUniqueId());
        Location destination = event.getTo();
        if (pair != null && destination != null) {
            pair.latestYaw = destination.getYaw();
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
        private volatile float latestYaw;
        private ActiveDecoys(
                List<FakeBot> bots,
                double backwardX,
                double backwardZ,
                float initialYaw
        ) {
            this.bots = bots;
            this.backwardX = backwardX;
            this.backwardZ = backwardZ;
            this.latestYaw = initialYaw;
        }
    }
}
