package dev.cwguard.checks.offhandswap;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientClickWindow;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientHeldItemChange;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerDigging;
import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.PacketCheck;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PacketEvents-based OffhandSwap timing heuristic.
 *
 * Packet timestamps are captured on the connection thread. Bukkit events are
 * used to confirm that the packet sequence actually produced an offhand swap.
 * All item types are evaluated; one quick manual swap never flags a player.
 */
public final class OffhandSwapCheck implements PacketCheck, Listener {
    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final String checkName;
    private final double fastDelayMillis;
    private final double stableSpreadMillis;
    private final long maximumCorrelationNanos;
    private final long packetEventMatchNanos;
    private final long evidenceWindowNanos;
    private final long alertCooldownNanos;
    private final int requiredSamples;

    private final Map<UUID, PlayerState> players = new ConcurrentHashMap<>();
    private volatile boolean active = true;

    public OffhandSwapCheck(
            JavaPlugin plugin,
            ConfigurationSection config,
            AlertManager alerts
    ) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.checkName = config.getString("check-name", "OffhandSwap");
        this.fastDelayMillis = bounded(config, "fast-delay-ms", 80.0, 20.0, 250.0);
        this.stableSpreadMillis = bounded(
                config, "stable-max-spread-ms", 3.0, 0.5, 20.0);
        this.requiredSamples = clamp(config.getInt("required-pattern-samples", 3), 3, 6);
        this.maximumCorrelationNanos = millis(
                config, "maximum-correlation-ms", 1500L);
        this.packetEventMatchNanos = millis(
                config, "packet-event-match-ms", 750L);
        this.evidenceWindowNanos = millis(
                config, "evidence-window-ms", 20_000L);
        this.alertCooldownNanos = millis(
                config, "alert-cooldown-ms", 6000L);
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!active) {
            return;
        }

        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        long now = System.nanoTime();
        PlayerState state = players.computeIfAbsent(playerId,
                ignored -> new PlayerState(requiredSamples, fastDelayMillis,
                        stableSpreadMillis, maximumCorrelationNanos, evidenceWindowNanos));

        if (event.getPacketType() == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            WrapperPlayClientHeldItemChange held =
                    new WrapperPlayClientHeldItemChange(event);
            synchronized (state) {
                state.lastHeldChangeNanos = now;
                state.lastHeldSlot = held.getSlot();
            }
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.PLAYER_DIGGING) {
            WrapperPlayClientPlayerDigging digging =
                    new WrapperPlayClientPlayerDigging(event);
            if (digging.getAction() != null
                    && "SWAP_ITEM_WITH_OFFHAND".equals(digging.getAction().name())) {
                PacketSignal signal = new PacketSignal(
                        SignalType.OFFHAND_KEY, now,
                        "PLAYER_DIGGING/SWAP_ITEM_WITH_OFFHAND", -1, -1, false
                );
                processPacketSwap(playerId, state, signal, "UNKNOWN", event);
            }
            return;
        }

        if (event.getPacketType() == PacketType.Play.Client.CLICK_WINDOW) {
            WrapperPlayClientClickWindow click =
                    new WrapperPlayClientClickWindow(event);
            boolean heldRecently = state.lastHeldChangeNanos > 0L
                    && now >= state.lastHeldChangeNanos
                    && now - state.lastHeldChangeNanos <= 300_000_000L;
            String description = "CLICK_WINDOW"
                    + (heldRecently
                    ? "+HELD_ITEM_CHANGE(slot=" + state.lastHeldSlot + ")"
                    : "")
                    + "(window=" + click.getWindowId()
                    + ",slot=" + click.getSlot()
                    + ",button=" + click.getButton()
                    + ",type=" + click.getWindowClickType().name() + ")";
            PacketSignal signal = new PacketSignal(
                    SignalType.WINDOW_CLICK, now, description,
                    click.getWindowId(), click.getSlot(), false
            );

            // The offhand key used while hovering an inventory item is encoded
            // as a SWAP click with button 40. Inventory/HUD mods can also send
            // a direct offhand-slot click or changed-slot map.
            if (isOffhandSwapPacket(click)) {
                processPacketSwap(playerId, state, signal,
                        describePacketItem(click), event);
            } else {
                synchronized (state) {
                    state.addSignal(signal);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)
                || !Double.isFinite(event.getDamage())
                || event.getDamage() <= 0.0
                || !isEligible(player)) {
            return;
        }

        PlayerState state = stateFor(player);
        synchronized (state) {
            state.tracker.markTrigger(System.nanoTime(), "HEALTH_DROP");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTotemPop(EntityResurrectEvent event) {
        if (!(event.getEntity() instanceof Player player) || !isEligible(player)) {
            return;
        }

        PlayerState state = stateFor(player);
        synchronized (state) {
            state.tracker.markTrigger(System.nanoTime(), "TOTEM_POP");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSwapHands(PlayerSwapHandItemsEvent event) {
        Player player = event.getPlayer();
        PlayerState state = players.get(player.getUniqueId());
        if (state == null || !isEligible(player)) {
            return;
        }

        PacketSignal signal;
        synchronized (state) {
            signal = state.consumeSignal(SignalType.OFFHAND_KEY,
                    System.nanoTime(), packetEventMatchNanos);
        }
        if (signal == null || signal.preprocessed()) {
            return;
        }

        ItemStack newOffhand = event.getOffHandItem();
        String itemType = newOffhand == null
                ? "AIR" : newOffhand.getType().name();
        if (confirmSwap(player, state, signal, itemType)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || !isEligible(player)) {
            return;
        }

        boolean offhandAction = event.getClick() == ClickType.SWAP_OFFHAND
                || event.getHotbarButton() == 40
                || (event.getClickedInventory() instanceof PlayerInventory
                && event.getSlot() == 40)
                || event.getRawSlot() == 45
                || isOffhandRawSlot(event.getView(), event.getRawSlot());
        if (!offhandAction) {
            return;
        }

        PlayerState state = players.get(player.getUniqueId());
        if (state == null) {
            return;
        }

        PacketSignal signal;
        synchronized (state) {
            signal = state.consumeSignal(SignalType.WINDOW_CLICK,
                    System.nanoTime(), packetEventMatchNanos);
        }
        if (signal == null || signal.preprocessed()) {
            return;
        }

        String itemType = describeClickedItem(event);
        if (confirmSwap(player, state, signal, itemType)) {
            event.setCancelled(true);
        }
    }

    /**
     * Dragging an item from an inventory directly into the offhand slot does
     * not necessarily produce a PlayerSwapHandItemsEvent or a SWAP_OFFHAND
     * click. InventoryDragEvent is therefore handled as its own confirmed path.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || !isEligible(player)) {
            return;
        }

        boolean touchesOffhand = event.getRawSlots().stream()
                .anyMatch(rawSlot -> isOffhandRawSlot(event.getView(), rawSlot));
        if (!touchesOffhand) {
            return;
        }

        PlayerState state = players.get(player.getUniqueId());
        if (state == null) {
            return;
        }

        PacketSignal signal;
        synchronized (state) {
            signal = state.consumeSignal(SignalType.WINDOW_CLICK,
                    System.nanoTime(), packetEventMatchNanos);
        }
        if (signal == null || signal.preprocessed()) {
            return;
        }

        String itemType = describeDraggedItem(event);
        if (confirmSwap(player, state, signal, itemType)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTeleport(PlayerTeleportEvent event) {
        reset(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        reset(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        players.remove(event.getPlayer().getUniqueId());
    }

    public void clear() {
        active = false;
        players.clear();
    }

    private boolean confirmSwap(
            Player player,
            PlayerState state,
            PacketSignal signal,
            String itemType
    ) {
        long now = System.nanoTime();
        OffhandSwapTimingTracker.Outcome outcome;
        boolean shouldAlert = false;
        synchronized (state) {
            outcome = state.tracker.recordSwap(
                    signal.timestampNanos(), itemType, signal.description());
            if (!outcome.suspicious()) {
                return false;
            }

            // Cancellation is not tied to alert cooldown: every confirmed
            // suspicious operation is blocked, even while alerts are throttled.
            if (state.lastAlertNanos == 0L
                    || now - state.lastAlertNanos >= alertCooldownNanos) {
                state.lastAlertNanos = now;
                shouldAlert = true;
            }
        }

        if (shouldAlert) {
            alerts.recordViolation(player, checkName, formatEvidence(outcome, signal));
        }
        return true;
    }

    /**
     * Packet-level detection and cancellation for inventory/HUD swaps. The
     * alert call is scheduled onto the Bukkit thread; packet parsing and
     * cancellation stay on the PacketEvents connection thread.
     */
    private void processPacketSwap(
            UUID playerId,
            PlayerState state,
            PacketSignal signal,
            String itemType,
            PacketReceiveEvent event
    ) {
        long now = System.nanoTime();
        OffhandSwapTimingTracker.Outcome outcome;
        boolean preprocessed;
        boolean shouldAlert = false;
        synchronized (state) {
            outcome = state.tracker.recordSwap(
                    signal.timestampNanos(), itemType, signal.description());
            preprocessed = outcome.correlated();

            if (outcome.suspicious()) {
                event.setCancelled(true);
                if (state.lastAlertNanos == 0L
                        || now - state.lastAlertNanos >= alertCooldownNanos) {
                    state.lastAlertNanos = now;
                    shouldAlert = true;
                }
            }

            if (!outcome.suspicious()) {
                state.addSignal(new PacketSignal(
                        signal.type(), signal.timestampNanos(), signal.description(),
                        signal.windowId(), signal.slot(), preprocessed
                ));
            }
        }

        if (shouldAlert) {
            String evidence = formatEvidence(outcome, signal);
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                Player player = plugin.getServer().getPlayer(playerId);
                if (player != null && player.isOnline()) {
                    alerts.recordViolation(player, checkName, evidence);
                }
            });
        }
    }

    private static String formatEvidence(
            OffhandSwapTimingTracker.Outcome outcome,
            PacketSignal signal
    ) {
        String delays = String.join(", ", outcome.samples());
        return "pattern=" + outcome.pattern()
                + " &7| trigger=" + outcome.triggerReason()
                + " &7| last-delay="
                + String.format(java.util.Locale.ROOT, "%.1f", outcome.delayMillis())
                + "ms &7| samples=[" + delays + "]"
                + " &7| source=" + signal.description();
    }

    private PlayerState stateFor(Player player) {
        return players.computeIfAbsent(player.getUniqueId(),
                ignored -> new PlayerState(requiredSamples, fastDelayMillis,
                        stableSpreadMillis, maximumCorrelationNanos, evidenceWindowNanos));
    }

    private boolean isEligible(Player player) {
        GameMode mode = player.getGameMode();
        return player.isOnline()
                && !player.isDead()
                && mode != GameMode.CREATIVE
                && mode != GameMode.SPECTATOR;
    }

    private void reset(Player player) {
        PlayerState state = players.get(player.getUniqueId());
        if (state != null) {
            synchronized (state) {
                state.clear();
            }
        }
    }

    private static String describeClickedItem(InventoryClickEvent event) {
        ItemStack cursor = event.getCursor();
        if (cursor != null && !cursor.getType().isAir()) {
            return cursor.getType().name();
        }
        ItemStack current = event.getCurrentItem();
        if (current != null && !current.getType().isAir()) {
            return current.getType().name();
        }
        return Material.AIR.name();
    }

    private static boolean isOffhandSwapPacket(WrapperPlayClientClickWindow click) {
        boolean offhandKeySwap = click.getButton() == 40
                && "SWAP".equals(click.getWindowClickType().name());
        boolean directPlayerInventorySlot = click.getWindowId() == 0
                && click.getSlot() == 45;
        boolean changedOffhandSlot = click.getWindowId() == 0
                && click.getSlots().map(slots -> slots.containsKey(45)).orElse(false);
        return offhandKeySwap || directPlayerInventorySlot || changedOffhandSlot;
    }

    private static String describePacketItem(WrapperPlayClientClickWindow click) {
        Map<Integer, ItemStack> changed = click.getSlots().orElse(Map.of());
        ItemStack offhand = changed.get(45);
        if (offhand != null && !offhand.getType().isAir()) {
            return offhand.getType().name();
        }
        for (ItemStack item : changed.values()) {
            if (item != null && !item.getType().isAir()) {
                return item.getType().name();
            }
        }
        ItemStack carried = click.getCarriedItemStack();
        if (carried != null && !carried.getType().isAir()) {
            return carried.getType().name();
        }
        return "UNKNOWN";
    }

    private static String describeDraggedItem(InventoryDragEvent event) {
        for (Map.Entry<Integer, ItemStack> entry : event.getNewItems().entrySet()) {
            if (!isOffhandRawSlot(event.getView(), entry.getKey())) {
                continue;
            }
            ItemStack item = entry.getValue();
            return item == null || item.getType().isAir()
                    ? Material.AIR.name() : item.getType().name();
        }
        return Material.AIR.name();
    }

    private static boolean isOffhandRawSlot(
            org.bukkit.inventory.InventoryView view,
            int rawSlot
    ) {
        if (rawSlot < 0) {
            return false;
        }
        return rawSlot == 45
                || (view.getInventory(rawSlot) instanceof PlayerInventory
                && view.convertSlot(rawSlot) == 40);
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static double bounded(
            ConfigurationSection config,
            String path,
            double fallback,
            double minimum,
            double maximum
    ) {
        double value = config.getDouble(path, fallback);
        return Double.isFinite(value)
                ? Math.max(minimum, Math.min(maximum, value))
                : fallback;
    }

    private static long millis(ConfigurationSection config, String path, long fallback) {
        return Math.max(0L, config.getLong(path, fallback)) * 1_000_000L;
    }

    private enum SignalType {
        OFFHAND_KEY,
        WINDOW_CLICK
    }

    private static final class PlayerState {
        private final OffhandSwapTimingTracker tracker;
        private final Deque<PacketSignal> signals = new ArrayDeque<>();
        private long lastHeldChangeNanos;
        private int lastHeldSlot = -1;
        private long lastAlertNanos;

        private PlayerState(
                int requiredSamples,
                double fastDelayMillis,
                double stableSpreadMillis,
                long maximumCorrelationNanos,
                long evidenceWindowNanos
        ) {
            this.tracker = new OffhandSwapTimingTracker(
                    requiredSamples,
                    fastDelayMillis,
                    stableSpreadMillis,
                    maximumCorrelationNanos,
                    evidenceWindowNanos
            );
        }

        private void addSignal(PacketSignal signal) {
            signals.addLast(signal);
            while (signals.size() > 24) {
                signals.removeFirst();
            }
        }

        private PacketSignal consumeSignal(
                SignalType type,
                long nowNanos,
                long maximumAgeNanos
        ) {
            PacketSignal match = null;
            var iterator = signals.descendingIterator();
            while (iterator.hasNext()) {
                PacketSignal signal = iterator.next();
                long age = nowNanos - signal.timestampNanos();
                if (age < 0L || age > maximumAgeNanos) {
                    continue;
                }
                if (signal.type() == type) {
                    match = signal;
                    iterator.remove();
                    break;
                }
            }
            return match;
        }

        private void clear() {
            tracker.clear();
            signals.clear();
            lastHeldChangeNanos = 0L;
            lastHeldSlot = -1;
        }
    }

    private record PacketSignal(
            SignalType type,
            long timestampNanos,
            String description,
            int windowId,
            int slot,
            boolean preprocessed
    ) {
    }
}
