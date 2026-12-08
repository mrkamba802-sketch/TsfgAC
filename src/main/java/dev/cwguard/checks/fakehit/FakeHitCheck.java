package dev.cwguard.checks.fakehit;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.TextureProperty;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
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

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Packet-only FakeHit decoy.
 *
 * One visible client-side player follows the suspected player. It is never
 * created in the server world and therefore cannot collide with real players
 * or entities. Attacks against its private entity ID are cancelled and routed
 * through the existing AlertManager.
 */
public final class FakeHitCheck implements PacketCheck, Listener {

    private static final int MIN_FAKE_ENTITY_ID = 100_000;
    private static final int MAX_FAKE_ENTITY_ID_EXCLUSIVE = 900_001;
    private static final int DEFAULT_LIFETIME_TICKS = 20 * 5;
    private static final int DEFAULT_MAX_FAKE_PING_MS = 120;

    // Enable all player skin layers. Entity flags are not modified, so the bot
    // remains an ordinary visible client-side player.
    private static final byte FULL_SKIN_LAYERS = 0x7F;

    private static final double FOLLOW_DISTANCE = 1.65;
    private static final double FLY_HEIGHT = 0.35;
    private static final double MAX_RELATIVE_MOVE_DISTANCE = 2.0;
    private static final double MAX_FOLLOW_TURN_RADIANS = Math.toRadians(18.0);
    private static final long MOVEMENT_PERIOD_TICKS = 1L;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final double minimumSpawnChance;
    private final double maximumSpawnChance;
    private final int lifetimeTicks;
    private final int maximumFakePingMs;
    private final boolean debug;

