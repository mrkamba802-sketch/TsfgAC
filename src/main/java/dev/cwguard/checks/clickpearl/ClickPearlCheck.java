package dev.cwguard.checks.clickpearl;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUseItem;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Enforces that an ender pearl is actually held before it is thrown.
 *
 * PacketEvents tracks fast pearl hotbar selections, while Bukkit interaction
 * events validate inventory swaps against the authoritative held item.
 * Packet callbacks never access Bukkit player/world state.
 */
public final class ClickPearlCheck implements Listener, PacketCheck {

    private static final long LAUNCH_AUTHORIZATION_NANOS = 300_000_000L;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final long minimumHeldTimeMillis;
    private final long minimumHeldTimeNanos;
    private final long inventoryClickWindowNanos;
    private final long rapidSlotSwapWindowNanos;
    private final long alertCooldownNanos;
    private final boolean allowOffhand;
    private final boolean debug;

    // Bukkit-owned state; accessed only on the server thread.
    private final Map<UUID, HeldSlotState> heldSlots = new ConcurrentHashMap<>();
    private final Map<UUID, PearlAuthorization> authorizedPearlLaunches = new ConcurrentHashMap<>();

    // Packet thread-safe state. The hotbar mask is refreshed from Bukkit on the
    // main thread and is only read in PacketEvents callbacks.
    private final Map<UUID, PacketActivity> packetActivity = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> hotbarPearlMasks = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastViolationAlertNanos = new ConcurrentHashMap<>();

    private BukkitTask snapshotTask;

