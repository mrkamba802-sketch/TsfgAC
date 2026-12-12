package dev.cwguard.hologram;

import dev.cwguard.alerts.AlertManager;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Dependency-free violation holograms built with Bukkit's native ArmorStand API. */
public final class ViolationHologramManager implements Listener {
    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final boolean enabled;
    private final String permission;
    private final String format;
    private final long updateIntervalTicks;
    private final Map<UUID, HologramEntry> entries = new HashMap<>();
    private BukkitTask task;

    public ViolationHologramManager(JavaPlugin plugin, AlertManager alerts,
                                    ConfigurationSection config) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.enabled = config.getBoolean("enabled", true);
        String configuredPermission = config.getString("permission", "cwguard.holo");
        this.permission = configuredPermission == null ? "" : configuredPermission.trim();
        String configuredFormat = config.getString(
                "format", "&c{check} &8| &fVL: {violations}");
        this.format = configuredFormat == null || configuredFormat.isBlank()
                ? "&c{check} &8| &fVL: {violations}" : configuredFormat;
        this.updateIntervalTicks = Math.max(1L,
                Math.min(200L, config.getLong("update-interval-ticks", 10L)));
    }

    public void start() {
        if (!enabled || task != null) {
            return;
        }
        task = Bukkit.getScheduler().runTaskTimer(
                plugin, this::refresh, updateIntervalTicks, updateIntervalTicks);
        refresh();
    }

    private void refresh() {
        if (!enabled) {
            return;
        }
        Set<UUID> onlinePlayers = new HashSet<>();
        for (Player target : Bukkit.getOnlinePlayers()) {
            UUID targetId = target.getUniqueId();
            onlinePlayers.add(targetId);
            List<AlertManager.ViolationSummary> levels = alerts.getViolationLevels(target);
            if (levels.isEmpty()) {
                remove(targetId);
                continue;
            }

            AlertManager.ViolationSummary top = levels.get(0);
            HologramEntry entry = entries.get(targetId);
            if (entry == null || !entry.stand.isValid()) {
                remove(targetId);
                entry = spawn(target);
                entries.put(targetId, entry);
            }

            String name = ChatColor.translateAlternateColorCodes('&',
                    format.replace("{check}", top.checkName())
                            .replace("{violations}", Integer.toString(top.violations())));
            if (!name.equals(entry.lastName)) {
                entry.stand.setCustomName(name);
                entry.lastName = name;
            }

            Location at = target.getLocation();
            Location hologramAt = new Location(target.getWorld(), at.getX(),
                    target.getBoundingBox().getMaxY() + 0.30, at.getZ(), at.getYaw(), 0.0f);
            if (!entry.stand.getWorld().equals(target.getWorld())
                    || entry.stand.getLocation().distanceSquared(hologramAt) > 0.0025) {
                entry.stand.teleport(hologramAt);
            }
            updateViewerVisibility(entry);
        }

        for (UUID targetId : new ArrayList<>(entries.keySet())) {
            if (!onlinePlayers.contains(targetId)) {
                remove(targetId);
            }
        }
    }

    private HologramEntry spawn(Player target) {
        Location at = target.getLocation();
        Location location = new Location(target.getWorld(), at.getX(),
                target.getBoundingBox().getMaxY() + 0.30, at.getZ(), at.getYaw(), 0.0f);
        ArmorStand stand = target.getWorld().spawn(location, ArmorStand.class);
        stand.setInvisible(true);
        stand.setMarker(true);
        stand.setGravity(false);
        stand.setInvulnerable(true);
        stand.setSilent(true);
        stand.setPersistent(false);
        stand.setCollidable(false);
        stand.setCanPickupItems(false);
        stand.setArms(false);
        stand.setBasePlate(false);
        stand.setSmall(true);
        stand.setCustomNameVisible(true);
        HologramEntry entry = new HologramEntry(stand);
        updateViewerVisibility(entry);
        return entry;
    }

    private void updateViewerVisibility(HologramEntry entry) {
        for (Player viewer : Bukkit.getOnlinePlayers()) {
            UUID viewerId = viewer.getUniqueId();
            boolean allowed = permission.isEmpty() || viewer.hasPermission(permission);
            if (allowed) {
                if (entry.hiddenFrom.remove(viewerId)) {
                    viewer.showEntity(plugin, entry.stand);
                }
            } else if (entry.hiddenFrom.add(viewerId)) {
                viewer.hideEntity(plugin, entry.stand);
            }
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (enabled) {
            Bukkit.getScheduler().runTask(plugin, this::refresh);
        }
    }

    private void remove(UUID playerId) {
        HologramEntry entry = entries.remove(playerId);
        if (entry != null && entry.stand.isValid()) {
            entry.stand.remove();
        }
    }

    public void clear() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        for (HologramEntry entry : entries.values()) {
            if (entry.stand.isValid()) {
                entry.stand.remove();
            }
        }
        entries.clear();
    }

    private static final class HologramEntry {
        private final ArmorStand stand;
        private final Set<UUID> hiddenFrom = new HashSet<>();
        private String lastName = "";

        private HologramEntry(ArmorStand stand) {
            this.stand = stand;
        }
    }
}
