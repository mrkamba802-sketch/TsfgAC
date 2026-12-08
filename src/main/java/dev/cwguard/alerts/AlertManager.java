package dev.cwguard.alerts;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Central violation-level and alert queue manager.
 *
 * A check's VL is increased on every confirmed violation. After 40 seconds
 * without another violation it decays by one, repeating every 40 seconds
 * until it reaches zero.
 *
 * All public methods are expected to be called on the server thread.
 */
public final class AlertManager implements Listener {

    private static final long VIOLATION_DECAY_TICKS = 20L * 40L;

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
                ? "&8[&bCWguard&8] &f{player} &7→ &c{check} &8| &7{details} &8| &7VL: &f{violations}"
                : format;
        this.sendToConsole = sendToConsole;
        this.cooldownNanos = (long) (Math.max(0.0, cooldownSeconds) * 1_000_000_000L);
    }

    /**
     * Adds one violation to this player's VL for the named check, resets its
     * decay timer, queues the resulting count and returns the current VL.
     */
    public int recordViolation(Player target, String checkName) {
        return recordViolation(target, checkName, "");
    }

    /**
     * Adds one violation and queues its diagnostic details with that exact VL.
     * Details may contain legacy ampersand colour codes.
     */
    public int recordViolation(Player target, String checkName, String details) {
        if (target == null || !target.isOnline()) {
            return 0;
        }

        AlertKey key = new AlertKey(target.getUniqueId(), checkName);
        AlertState state = states.computeIfAbsent(key, ignored -> new AlertState());
        if (state.violations < Integer.MAX_VALUE) {
            state.violations++;
        }
        scheduleDecay(key, state);

        if (enabled) {
            state.pendingViolations.addLast(new PendingAlert(
                    state.violations, details == null ? "" : details
            ));
            dispatchNext(target, checkName, state);
        }
        return state.violations;
    }

    /**
     * Compatibility method for callers that already supply a VL value.
     * New checks should use recordViolation so all counters stay in sync.
     */
    @Deprecated
    public void alert(Player target, String checkName, int violations) {
        if (!enabled || target == null || !target.isOnline() || violations < 1) {
            return;
        }

        AlertKey key = new AlertKey(target.getUniqueId(), checkName);
        AlertState state = states.computeIfAbsent(key, ignored -> new AlertState());
        state.violations = Math.max(state.violations, violations);
        scheduleDecay(key, state);
        state.pendingViolations.addLast(new PendingAlert(violations, ""));
        dispatchNext(target, checkName, state);
    }

    public int recordViolationSilently(Player target, String checkName) {
        if (target == null || !target.isOnline() || checkName == null || checkName.isBlank()) {
            return 0;
        }
        AlertKey key = new AlertKey(target.getUniqueId(), checkName);
        AlertState state = states.computeIfAbsent(key, ignored -> new AlertState());
        if (state.violations < Integer.MAX_VALUE) {
            state.violations++;
        }
        scheduleDecay(key, state);
        return state.violations;
    }

    public java.util.List<ViolationSummary> getViolationLevels(Player target) {
        if (target == null) {
            return java.util.List.of();
        }
        java.util.List<ViolationSummary> result = new java.util.ArrayList<>();
        UUID playerId = target.getUniqueId();
        for (Map.Entry<AlertKey, AlertState> entry : states.entrySet()) {
            if (entry.getKey().playerId().equals(playerId) && entry.getValue().violations > 0) {
                result.add(new ViolationSummary(
                        entry.getKey().checkName(), entry.getValue().violations));
            }
        }
        result.sort(java.util.Comparator.comparingInt(ViolationSummary::violations).reversed()
                .thenComparing(ViolationSummary::checkName, String.CASE_INSENSITIVE_ORDER));
        return java.util.List.copyOf(result);
    }

    public record ViolationSummary(String checkName, int violations) {
    }

    public int getViolationLevel(Player target, String checkName) {
        if (target == null) {
            return 0;
        }
        AlertState state = states.get(new AlertKey(target.getUniqueId(), checkName));
        return state == null ? 0 : state.violations;
    }

    /**
     * Rolls back pending NoSlow alerts when its suspicious movement evidence
     * is invalidated. This does not reset the 40-second inactivity timer.
     */
    public int reduceViolationLevel(Player target, String checkName, int amount) {
        if (target == null || amount <= 0) {
            return getViolationLevel(target, checkName);
        }

        AlertKey key = new AlertKey(target.getUniqueId(), checkName);
        AlertState state = states.get(key);
        if (state == null) {
            return 0;
        }

        state.violations = Math.max(0, state.violations - amount);
        if (state.violations == 0 && state.decayTask != null) {
            state.decayTask.cancel();
            state.decayTask = null;
        }
        cleanupIfIdle(key, state);
        return state.violations;
    }

    private void scheduleDecay(AlertKey key, AlertState state) {
        if (state.decayTask != null) {
            state.decayTask.cancel();
            state.decayTask = null;
        }
        if (state.violations <= 0) {
            return;
        }

        state.decayTask = Bukkit.getScheduler().runTaskLater(
                plugin,
                () -> decayOneLevel(key, state),
                VIOLATION_DECAY_TICKS
        );
    }

    private void decayOneLevel(AlertKey key, AlertState state) {
        if (states.get(key) != state) {
            return;
        }

        state.decayTask = null;
        if (state.violations > 0) {
            state.violations--;
        }

        if (state.violations > 0) {
            // Keep reducing by one every 40 seconds while the check stays quiet.
            scheduleDecay(key, state);
        } else {
            cleanupIfIdle(key, state);
        }
    }

    private void cleanupIfIdle(AlertKey key, AlertState state) {
        if (state.violations == 0
                && state.pendingViolations.isEmpty()
                && state.pendingTask == null
                && state.decayTask == null) {
            states.remove(key, state);
        }
    }

    private void dispatchNext(Player target, String checkName, AlertState state) {
        if (state.pendingTask != null || state.pendingViolations.isEmpty()) {
            return;
        }

        if (!target.isOnline()) {
            state.pendingViolations.clear();
            cleanupIfIdle(new AlertKey(target.getUniqueId(), checkName), state);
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

        PendingAlert nextAlert = state.pendingViolations.removeFirst();
        send(target, checkName, nextAlert.violations(), nextAlert.details());
        state.nextAllowedNanos = System.nanoTime() + cooldownNanos;

        if (!state.pendingViolations.isEmpty()) {
            dispatchNext(target, checkName, state);
        } else {
            cleanupIfIdle(new AlertKey(target.getUniqueId(), checkName), state);
        }
    }

    private void send(Player target, String checkName, int violations, String details) {
        String message = format
                .replace("{player}", target.getName())
                .replace("{check}", checkName)
                .replace("{details}", details == null ? "" : details)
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
     * Drops queued alerts for one check without changing its accumulated VL.
     *
     * @return the number of queued violation counts discarded.
     */
    public int clearPending(Player target, String checkName) {
        if (target == null) {
            return 0;
        }

        AlertKey key = new AlertKey(target.getUniqueId(), checkName);
        AlertState state = states.get(key);
        if (state == null) {
            return 0;
        }

        int discarded = state.pendingViolations.size();
        state.pendingViolations.clear();

        BukkitTask task = state.pendingTask;
        if (task != null) {
            task.cancel();
            state.pendingTask = null;
        }

        cleanupIfIdle(key, state);
        return discarded;
    }

    public void remove(UUID playerId) {
        states.entrySet().removeIf(entry -> {
            if (!entry.getKey().playerId().equals(playerId)) {
                return false;
            }
            cancelTasks(entry.getValue());
            return true;
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        remove(event.getPlayer().getUniqueId());
    }

    public void clear() {
        for (AlertState state : states.values()) {
            cancelTasks(state);
        }
        states.clear();
    }

    private void cancelTasks(AlertState state) {
        if (state.pendingTask != null) {
            state.pendingTask.cancel();
            state.pendingTask = null;
        }
        if (state.decayTask != null) {
            state.decayTask.cancel();
            state.decayTask = null;
        }
    }

    private record AlertKey(UUID playerId, String checkName) {}

    private record PendingAlert(int violations, String details) {}

    private static final class AlertState {
        private final ArrayDeque<PendingAlert> pendingViolations = new ArrayDeque<>();
        private int violations;
        private long nextAllowedNanos;
        private BukkitTask pendingTask;
        private BukkitTask decayTask;
    }
}