    public ClickPearlCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "ClickPearl");
        this.minimumHeldTimeMillis = Math.max(
                0L, Math.min(1000L, config.getLong("minimum-held-time-ms", 50L))
        );
        this.minimumHeldTimeNanos = minimumHeldTimeMillis * 1_000_000L;
        this.inventoryClickWindowNanos = Math.max(
                0L, Math.min(2000L, config.getLong("inventory-click-window-ms", 150L))
        ) * 1_000_000L;
        this.rapidSlotSwapWindowNanos = Math.max(
                0L, Math.min(2000L, config.getLong("rapid-slot-swap-window-ms", 300L))
        ) * 1_000_000L;
        long configuredCooldownMillis = Math.max(
                1000L, Math.min(60_000L, config.getLong("alert-cooldown-ms", 5000L))
        );
        long globalAlertCooldownMillis = Math.max(
                0L, (long) Math.ceil(plugin.getConfig().getDouble("alerts.cooldown-seconds", 3.0) * 1000.0)
        );
        // Keep this check's alert interval longer than AlertManager's global
        // queue interval so a long attempt burst cannot build a delayed backlog.
        this.alertCooldownNanos = Math.max(
                configuredCooldownMillis, globalAlertCooldownMillis + 500L
        ) * 1_000_000L;
        this.allowOffhand = config.getBoolean("allow-offhand", true);
        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = debugSection != null && debugSection.getBoolean("enabled", false);

        // Refresh the server-authoritative hotbar item snapshot once per tick.
        // This lets the packet callback identify a selected pearl without
        // touching Bukkit inventory APIs from the Netty thread.
        this.snapshotTask = plugin.getServer().getScheduler().runTaskTimer(
                plugin,
                () -> {
                    for (Player player : plugin.getServer().getOnlinePlayers()) {
                        refreshHotbarPearlMask(player);
                    }
                },
                1L,
                1L
        );
    }

    /**
     * Tracks inventory/slot packet context. Generic use packets are not
     * cancelled because they do not identify their item; actual pearl use is
     * validated against the server-authoritative hand in Bukkit events.
     */
    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.isCancelled()) {
            return;
        }

        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        long now = System.nanoTime();
        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            handleHeldItemChange(playerId, now, new WrapperPlayClientHeldItemChange(event).getSlot());
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.CLICK_WINDOW) {
            handleClickWindow(playerId, now, new WrapperPlayClientClickWindow(event));
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.USE_ITEM) {
            handleUsePacket(event, playerId, now, new WrapperPlayClientUseItem(event).getHand());
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            handleUsePacket(
                    event,
                    playerId,
                    now,
                    new WrapperPlayClientPlayerBlockPlacement(event).getHand()
            );
        }
    }

    private void handleHeldItemChange(UUID playerId, long now, int slot) {
        if (slot < 0 || slot > 8) {
            return;
        }

        boolean selectedSlotContainsPearl =
                (hotbarPearlMasks.getOrDefault(playerId, 0) & (1 << slot)) != 0;

        packetActivity.compute(playerId, (ignored, previous) -> {
            PacketActivity old = previous == null ? PacketActivity.empty() : previous;
            long rapidSwapUntil = old.rapidSwapUntilNanos();
            if (old.lastRequestedSlot() >= 0
                    && old.lastRequestedSlot() != slot
                    && ClickPearlMath.isRecent(now, old.lastSlotChangeNanos(), rapidSlotSwapWindowNanos)) {
                rapidSwapUntil = now + rapidSlotSwapWindowNanos;
            }

            return new PacketActivity(
                    slot,
                    now,
                    selectedSlotContainsPearl ? now : 0L,
                    rapidSwapUntil,
                    old.lastInventoryClickNanos(),
                    old.lastPearlInventoryActionNanos(),
                    old.lastInventoryWindowId(),
                    old.lastInventorySlot(),
                    old.lastInventoryClickType()
            );
        });
    }

    private void handleClickWindow(UUID playerId, long now, WrapperPlayClientClickWindow click) {
        boolean touchedPearl = clickTouchesPearl(click);
        packetActivity.compute(playerId, (ignored, previous) -> {
            PacketActivity old = previous == null ? PacketActivity.empty() : previous;
            return new PacketActivity(
                    old.lastRequestedSlot(),
                    old.lastSlotChangeNanos(),
                    old.lastPearlSlotSelectionNanos(),
                    old.rapidSwapUntilNanos(),
                    now,
                    touchedPearl ? now : old.lastPearlInventoryActionNanos(),
                    click.getWindowId(),
                    click.getSlot(),
                    click.getWindowClickType().name()
            );
        });
    }

    private void handleUsePacket(
            PacketReceiveEvent event,
            UUID playerId,
            long now,
            InteractionHand hand
    ) {
        if (hand == InteractionHand.OFF_HAND && allowOffhand) {
            return;
        }

        PacketActivity activity = packetActivity.get(playerId);
        if (activity == null) {
            return;
        }

        // HELD_ITEM_CHANGE followed almost immediately by a use packet is the
        // signature of a client that briefly selects a pearl hotbar slot.
        // Keep this window short so ordinary players are not punished for
        // selecting a pearl and then using it normally.
        boolean recentPearlSlotSelection = ClickPearlMath.isRecent(
                now,
                activity.lastPearlSlotSelectionNanos(),
                minimumHeldTimeNanos
        );
        if (!recentPearlSlotSelection) {
            return;
        }

        event.setCancelled(true);
        long ageMillis = Math.max(
                0L,
                (now - activity.lastPearlSlotSelectionNanos()) / 1_000_000L
        );
        String reason = "instant-pearl-hotbar-selection";
        String details = "&7hand=&e" + hand.name()
                + " &7reason=&c" + reason
                + " &7slotAgeMs=&e" + ageMillis
                + " &7slot=&f" + activity.lastRequestedSlot();
        queueViolation(playerId, details, "packet-cancelled", reason);
    }

    private boolean clickTouchesPearl(WrapperPlayClientClickWindow click) {
        if (isPacketPearl(click.getCarriedItemStack())) {
            return true;
        }

        Optional<Map<Integer, com.github.retrooper.packetevents.protocol.item.ItemStack>> changedSlots =
                click.getSlots();
        if (changedSlots.isEmpty()) {
            return false;
        }

        for (com.github.retrooper.packetevents.protocol.item.ItemStack stack
                : changedSlots.get().values()) {
            if (isPacketPearl(stack)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPacketPearl(
            com.github.retrooper.packetevents.protocol.item.ItemStack item
    ) {
        return item != null
                && !item.isEmpty()
                && item.getType() != null
                && "minecraft:ender_pearl".equals(item.getType().getName());
    }

    public void initialize(Player player) {
        if (player == null) {
            return;
        }

        long now = System.nanoTime();
        heldSlots.put(player.getUniqueId(), new HeldSlotState(
                player.getInventory().getHeldItemSlot(),
                now - minimumHeldTimeNanos
        ));
        refreshHotbarPearlMask(player);
    }

    private void refreshHotbarPearlMask(Player player) {
        int mask = 0;
        for (int slot = 0; slot < 9; slot++) {
            if (isPearl(player.getInventory().getItem(slot))) {
                mask |= (1 << slot);
            }
        }
        hotbarPearlMasks.put(player.getUniqueId(), mask);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        initialize(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHeldSlotChange(PlayerItemHeldEvent event) {
        Player player = event.getPlayer();
        heldSlots.put(player.getUniqueId(), new HeldSlotState(event.getNewSlot(), System.nanoTime()));
        refreshHotbarPearlMask(player);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }

        if (isPearl(event.getCurrentItem()) || isPearl(event.getCursor())) {
            markPearlInventoryAction(player, event.getView().getTopInventory().getSize(), event.getSlot());
        }

        // Refresh after the inventory transaction has completed.
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) {
                refreshHotbarPearlMask(player);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }

        boolean touchesPearl = event.getOldCursor() != null && isPearl(event.getOldCursor());
        if (!touchesPearl) {
            touchesPearl = event.getNewItems().values().stream().anyMatch(ClickPearlCheck::isPearl);
        }
        if (touchesPearl) {
            markPearlInventoryAction(player, event.getView().getTopInventory().getSize(), -1);
        }

        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) {
                refreshHotbarPearlMask(player);
            }
        });
    }

    private void markPearlInventoryAction(Player player, int windowId, int slot) {
        long now = System.nanoTime();
        UUID playerId = player.getUniqueId();
        packetActivity.compute(playerId, (ignored, previous) -> {
            PacketActivity old = previous == null ? PacketActivity.empty() : previous;
            return new PacketActivity(
                    old.lastRequestedSlot(),
                    old.lastSlotChangeNanos(),
                    old.lastPearlSlotSelectionNanos(),
                    old.rapidSwapUntilNanos(),
                    now,
                    now,
                    windowId,
                    slot,
                    "BUKKIT_INVENTORY"
            );
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onPearlUse(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        if (!isPearl(event.getItem())) {
            return;
        }

        EquipmentSlot hand = event.getHand();
        if (hand == null || (hand != EquipmentSlot.HAND && hand != EquipmentSlot.OFF_HAND)) {
            return;
        }

        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        long now = System.nanoTime();

        // Never trust the client-side item snapshot on its own. Confirm that
        // the authoritative server inventory has a pearl in the actual hand.
        ItemStack serverHandItem = hand == EquipmentSlot.HAND
                ? player.getInventory().getItemInMainHand()
                : player.getInventory().getItemInOffHand();
        boolean serverHandHasPearl = isPearl(serverHandItem);
        boolean eventHandHasPearl = isPearl(event.getItem());

        int selectedSlot = player.getInventory().getHeldItemSlot();
        HeldSlotState slotState = heldSlots.get(playerId);
        if (slotState == null || slotState.slot() != selectedSlot) {
            slotState = new HeldSlotState(selectedSlot, now - minimumHeldTimeNanos);
            heldSlots.put(playerId, slotState);
        }

        PacketActivity activity = packetActivity.get(playerId);
        boolean recentInventoryPearlSwap = hand == EquipmentSlot.HAND
                && activity != null
                && ClickPearlMath.isRecent(
                        now,
                        activity.lastPearlInventoryActionNanos(),
                        inventoryClickWindowNanos
                );
        boolean recentQuickPearlSelect = hand == EquipmentSlot.HAND
                && activity != null
                && ClickPearlMath.isRecent(
                        now,
                        activity.lastPearlSlotSelectionNanos(),
                        minimumHeldTimeNanos
                );
        boolean suspiciousMainHandSwap = recentInventoryPearlSwap || recentQuickPearlSelect;

        boolean allowed = ClickPearlMath.isAllowedHandUse(
                eventHandHasPearl,
                serverHandHasPearl,
                hand == EquipmentSlot.OFF_HAND,
                allowOffhand
        ) && !suspiciousMainHandSwap;

        if (!allowed) {
            event.setUseInteractedBlock(Event.Result.DENY);
            event.setUseItemInHand(Event.Result.DENY);
            event.setCancelled(true);

            String reason = !serverHandHasPearl ? "pearl-not-in-server-hand"
                    : !eventHandHasPearl ? "event-hand-item-mismatch"
                    : recentInventoryPearlSwap ? "recent-inventory-pearl-swap"
                    : recentQuickPearlSelect ? "instant-pearl-hotbar-selection"
                    : "offhand-use-disabled";
            String details = "&7hand=&e" + hand.name()
                    + " &7serverHandPearl=&c" + serverHandHasPearl
                    + " &7eventHandPearl=&c" + eventHandHasPearl
                    + " &7slot=&f" + selectedSlot
                    + " &7reason=&c" + reason;
            queueViolation(playerId, details, "interaction-cancelled", reason);

            if (debug) {
                plugin.getLogger().info("[CWguard debug] " + player.getName()
                        + " check=" + checkName
                        + " hand=" + hand
                        + " serverHandPearl=" + serverHandHasPearl
                        + " eventHandPearl=" + eventHandHasPearl
                        + " slot=" + selectedSlot
                        + " recentInventoryPearlSwap=" + recentInventoryPearlSwap
                        + " recentQuickPearlSelect=" + recentQuickPearlSelect);
            }
            return;
        }

        // If another interaction handler explicitly denied item use, don't
        // issue a launch token for a projectile that should not be spawned.
        if (event.useItemInHand() == Event.Result.DENY) {
            return;
        }

        authorizePearlLaunch(playerId, now, hand, selectedSlot);
    }

    private boolean hasRecentPearlPacketAction(PacketActivity activity, long now) {
        if (activity == null) {
            return false;
        }
        return ClickPearlMath.isRecent(
                        now,
                        activity.lastPearlInventoryActionNanos(),
                        inventoryClickWindowNanos
                )
                || ClickPearlMath.isRecent(
                        now,
                        activity.lastPearlSlotSelectionNanos(),
                        minimumHeldTimeNanos
                )
                || (activity.rapidSwapUntilNanos() >= now
                        && ClickPearlMath.isRecent(
                                now,
                                activity.lastPearlSlotSelectionNanos(),
                                rapidSlotSwapWindowNanos
                        ));
    }

    /**
     * Last-resort guard: a player-fired EnderPearl must have a matching, very
     * recent allowed PlayerInteractEvent. This catches client mods that bypass
     * the expected interaction path but still ask the server to spawn a pearl.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPearlProjectileLaunch(ProjectileLaunchEvent event) {
        if (!(event.getEntity() instanceof EnderPearl pearl)
                || !(pearl.getShooter() instanceof Player player)) {
            return;
        }

        UUID playerId = player.getUniqueId();
        PearlAuthorization authorization = authorizedPearlLaunches.remove(playerId);
        long now = System.nanoTime();
        if (authorization != null
                && now <= authorization.expiresAtNanos()
                && (authorization.hand() == EquipmentSlot.OFF_HAND && allowOffhand
                || authorization.hand() == EquipmentSlot.HAND
                && player.getInventory().getHeldItemSlot() == authorization.hotbarSlot())) {
            return;
        }

        event.setCancelled(true);
        String reason = authorization == null
                ? "projectile-without-hand-use"
                : "projectile-with-invalid-hand-authorization";
        queueViolation(
                playerId,
                "&7reason=&c" + reason + " &7projectile=&fEnderPearl",
                "projectile-cancelled",
                reason
        );
    }

    private void authorizePearlLaunch(
            UUID playerId,
            long now,
            EquipmentSlot hand,
            int hotbarSlot
    ) {
        authorizedPearlLaunches.put(playerId, new PearlAuthorization(
                now + LAUNCH_AUTHORIZATION_NANOS,
                hand,
                hand == EquipmentSlot.HAND ? hotbarSlot : -1
        ));
    }

    private boolean queueViolation(UUID playerId, String details, String action, String reason) {
        long now = System.nanoTime();
        if (!claimViolationAlert(playerId, now)) {
            if (debug) {
                plugin.getLogger().info("[CWguard debug] uuid=" + playerId
                        + " check=" + checkName
                        + " alert-suppressed=per-player-cooldown"
                        + " action=" + action
                        + " reason=" + reason);
            }
            return false;
        }

        if (debug) {
            plugin.getLogger().info("[CWguard debug] uuid=" + playerId
                    + " check=" + checkName
                    + " action=" + action
                    + " reason=" + reason
                    + " details=" + details);
        }

        // AlertManager uses Bukkit scheduler/player APIs and must run on main.
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            Player player = plugin.getServer().getPlayer(playerId);
            if (player != null && player.isOnline()) {
                alerts.recordViolation(player, checkName, details);
            }
        });
        return true;
    }

    private boolean claimViolationAlert(UUID playerId, long now) {
        AtomicBoolean claimed = new AtomicBoolean();
        lastViolationAlertNanos.compute(playerId, (ignored, lastAlert) -> {
            if (ClickPearlMath.isAlertCooldownElapsed(now, lastAlert, alertCooldownNanos)) {
                claimed.set(true);
                return now;
            }
            return lastAlert;
        });
        return claimed.get();
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        heldSlots.remove(playerId);
        packetActivity.remove(playerId);
        hotbarPearlMasks.remove(playerId);
        authorizedPearlLaunches.remove(playerId);
        lastViolationAlertNanos.remove(playerId);
    }

    public void clear() {
        heldSlots.clear();
        packetActivity.clear();
        hotbarPearlMasks.clear();
        authorizedPearlLaunches.clear();
        lastViolationAlertNanos.clear();
        if (snapshotTask != null) {
            snapshotTask.cancel();
            snapshotTask = null;
        }
    }

    private static boolean isPearl(ItemStack item) {
        return item != null && item.getType() == Material.ENDER_PEARL;
    }

    private record HeldSlotState(int slot, long selectedAtNanos) {
    }

    private record PearlAuthorization(
            long expiresAtNanos,
            EquipmentSlot hand,
            int hotbarSlot
    ) {
    }

    private record PacketActivity(
            int lastRequestedSlot,
            long lastSlotChangeNanos,
            long lastPearlSlotSelectionNanos,
            long rapidSwapUntilNanos,
            long lastInventoryClickNanos,
            long lastPearlInventoryActionNanos,
            int lastInventoryWindowId,
            int lastInventorySlot,
            String lastInventoryClickType
    ) {
        private static PacketActivity empty() {
            return new PacketActivity(-1, 0L, 0L, 0L, 0L, 0L, -1, -1, "none");
        }
    }
}
