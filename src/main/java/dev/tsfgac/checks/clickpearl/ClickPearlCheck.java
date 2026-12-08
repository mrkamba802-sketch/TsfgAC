package dev.tsfgac.checks.clickpearl;

import dev.tsfgac.alerts.AlertManager;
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

/**
 * Prevents ender pearls from being used through short-lived hotbar or
 * inventory swaps. The server cannot identify a client's keybind directly,
 * so the check enforces a stable main-hand selection before allowing use.
 */
public final class ClickPearlCheck implements Listener {

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final long minimumHeldTimeMillis;
    private final long minimumHeldTimeNanos;
    private final boolean allowOffhand;
    private final boolean debug;

    // Bukkit events are handled on the main server thread.
    private final Map<UUID, HeldSlotState> heldSlots = new HashMap<>();

    public ClickPearlCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "ClickPearl");
        this.minimumHeldTimeMillis = Math.max(
                0L, Math.min(1000L, config.getLong("minimum-held-time-ms", 75L))
        );
        this.minimumHeldTimeNanos = minimumHeldTimeMillis * 1_000_000L;
        this.allowOffhand = config.getBoolean("allow-offhand", true);
        ConfigurationSection debugSection = config.getConfigurationSection("debug");
        this.debug = debugSection != null && debugSection.getBoolean("enabled", false);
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
        if (ClickPearlMath.isSelectionStable(heldForNanos, minimumHeldTimeNanos)) {
            return;
        }

        event.setUseInteractedBlock(Event.Result.DENY);
        event.setUseItemInHand(Event.Result.DENY);
        event.setCancelled(true);

        double heldForMillis = Math.max(0.0, heldForNanos / 1_000_000.0);
        String details = "&7hand=&e" + hand.name()
                + " &7slot=&f" + selectedSlot
                + " &7heldMs=&e" + String.format(java.util.Locale.ROOT, "%.1f", heldForMillis)
                + " &7requiredMs=&f" + minimumHeldTimeMillis
                + " &7reason=&cquick-swap";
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
            );
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        heldSlots.remove(event.getPlayer().getUniqueId());
    }

    public void clear() {
        heldSlots.clear();
    }

    private void markSlotTransient(Player player, int slot) {
        heldSlots.put(player.getUniqueId(), new HeldSlotState(slot, System.nanoTime()));
    }

    private static boolean isPearl(ItemStack item) {
        return item != null && item.getType() == Material.ENDER_PEARL;
    }

    private record HeldSlotState(int slot, long selectedAtNanos) {
    }
}
