package dev.tsfgac.checks.clickpearl;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import dev.tsfgac.alerts.AlertManager;
import dev.tsfgac.checks.PacketCheck;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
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

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Prevents ender pearls from being used through short-lived hotbar or
 * inventory swaps. The server cannot identify a client's keybind directly,
 * so the check enforces a stable main-hand selection before allowing use.
 */
public final class ClickPearlCheck implements Listener, PacketCheck {

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final long minimumHeldTimeMillis;
    private final long minimumHeldTimeNanos;
    private final long inventoryClickWindowNanos;
    private final long rapidSlotSwapWindowNanos;
    private final boolean allowOffhand;
    private final boolean debug;

    // Bukkit events are handled on the main server thread.
    private final Map<UUID, HeldSlotState> heldSlots = new HashMap<>();
    // Packet callbacks run off-thread; only immutable timestamps/slot ids are stored here.
    private final Map<UUID, PacketActivity> packetActivity = new ConcurrentHashMap<>();

    public ClickPearlCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "ClickPearl");
        this.minimumHeldTimeMillis = Math.max(
                0L, Math.min(1000L, config.getLong("minimum-held-time-ms", 100L))
        );
        this.minimumHeldTimeNanos = minimumHeldTimeMillis * 1_000_000L;
        this.inventoryClickWindowNanos = Math.max(
                0L, Math.min(2000L, config.getLong("inventory-click-window-ms", 350L))
        ) * 1_000_000L;
        this.rapidSlotSwapWindowNanos = Math.max(
                0L, Math.min(2000L, config.getLong("rapid-slot-swap-window-ms", 250L))
        ) * 1_000_000L;
        this.allowOffhand = config.getBoolean("allow-offhand", true);
        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = debugSection != null && debugSection.getBoolean("enabled", false);
    }


    /**
     * Tracks raw serverbound slot and container-click packets. Bukkit inventory
     * events alone are not sufficient for clients that batch several inventory
     * actions and an item-use packet in one network burst.
     *
     * Do not access Bukkit state here: PacketEvents calls this on its network thread.
     */
    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        long now = System.nanoTime();
        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            int slot = new WrapperPlayClientHeldItemChange(event).getSlot();
            if (slot < 0 || slot > 8) {
                return;
            }

            packetActivity.compute(playerId, (ignored, previous) -> {
                long rapidSwapUntil = previous == null ? 0L : previous.rapidSwapUntilNanos();
                if (previous != null
                        && previous.lastRequestedSlot() != slot
                        && ClickPearlMath.isRecent(
                                now,
                                previous.lastSlotChangeNanos(),
                                rapidSlotSwapWindowNanos
                        )) {
                    rapidSwapUntil = now + rapidSlotSwapWindowNanos;
                }

                return new PacketActivity(
                        slot,
                        now,
                        rapidSwapUntil,
                        previous == null ? 0L : previous.lastInventoryClickNanos(),
                        previous == null ? -1 : previous.lastInventoryWindowId(),
                        previous == null ? -1 : previous.lastInventorySlot()
                );
            });
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.CLICK_WINDOW) {
            WrapperPlayClientClickWindow click = new WrapperPlayClientClickWindow(event);
            packetActivity.compute(playerId, (ignored, previous) -> new PacketActivity(
                    previous == null ? -1 : previous.lastRequestedSlot(),
                    previous == null ? 0L : previous.lastSlotChangeNanos(),
                    previous == null ? 0L : previous.rapidSwapUntilNanos(),
                    now,
                    click.getWindowId(),
                    click.getSlot()
            ));
        }
    }

    public void initialize(Player player) {
        if (player == null) {
            return;
        }

        // A slot already selected when the plugin starts is considered stable.
        long now = System.nanoTime();
        heldSlots.put(player.getUniqueId(), new HeldSlotState(
                player.getInventory().getHeldItemSlot(),
                now - minimumHeldTimeNanos
        ));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        initialize(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHeldSlotChange(PlayerItemHeldEvent event) {
        heldSlots.put(
                event.getPlayer().getUniqueId(),
                new HeldSlotState(event.getNewSlot(), System.nanoTime())
        );
    }

    /**
     * Inventory number-key swaps can put a pearl into the currently selected
     * hotbar slot without a PlayerItemHeldEvent. Mark those swaps as transient
     * too, so the following use packet cannot throw the pearl immediately.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }

        int selectedSlot = player.getInventory().getHeldItemSlot();
        boolean selectedHotbarAffected = event.getClick() == ClickType.NUMBER_KEY
                ? event.getHotbarButton() == selectedSlot
                : event.getClickedInventory() == player.getInventory()
                && event.getSlot() == selectedSlot + 27;

        if (!selectedHotbarAffected
                || (!isPearl(event.getCurrentItem()) && !isPearl(event.getCursor()))) {
            return;
        }

        markSlotTransient(player, selectedSlot);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }

        int selectedSlot = player.getInventory().getHeldItemSlot();
        int rawSelectedHotbarSlot = event.getView().getTopInventory().getSize()
                + 27 + selectedSlot;
        ItemStack replacement = event.getNewItems().get(rawSelectedHotbarSlot);
        if (isPearl(replacement)) {
            markSlotTransient(player, selectedSlot);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPearlUse(PlayerInteractEvent event) {
        Action action = event.getAction();
        if (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        if (!isPearl(event.getItem())) {
            return;
        }

        EquipmentSlot hand = event.getHand();
        if (hand == null) {
            return;
        }
        if (hand == EquipmentSlot.OFF_HAND && allowOffhand) {
            return;
        }
        if (hand != EquipmentSlot.HAND && hand != EquipmentSlot.OFF_HAND) {
            return;
        }

        Player player = event.getPlayer();
        long now = System.nanoTime();
        int selectedSlot = player.getInventory().getHeldItemSlot();
        HeldSlotState state = heldSlots.get(player.getUniqueId());

        if (state == null || state.slot() != selectedSlot) {
            // Unknown state is not treated as a transient selection.
            state = new HeldSlotState(selectedSlot, now - minimumHeldTimeNanos);
            heldSlots.put(player.getUniqueId(), state);
        }

        long heldForNanos = now - state.selectedAtNanos();
        PacketActivity packets = packetActivity.get(player.getUniqueId());

        boolean bukkitSlotChangedRecently =
                !ClickPearlMath.isSelectionStable(heldForNanos, minimumHeldTimeNanos);
        boolean packetSlotChangedRecently = packets != null
                && packets.lastRequestedSlot() == selectedSlot
                && ClickPearlMath.isRecent(
                        now,
                        packets.lastSlotChangeNanos(),
                        minimumHeldTimeNanos
                );
        boolean rapidPacketSlotSwap = packets != null
                && packets.rapidSwapUntilNanos() >= now;
        boolean recentInventoryPacketClick = packets != null
                && ClickPearlMath.isRecent(
                        now,
                        packets.lastInventoryClickNanos(),
                        inventoryClickWindowNanos
                );

        if (!bukkitSlotChangedRecently
                && !packetSlotChangedRecently
                && !rapidPacketSlotSwap
                && !recentInventoryPacketClick) {
            return;
        }

        event.setUseInteractedBlock(Event.Result.DENY);
        event.setUseItemInHand(Event.Result.DENY);
        event.setCancelled(true);

        double heldForMillis = Math.max(0.0, heldForNanos / 1_000_000.0);
        String reason = rapidPacketSlotSwap ? "rapid-packet-slot-swap"
                : recentInventoryPacketClick ? "inventory-click-packet"
                : packetSlotChangedRecently ? "packet-slot-change"
                : "bukkit-slot-change";
        long inventoryClickAgeMillis = packets == null || packets.lastInventoryClickNanos() <= 0L
                ? -1L : Math.max(0L, (now - packets.lastInventoryClickNanos()) / 1_000_000L);
        String details = "&7hand=&e" + hand.name()
                + " &7slot=&f" + selectedSlot
                + " &7heldMs=&e" + String.format(java.util.Locale.ROOT, "%.1f", heldForMillis)
                + " &7requiredMs=&f" + minimumHeldTimeMillis
                + " &7packetClickAgeMs=&e" + inventoryClickAgeMillis
                + " &7clickWindow=&f" + (packets == null ? -1 : packets.lastInventoryWindowId())
                + " &7clickSlot=&f" + (packets == null ? -1 : packets.lastInventorySlot())
                + " &7reason=&c" + reason;
        int violations = alerts.recordViolation(player, checkName, details);

        if (debug) {
            plugin.getLogger().info(
                    "[CWguard debug] " + player.getName()
                            + " check=" + checkName
                            + " vl=" + violations
                            + " hand=" + hand
                            + " slot=" + selectedSlot
                            + " heldMs=" + heldForMillis
                            + " requiredMs=" + minimumHeldTimeMillis
                            + " reason=" + reason
                            + " inventoryClickAgeMs=" + inventoryClickAgeMillis
            );
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        heldSlots.remove(playerId);
        packetActivity.remove(playerId);
    }

    public void clear() {
        heldSlots.clear();
        packetActivity.clear();
    }

    private void markSlotTransient(Player player, int slot) {
        heldSlots.put(player.getUniqueId(), new HeldSlotState(slot, System.nanoTime()));
    }

    private static boolean isPearl(ItemStack item) {
        return item != null && item.getType() == Material.ENDER_PEARL;
    }

    private record HeldSlotState(int slot, long selectedAtNanos) {
    }

    private record PacketActivity(
            int lastRequestedSlot,
            long lastSlotChangeNanos,
            long rapidSwapUntilNanos,
            long lastInventoryClickNanos,
            int lastInventoryWindowId,
            int lastInventorySlot
    ) {
    }
}
