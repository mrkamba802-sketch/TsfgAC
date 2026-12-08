package dev.cwguard.menu;

import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.aimai.AimAiCheck;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Statistic;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Read-only staff menu with player, Aim AI and violation information. */
public final class ViolationInfoMenu implements Listener {
    private final AlertManager alerts;
    private final Map<UUID, Long> sessionStartedAt = new HashMap<>();

    public ViolationInfoMenu(JavaPlugin plugin, AlertManager alerts) {
        this.alerts = alerts;
        long now = System.currentTimeMillis();
        for (Player player : Bukkit.getOnlinePlayers()) {
            sessionStartedAt.put(player.getUniqueId(), now);
        }
    }

    public void open(Player viewer, Player target, AimAiCheck aimAiCheck) {
        MenuHolder holder = new MenuHolder();
        Inventory inventory = Bukkit.createInventory(
                holder, 27, "§8CWguard §7| §f" + target.getName());
        holder.inventory = inventory;

        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta skull = (SkullMeta) head.getItemMeta();
        if (skull != null) {
            skull.setOwningPlayer(target);
            skull.setDisplayName("§b" + target.getName());
            skull.setLore(List.of(
                    "§7Мир: §f" + target.getWorld().getName(),
                    "§7Координаты: §f" + target.getLocation().getBlockX()
                            + ", " + target.getLocation().getBlockY()
                            + ", " + target.getLocation().getBlockZ(),
                    "§7Режим: §f" + target.getGameMode().name()
            ));
            head.setItemMeta(skull);
        }
        inventory.setItem(4, head);

        AimAiCheck.PlayerAiInfo ai = aimAiCheck == null
                ? null : aimAiCheck.getPlayerAiInfo(target.getUniqueId());
        int suspicion = ai == null ? 0 : ai.averageScore();
        List<String> aiLore = new ArrayList<>();
        aiLore.add("§7Оценка подозрительности: " + scoreColor(suspicion) + suspicion + "%");
        aiLore.add("§7Последняя оценка: §f"
                + (ai == null || ai.lastEvaluatedAtMillis() == 0L
                ? "нет данных" : elapsedSince(ai.lastEvaluatedAtMillis())));
        aiLore.add("§7Уровень обнаружения: §f" + (ai == null ? 0 : ai.detectionLevel()));
        aiLore.add("§7Образцы в окне доказательств: §f" + (ai == null ? 0 : ai.evidenceCount()));
        aiLore.add("§7Модель: " + (ai != null && ai.modelReady() ? "§aготова" : "§cне готова"));
        if (ai != null && ai.lastDetectedAtMillis() > 0L) {
            aiLore.add("§7Последнее подтверждение: §f"
                    + elapsedSince(ai.lastDetectedAtMillis()));
        }
        inventory.setItem(10, makeItem(Material.BOOK, "§bAim AI", aiLore));

        long joinedAt = sessionStartedAt.getOrDefault(
                target.getUniqueId(), System.currentTimeMillis());
        long sessionSeconds = Math.max(0L,
                (System.currentTimeMillis() - joinedAt) / 1000L);
        long totalPlaySeconds = Math.max(0L,
                target.getStatistic(Statistic.PLAY_ONE_MINUTE) / 20L);
        inventory.setItem(12, makeItem(Material.CLOCK, "§eВремя в игре", List.of(
                "§7Текущая сессия: §f" + formatDuration(sessionSeconds),
                "§7Общее время: §f" + formatDuration(totalPlaySeconds)
        )));

        long blockedMillis = ai == null ? 0L : ai.attackBlockRemainingMillis();
        inventory.setItem(14, makeItem(Material.IRON_SWORD,
                blockedMillis > 0L ? "§cБлокировка ударов активна" : "§aБлокировка ударов неактивна",
                List.of(
                        "§7Осталось: §f" + blockedMillis + " мс",
                        "§8Отменяется только урон от ближней атаки"
                )));

        List<String> violationLore = new ArrayList<>();
        List<AlertManager.ViolationSummary> levels = alerts.getViolationLevels(target);
        if (levels.isEmpty()) {
            violationLore.add("§7Подтверждённых VL пока нет.");
        } else {
            for (int i = 0; i < Math.min(8, levels.size()); i++) {
                AlertManager.ViolationSummary level = levels.get(i);
                violationLore.add("§c" + level.checkName()
                        + " §8» §f" + level.violations());
            }
            if (levels.size() > 8) {
                violationLore.add("§8и ещё " + (levels.size() - 8) + " проверок");
            }
        }
        inventory.setItem(16, makeItem(Material.PAPER, "§cУровни нарушений (VL)", violationLore));

        inventory.setItem(22, makeItem(Material.MAP, "§7Информация", List.of(
                "§7Ник: §f" + target.getName(),
                "§7Ping: §f" + target.getPing() + " ms",
                "§7Мир: §f" + target.getWorld().getName(),
                "§8Процент Aim AI — оценка модели, не доказанная вероятность."
        )));
        viewer.openInventory(inventory);
    }

    private ItemStack makeItem(Material material, String displayName, List<String> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(displayName);
            meta.setLore(lore);
            item.setItemMeta(meta);
        }
        return item;
    }

    private String scoreColor(int percent) {
        if (percent <= 40) return "§a";
        if (percent >= 85) return "§c";
        return "§e";
    }

    private String elapsedSince(long timestampMillis) {
        long seconds = Math.max(0L, (System.currentTimeMillis() - timestampMillis) / 1000L);
        return formatDuration(seconds) + " назад";
    }

    private String formatDuration(long seconds) {
        long days = seconds / 86_400L;
        long hours = (seconds % 86_400L) / 3_600L;
        long minutes = (seconds % 3_600L) / 60L;
        long remainingSeconds = seconds % 60L;
        if (days > 0L) return String.format(Locale.ROOT, "%dд %dч %dм", days, hours, minutes);
        if (hours > 0L) return String.format(Locale.ROOT, "%dч %dм", hours, minutes);
        if (minutes > 0L) return String.format(Locale.ROOT, "%dм %dс", minutes, remainingSeconds);
        return remainingSeconds + "с";
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        sessionStartedAt.put(event.getPlayer().getUniqueId(), System.currentTimeMillis());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        sessionStartedAt.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof MenuHolder) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof MenuHolder) {
            event.setCancelled(true);
        }
    }

    public void clear() {
        sessionStartedAt.clear();
    }

    private static final class MenuHolder implements InventoryHolder {
        private Inventory inventory;
        @Override public Inventory getInventory() { return inventory; }
    }
}
