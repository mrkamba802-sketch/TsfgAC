package dev.tsfgac.checks.fakehit;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import dev.tsfgac.alerts.AlertManager;
import dev.tsfgac.checks.PacketCheck;
import org.bukkit.Location;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.EnumSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Packet-only decoy-player check.
 *
 * Decoys are sent only to the attacker and never added to the server world.
 * A hit on one of the attacker's active decoy entity IDs is cancelled at the
 * packet layer, flagged, and followed by removal of both decoys.
 *
 * A real melee hit on any living entity (players and mobs) can trigger a
 * decoy pair with a configurable 30-45 percent random chance.
 */
public final class FakeHitCheck implements PacketCheck, Listener {

    private static final int MIN_FAKE_ENTITY_ID = 100_000;
    private static final int MAX_FAKE_ENTITY_ID_EXCLUSIVE = 900_001;
    private static final int DEFAULT_DECOY_LIFETIME_TICKS = 20 * 10;
    private static final int DEFAULT_MAX_FAKE_PING_MS = 120;
    private static final byte INVISIBLE_METADATA_FLAG = 0x20;

    private static final double DECOY_BEHIND_DISTANCE_MIN = 1.5;
    private static final double DECOY_BEHIND_DISTANCE_MAX = 2.0;
    private static final double DECOY_SIDE_DISTANCE_MIN = 1.5;
    private static final double DECOY_SIDE_DISTANCE_MAX = 2.0;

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
    private final ConcurrentHashMap<UUID, AtomicInteger> violations =
            new ConcurrentHashMap<>();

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
        if (reference == null || !reference.ownerId().equals(attackerId)) {
            return;
        }

        // Do not let the fake entity ID reach the server's real entity attack
        // handler. This cancellation is performed immediately on the packet thread.
        event.setCancelled(true);

