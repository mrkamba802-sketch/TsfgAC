package dev.tsfgac.alerts;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Sends every violation count in order. If a player/check produces x1, x2,
 * x3 while the interval is active, each value is queued and later sent
 * separately. Callers that discard pending evidence can reconcile their
 * violation counter using the number returned by clearPending.
 *
 * All public methods are expected to be called on the server thread.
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
                ? "&bCWAC &8» &f{player} &7failed &b{check} &8(x{violations})"
                : format;
        this.sendToConsole = sendToConsole;
        this.cooldownNanos = (long) (Math.max(0.0, cooldownSeconds) * 1_000_000_000L);
    }

    public void alert(Player target, String checkName, int violations) {
        if (!enabled || !target.isOnline() || violations < 1) {
            return;
        }

        AlertKey key = new AlertKey(target.getUniqueId(), checkName);
        AlertState state = states.computeIfAbsent(key, ignored -> new AlertState());
        state.pendingViolations.addLast(violations);
        dispatchNext(target, checkName, state);
    }

    private void dispatchNext(Player target, String checkName, AlertState state) {
        if (state.pendingTask != null || state.pendingViolations.isEmpty()) {
            return;
        }

        if (!target.isOnline()) {
            state.pendingViolations.clear();
            return;
        }

        long remainingNanos = state.nextAllowedNanos - System.nanoTime();
        if (remainingNanos > 0L) {
            long delayTicks = Math.max(
                    1L,
                    (long) Math.ceil(remainingNanos / 50_000_000.0)
            );

            state.pendingTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                state.pendingTask = null;
                dispatchNext(target, checkName, state);
            }, delayTicks);
            return;
        }

        int nextViolation = state.pendingViolations.removeFirst();
        send(target, checkName, nextViolation);
        state.nextAllowedNanos = System.nanoTime() + cooldownNanos;

        if (!state.pendingViolations.isEmpty()) {
            dispatchNext(target, checkName, state);
        }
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

    /**
     * Drops queued alerts for one check when its evidence becomes legitimate.
     *
     * @return the number of queued violation counts discarded. The check can
     * subtract this value from its own VL so the next delivered alert remains
     * sequential (for example x1, x2, x3 rather than x1, x2, x4).
     */
    public int clearPending(Player target, String checkName) {
        AlertKey key = new AlertKey(target.getUniqueId(), checkName);
        AlertState state = states.remove(key);
        if (state == null) {
            return 0;
        }

        int discarded = state.pendingViolations.size();
        BukkitTask task = state.pendingTask;
        if (task != null) {
            task.cancel();
        }
        state.pendingViolations.clear();
        return discarded;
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
        private final ArrayDeque<Integer> pendingViolations = new ArrayDeque<>();
        private long nextAllowedNanos;
        private BukkitTask pendingTask;
    }
}