    private final ConcurrentHashMap<UUID, ActiveBot> activeBots =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, BotReference> botsByEntityId =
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
                config, "minimum-spawn-chance", 0.15, 0.15, 0.20
        );
        this.maximumSpawnChance = bounded(
                config, "maximum-spawn-chance", 0.20,
                this.minimumSpawnChance, 0.20
        );
        this.lifetimeTicks = Math.max(
                1, Math.min(1200, config.getInt(
                        "lifetime-ticks", DEFAULT_LIFETIME_TICKS
                ))
        );
        this.maximumFakePingMs = Math.max(
                1, Math.min(DEFAULT_MAX_FAKE_PING_MS, config.getInt(
                        "maximum-fake-ping-ms", DEFAULT_MAX_FAKE_PING_MS
                ))
        );

        org.bukkit.configuration.ConfigurationSection debugSection =
                config.getConfigurationSection("debug");
        this.debug = debugSection != null
                && debugSection.getBoolean("enabled", false);
    }

    /**
     * PacketEvents invokes this method on its packet-processing thread.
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

        BotReference reference = botsByEntityId.get(attackedEntityId);
        if (reference != null && reference.ownerId().equals(attackerId)) {
            // Do not allow the fake entity ID to reach a real damage handler.
            event.setCancelled(true);
            if (reference.activeBot().hitDetected.compareAndSet(false, true)) {
                plugin.getServer().getScheduler().runTask(
                        plugin, () -> handleBotHit(attackerId, reference)
                );
            }
            return;
        }

        // The random chance is rolled on real melee packets. Only one bot can
        // exist for a player at a time.
        if (activeBots.containsKey(attackerId)
                || !pendingSpawnIds.add(attackerId)) {
            return;
        }

        plugin.getServer().getScheduler().runTask(plugin, () -> {
            pendingSpawnIds.remove(attackerId);

            Player attacker = plugin.getServer().getPlayer(attackerId);
            if (attacker == null || !attacker.isOnline()
                    || activeBots.containsKey(attackerId)) {
                return;
            }

            ThreadLocalRandom random = ThreadLocalRandom.current();
            double selectedChance = random.nextDouble(
                    minimumSpawnChance, Math.nextUp(maximumSpawnChance)
            );
            if (random.nextDouble() < selectedChance) {
                spawnBot(attacker, lifetimeTicks, "automatic");
            }
        });
    }

    /**
     * Spawns a bot for a manual command. The caller supplies its lifetime
     * in server ticks. Returns false if this player already has an active bot.
     */
    public boolean spawnManualBot(Player player, long durationTicks) {
        if (player == null || !player.isOnline() || durationTicks < 1L) {
            return false;
        }
        return spawnBot(player, durationTicks, "manual");
    }

    private boolean spawnBot(Player player, long durationTicks, String source) {
        UUID ownerId = player.getUniqueId();
        if (activeBots.containsKey(ownerId) || !player.isOnline()) {
            return false;
        }

        FakeBot bot = createFakeBot();
        Location initialLocation = player.getLocation();
        ActiveBot activeBot = new ActiveBot(
                bot,
                initialLocation.getX(),
                initialLocation.getY() + FLY_HEIGHT,
                initialLocation.getZ(),
                initialLocation.getYaw(),
                source
        );

        if (activeBots.putIfAbsent(ownerId, activeBot) != null) {
            return false;
        }

        BotReference reference = new BotReference(ownerId, bot, activeBot);
        botsByEntityId.put(bot.entityId(), reference);

        try {
            sendFakePlayer(player, bot, activeBot);

            plugin.getServer().getScheduler().runTaskLater(
                    plugin,
                    () -> resendSkinMetadata(ownerId, activeBot),
                    2L
            );

            activeBot.movementTask = plugin.getServer().getScheduler().runTaskTimer(
                    plugin,
                    () -> updateBotPosition(ownerId, activeBot),
                    1L,
                    MOVEMENT_PERIOD_TICKS
            );

            activeBot.removalTask = plugin.getServer().getScheduler().runTaskLater(
                    plugin,
                    () -> removeBot(ownerId, activeBot, true),
                    durationTicks
            );

            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " spawned=1"
                        + " source=" + source
                        + " entityId=" + bot.entityId()
                        + " lifetimeTicks=" + durationTicks);
            }
            return true;
        } catch (RuntimeException exception) {
            plugin.getLogger().warning("Could not spawn FakeHit bot for "
                    + player.getName() + ": " + exception.getMessage());
            removeBot(ownerId, activeBot, false);
            return false;
        }
    }

    private FakeBot createFakeBot() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int entityId;
        do {
            entityId = random.nextInt(
                    MIN_FAKE_ENTITY_ID, MAX_FAKE_ENTITY_ID_EXCLUSIVE
            );
        } while (botsByEntityId.containsKey(entityId));

        return new FakeBot(
                entityId,
                UUID.randomUUID(),
                "Player" + random.nextInt(100_000, 1_000_000),
                random.nextInt(1, maximumFakePingMs + 1)
        );
    }

    private void sendFakePlayer(
            Player viewer,
            FakeBot bot,
            ActiveBot activeBot
    ) {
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

        // Follow PacketEvents' NPC sequence: add profile before spawning entity.
        sendPlayerInfoUpdate(
                viewer, WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER, playerInfo
        );
        sendPlayerInfoUpdate(
                viewer, WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_GAME_MODE, playerInfo
        );
        sendPlayerInfoUpdate(
                viewer, WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED, playerInfo
        );
        sendPlayerInfoUpdate(
                viewer, WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LATENCY, playerInfo
        );
        sendPlayerInfoUpdate(
                viewer, WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LIST_ORDER, playerInfo
        );
        sendPlayerInfoUpdate(
                viewer, WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_HAT, playerInfo
        );

        Location location = getBotLocation(viewer.getLocation(), activeBot);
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

        PacketEvents.getAPI().getPlayerManager().sendPacket(
                viewer,
                new WrapperPlayServerEntityMetadata(
                        bot.entityId(), skinMetadata()
                )
        );
    }

    private void sendPlayerInfoUpdate(
            Player viewer,
            WrapperPlayServerPlayerInfoUpdate.Action action,
            WrapperPlayServerPlayerInfoUpdate.PlayerInfo info
    ) {
        PacketEvents.getAPI().getPlayerManager().sendPacket(
                viewer, new WrapperPlayServerPlayerInfoUpdate(action, info)
        );
    }

    private Location getBotLocation(Location base, ActiveBot activeBot) {
        Location location = base.clone().add(
                activeBot.backwardX * FOLLOW_DISTANCE,
                FLY_HEIGHT,
                activeBot.backwardZ * FOLLOW_DISTANCE
        );

        // The bot faces the player while following just behind them.
        location.setYaw(base.getYaw() + 180.0f);
        location.setPitch(0.0f);
        return location;
    }

    private void updateBotPosition(UUID ownerId, ActiveBot activeBot) {
        if (activeBots.get(ownerId) != activeBot || activeBot.hitDetected.get()) {
            return;
        }

        Player viewer = plugin.getServer().getPlayer(ownerId);
        if (viewer == null || !viewer.isOnline()) {
            removeBot(ownerId, activeBot, false);
            return;
        }

        Location base = viewer.getLocation();
        updateFollowHeading(activeBot, activeBot.latestYaw);
        Location next = getBotLocation(base, activeBot);

        double deltaX = next.getX() - activeBot.bot.x;
        double deltaY = next.getY() - activeBot.bot.y;
        double deltaZ = next.getZ() - activeBot.bot.z;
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
                            activeBot.bot.entityId(),
                            new Vector3d(next.getX(), next.getY(), next.getZ()),
                            next.getYaw(),
                            0.0f,
                            true
                    )
            );
        } else if (distanceSquared > 1.0E-8
                || Math.abs(next.getYaw() - activeBot.lastSentYaw) > 0.5f) {
            PacketEvents.getAPI().getPlayerManager().sendPacket(
                    viewer,
                    new WrapperPlayServerEntityRelativeMoveAndRotation(
                            activeBot.bot.entityId(),
                            deltaX,
                            deltaY,
                            deltaZ,
                            next.getYaw(),
                            0.0f,
                            true
                    )
            );
        }

        activeBot.bot.x = next.getX();
        activeBot.bot.y = next.getY();
        activeBot.bot.z = next.getZ();
        activeBot.lastSentYaw = next.getYaw();
    }

    private void updateFollowHeading(ActiveBot activeBot, float yaw) {
        double yawRadians = Math.toRadians(yaw);
        double desiredX = Math.sin(yawRadians);
        double desiredZ = -Math.cos(yawRadians);

        double dot = activeBot.backwardX * desiredX
                + activeBot.backwardZ * desiredZ;
        double cross = activeBot.backwardX * desiredZ
                - activeBot.backwardZ * desiredX;
        double angle = Math.atan2(cross, dot);
        double step = Math.max(
                -MAX_FOLLOW_TURN_RADIANS,
                Math.min(MAX_FOLLOW_TURN_RADIANS, angle)
        );

        double cos = Math.cos(step);
        double sin = Math.sin(step);
        double nextX = activeBot.backwardX * cos
                - activeBot.backwardZ * sin;
        double nextZ = activeBot.backwardX * sin
                + activeBot.backwardZ * cos;
        double length = Math.sqrt(nextX * nextX + nextZ * nextZ);
        if (length > 1.0E-8) {
            activeBot.backwardX = nextX / length;
            activeBot.backwardZ = nextZ / length;
        }
    }

    private List<EntityData<?>> skinMetadata() {
        // Player model-part customization is BYTE metadata index 17 in 1.21.4.
        // No invisibility entity flag is sent.
        return List.of(
                new EntityData<>(17, EntityDataTypes.BYTE, FULL_SKIN_LAYERS)
        );
    }

    private void resendSkinMetadata(UUID ownerId, ActiveBot activeBot) {
        if (activeBots.get(ownerId) != activeBot || activeBot.hitDetected.get()) {
            return;
        }
        Player viewer = plugin.getServer().getPlayer(ownerId);
        if (viewer != null && viewer.isOnline()) {
            PacketEvents.getAPI().getPlayerManager().sendPacket(
                    viewer,
                    new WrapperPlayServerEntityMetadata(
                            activeBot.bot.entityId(), skinMetadata()
                    )
            );
        }
    }

    private void handleBotHit(UUID attackerId, BotReference reference) {
        ActiveBot activeBot = reference.activeBot();
        if (activeBots.get(attackerId) != activeBot) {
            return;
        }

        Player attacker = plugin.getServer().getPlayer(attackerId);
        if (attacker != null && attacker.isOnline()) {
            double botDistance = distanceToBot(attacker, activeBot);
            double ageSeconds = Math.max(0.0,
                    (System.nanoTime() - activeBot.spawnedAtNanos) / 1_000_000_000.0);
            String details = "&7bot=&e" + reference.bot().profileName()
                    + " &7distance=&e" + String.format(java.util.Locale.ROOT, "%.2f", botDistance)
                    + " &7source=" + (activeBot.source.equals("manual") ? "&bmanual" : "&aauto")
                    + " &7age=&f" + String.format(java.util.Locale.ROOT, "%.1f", ageSeconds) + "s";
            alerts.recordViolation(attacker, checkName, details);

            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + attacker.getName()
                        + " check=" + checkName
                        + " result=decoy-attacked"
                        + " fakeName=" + reference.bot().profileName()
                        + " entityId=" + reference.bot().entityId());
            }
        }

        removeBot(attackerId, activeBot, true);
    }

    private double distanceToBot(Player attacker, ActiveBot activeBot) {
        Location eye = attacker.getEyeLocation();
        double dx = Math.max(Math.abs(eye.getX() - activeBot.bot.x) - 0.30, 0.0);
        double dz = Math.max(Math.abs(eye.getZ() - activeBot.bot.z) - 0.30, 0.0);
        double minimumY = activeBot.bot.y;
        double maximumY = minimumY + 1.80;
        double dy = eye.getY() < minimumY ? minimumY - eye.getY()
                : eye.getY() > maximumY ? eye.getY() - maximumY : 0.0;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private void removeBot(UUID ownerId, ActiveBot activeBot, boolean sendPackets) {
        if (!activeBots.remove(ownerId, activeBot)) {
            return;
        }

        cancelTask(activeBot.removalTask);
        cancelTask(activeBot.movementTask);
        botsByEntityId.remove(activeBot.bot.entityId());

        Player viewer = sendPackets ? plugin.getServer().getPlayer(ownerId) : null;
        if (viewer != null && viewer.isOnline()) {
            PacketEvents.getAPI().getPlayerManager().sendPacket(
                    viewer,
                    new WrapperPlayServerDestroyEntities(
                            new int[]{activeBot.bot.entityId()}
                    )
            );
            PacketEvents.getAPI().getPlayerManager().sendPacket(
                    viewer,
                    new WrapperPlayServerPlayerInfoRemove(
                            List.of(activeBot.bot.profileId())
                    )
            );
        }
    }

    private void cancelTask(BukkitTask task) {
        if (task != null && !task.isCancelled()) {
            task.cancel();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        ActiveBot activeBot = activeBots.get(event.getPlayer().getUniqueId());
        Location destination = event.getTo();
        if (activeBot != null && destination != null) {
            activeBot.latestYaw = destination.getYaw();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        pendingSpawnIds.remove(playerId);
        ActiveBot activeBot = activeBots.get(playerId);
        if (activeBot != null) {
            removeBot(playerId, activeBot, false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        ActiveBot activeBot = activeBots.get(playerId);
        if (activeBot != null) {
            removeBot(playerId, activeBot, true);
        }
    }

    public void clear() {
        for (var entry : activeBots.entrySet()) {
            removeBot(entry.getKey(), entry.getValue(), true);
        }
        activeBots.clear();
        botsByEntityId.clear();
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
        private double x;
        private double y;
        private double z;

        private FakeBot(int entityId, UUID profileId, String profileName, int pingMs) {
            this.entityId = entityId;
            this.profileId = profileId;
            this.profileName = profileName;
            this.pingMs = pingMs;
        }

        private int entityId() { return entityId; }
        private UUID profileId() { return profileId; }
        private String profileName() { return profileName; }
        private int pingMs() { return pingMs; }
    }

    private record BotReference(UUID ownerId, FakeBot bot, ActiveBot activeBot) {}

    private static final class ActiveBot {
        private final FakeBot bot;
        private final AtomicBoolean hitDetected = new AtomicBoolean(false);
        private final String source;
        private final long spawnedAtNanos = System.nanoTime();
        private volatile BukkitTask removalTask;
        private volatile BukkitTask movementTask;
        private volatile float latestYaw;
        private volatile double backwardX;
        private volatile double backwardZ;
        private float lastSentYaw;

        private ActiveBot(
                FakeBot bot,
                double x,
                double y,
                double z,
                float initialYaw,
                String source
        ) {
            this.bot = bot;
            this.source = source;
            this.bot.x = x;
            this.bot.y = y;
            this.bot.z = z;
            this.latestYaw = initialYaw;

            double yawRadians = Math.toRadians(initialYaw);
            this.backwardX = Math.sin(yawRadians);
            this.backwardZ = -Math.cos(yawRadians);
            this.lastSentYaw = initialYaw + 180.0f;
        }
    }
}