        if (reference.pair().hitDetected.compareAndSet(false, true)) {
            plugin.getServer().getScheduler().runTask(plugin,
                    () -> handleDecoyHit(attackerId, reference));
        }
    }

    /**
     * A real, non-cancelled melee hit triggers a random decoy opportunity.
     * This Bukkit event works for both Player and mob targets.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onRealEntityDamage(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player attacker)
                || !(event.getEntity() instanceof LivingEntity)
                || event.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK
                || attacker.isDead()
                || !attacker.isOnline()
                || activeDecoys.containsKey(attacker.getUniqueId())) {
            return;
        }

        double selectedChance = ThreadLocalRandom.current().nextDouble(
                minimumSpawnChance, Math.nextUp(maximumSpawnChance)
        );
        if (ThreadLocalRandom.current().nextDouble() >= selectedChance) {
            return;
        }

        spawnDecoyPair(attacker);
    }

    private void spawnDecoyPair(Player player) {
        UUID ownerId = player.getUniqueId();
        if (activeDecoys.containsKey(ownerId) || !player.isOnline()) {
            return;
        }

        Location base = player.getLocation();
        double yawRadians = Math.toRadians(base.getYaw());

        // Minecraft yaw 0 faces +Z. This creates a horizontal backward vector
        // and a perpendicular right-side vector without incorporating pitch.
        Vector backward = new Vector(
                Math.sin(yawRadians), 0.0, -Math.cos(yawRadians)
        );
        Vector right = new Vector(
                Math.cos(yawRadians), 0.0, Math.sin(yawRadians)
        );

        ThreadLocalRandom random = ThreadLocalRandom.current();
        double behindDistance = random.nextDouble(
                DECOY_BEHIND_DISTANCE_MIN, DECOY_BEHIND_DISTANCE_MAX
        );
        double sideDistance = random.nextDouble(
                DECOY_SIDE_DISTANCE_MIN, DECOY_SIDE_DISTANCE_MAX
        );

        Location behindLocation = base.clone().add(
                backward.clone().multiply(behindDistance)
        );
        Location sideLocation = base.clone().add(
                right.clone().multiply(sideDistance)
        ).add(backward.clone().multiply(0.20));

        Set<Integer> reservedIds = new HashSet<>();
        FakeBot behindBot = createFakeBot(reservedIds, behindLocation);
        FakeBot sideBot = createFakeBot(reservedIds, sideLocation);

        ActiveDecoys pair = new ActiveDecoys(List.of(behindBot, sideBot));
        if (activeDecoys.putIfAbsent(ownerId, pair) != null) {
            return;
        }

        BotReference behindReference = new BotReference(ownerId, behindBot, pair);
        BotReference sideReference = new BotReference(ownerId, sideBot, pair);
        decoysByEntityId.put(behindBot.entityId(), behindReference);
        decoysByEntityId.put(sideBot.entityId(), sideReference);

        try {
            for (FakeBot bot : pair.bots) {
                sendFakePlayer(player, bot);

                // Re-assert invisibility on the next client tick as a safeguard
                // against any model state initialized during the spawn packet.
                plugin.getServer().getScheduler().runTaskLater(
                        plugin,
                        () -> resendInvisibleMetadata(ownerId, pair, bot),
                        1L
                );
            }

            // Ten seconds at the normal 20 server ticks per second.
            // Decoy latency is randomized separately and never extends lifetime.
            pair.removalTask = plugin.getServer().getScheduler().runTaskLater(
                    plugin,
                    () -> removeDecoys(ownerId, pair, true),
                    lifetimeTicks
            );

            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " spawned=2"
                        + " ping1=" + pair.bots.get(0).pingMs()
                        + " ping2=" + pair.bots.get(1).pingMs()
                        + " lifetimeTicks=" + lifetimeTicks);
            }
        } catch (RuntimeException exception) {
            plugin.getLogger().warning("Could not spawn FakeHit decoys for "
                    + player.getName() + ": " + exception.getMessage());
            removeDecoys(ownerId, pair, false);
        }
    }

    private FakeBot createFakeBot(Set<Integer> reservedIds, Location location) {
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
                location.getX(),
                location.getY(),
                location.getZ(),
                location.getYaw(),
                location.getPitch()
        );
    }

    private void sendFakePlayer(Player viewer, FakeBot bot) {
        UserProfile profile = new UserProfile(bot.profileId(), bot.profileName());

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

        PacketEvents.getAPI().getPlayerManager().sendPacket(
                viewer,
                new WrapperPlayServerPlayerInfoUpdate(
                        EnumSet.of(
                                WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER,
                                WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_GAME_MODE,
                                WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED,
                                WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LATENCY,
                                WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LIST_ORDER,
                                WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_HAT
                        ),
                        playerInfo
                )
        );

        PacketEvents.getAPI().getPlayerManager().sendPacket(
                viewer,
                new WrapperPlayServerSpawnEntity(
                        bot.entityId(),
                        Optional.of(bot.profileId()),
                        EntityTypes.PLAYER,
                        new Vector3d(bot.x(), bot.y(), bot.z()),
                        bot.pitch(),
                        bot.yaw(),
                        bot.yaw(),
                        0,
                        Optional.of(new Vector3d(0.0, 0.0, 0.0))
                )
        );

        sendInvisibleMetadata(viewer, bot);
    }

    private void resendInvisibleMetadata(UUID ownerId, ActiveDecoys pair, FakeBot bot) {
        if (activeDecoys.get(ownerId) != pair || pair.hitDetected.get()) {
            return;
        }

        Player viewer = plugin.getServer().getPlayer(ownerId);
        if (viewer != null && viewer.isOnline()) {
            sendInvisibleMetadata(viewer, bot);
        }
    }

    private void sendInvisibleMetadata(Player viewer, FakeBot bot) {
        // Entity flags are a BYTE at metadata index 0. Do not write player
        // metadata index 16: on 1.21.4 it is the integer score field (VarInt).
        List<EntityData<?>> metadata = List.of(
                new EntityData<>(0, EntityDataTypes.BYTE, INVISIBLE_METADATA_FLAG)
        );
        PacketEvents.getAPI().getPlayerManager().sendPacket(
                viewer,
                new WrapperPlayServerEntityMetadata(bot.entityId(), metadata)
        );
    }

    private void handleDecoyHit(UUID attackerId, BotReference reference) {
        ActiveDecoys pair = reference.pair();
        if (activeDecoys.get(attackerId) != pair) {
            return;
        }

        Player attacker = plugin.getServer().getPlayer(attackerId);
        if (attacker != null && attacker.isOnline()) {
            int violation = violations.computeIfAbsent(
                    attackerId, ignored -> new AtomicInteger()
            ).incrementAndGet();

            alerts.alert(attacker, checkName, violation);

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
        ActiveDecoys pair = activeDecoys.get(playerId);
        if (pair != null) {
            removeDecoys(playerId, pair, false);
        }
        violations.remove(playerId);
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
        violations.clear();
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

    private record FakeBot(
            int entityId,
            UUID profileId,
            String profileName,
            int pingMs,
            double x,
            double y,
            double z,
            float yaw,
            float pitch
    ) {}

    private record BotReference(UUID ownerId, FakeBot bot, ActiveDecoys pair) {}

    private static final class ActiveDecoys {
        private final List<FakeBot> bots;
        private final AtomicBoolean hitDetected = new AtomicBoolean(false);
        private volatile BukkitTask removalTask;

        private ActiveDecoys(List<FakeBot> bots) {
            this.bots = bots;
        }
    }
}
