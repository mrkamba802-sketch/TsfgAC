package dev.tsfgac.alerts;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Broadcasts staff alerts and coalesces repeated detections.
 *
 * The cooldown is per player + check, so a noisy check does not suppress
 * unrelated alerts. Counts keep increasing while messages are throttled.
 */
public final class AlertManager {

    private final JavaPlugin plugin;
    private final boolean enabled;
    private final String permission;
    private final String format;
    private final boolean sendToConsole;
    private final long cooldownNanos;

    private final Map<AlertKey, AlertState> states = new HashMap<>();

    public AlertManager(
            JavaPlugin plugin,
            boolean enabled,
            String permission,
            String format,
            boolean sendToConsole,
            double cooldownSeconds
    ) {
        this.plugin = plugin;
        this.enabled = enabled;
        this.permission = permission == null ? "" : permission.trim();
        this.format = format == null || format.isBlank()
                ? "&bCWAC &8» &f{player} &7—> &c{check} &8(x{violations})"
                : format;
        this.sendToConsole = sendToConsole;
        this.cooldownNanos = (long) (Math.max(0.0, cooldownSeconds) * 1_000_000_000L);
    }

    public void alert(Player target, String checkName, int violations) {
        if (!enabled || !target.isOnline()) {
            return;
        }

        AlertKey key = new AlertKey(target.getUniqueId(), checkName);
        AlertState state = states.computeIfAbsent(key, ignored -> new AlertState());
        long now = System.nanoTime();

        if (cooldownNanos == 0L || state.lastSentNanos == 0L
                || now - state.lastSentNanos >= cooldownNanos) {
            send(target, checkName, violations);
            state.lastSentNanos = now;
            state.pendingViolations = 0;
            return;
        }

        state.pendingViolations = Math.max(state.pendingViolations, violations);

        if (state.pendingTask != null) {
            return;
        }

        long remainingNanos = cooldownNanos - (now - state.lastSentNanos);
        long delayTicks = Math.max(
                1L,
                (long) Math.ceil(remainingNanos / 50_000_000.0)
        );

        state.pendingTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            state.pendingTask = null;

            if (state.pendingViolations <= 0 || !target.isOnline()) {
                state.pendingViolations = 0;
                return;
            }

            int latestViolations = state.pendingViolations;
            state.pendingViolations = 0;
            send(target, checkName, latestViolations);
            state.lastSentNanos = System.nanoTime();
        }, delayTicks);
    }

    private void send(Player target, String checkName, int violations) {
        String message = format
                .replace("{player}", target.getName())
                .replace("{check}", checkName)
                .replace("{violations}", Integer.toString(violations));

        message = ChatColor.translateAlternateColorCodes('&', message);

        for (Player viewer : Bukkit.getOnlinePlayers()) {
            if (permission.isEmpty() || viewer.hasPermission(permission)) {
                viewer.sendMessage(message);
            }
        }

        if (sendToConsole) {
            String plain = ChatColor.stripColor(message);
            Bukkit.getConsoleSender().sendMessage(plain == null ? message : plain);
        }
    }

    public void remove(UUID playerId) {
        states.entrySet().removeIf(entry -> {
            if (!entry.getKey().playerId().equals(playerId)) {
                return false;
            }

            BukkitTask task = entry.getValue().pendingTask;
            if (task != null) {
                task.cancel();
            }
            return true;
        });
    }

    public void clear() {
        for (AlertState state : states.values()) {
            if (state.pendingTask != null) {
                state.pendingTask.cancel();
            }
        }
        states.clear();
    }

    private record AlertKey(UUID playerId, String checkName) {}

    private static final class AlertState {
        private long lastSentNanos;
        private int pendingViolations;
        private BukkitTask pendingTask;
    }
}
