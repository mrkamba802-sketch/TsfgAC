package dev.tsfgac.listener;

import dev.tsfgac.checks.airstuck.AirStuckCheck;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;

public final class MovementListener implements Listener {

    private final AirStuckCheck airStuckCheck;

    public MovementListener(AirStuckCheck airStuckCheck) {
        this.airStuckCheck = airStuckCheck;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        Location from = event.getFrom();
        Location to = event.getTo();

        // Teleports are discontinuities, not ordinary movement samples.
        if (event instanceof PlayerTeleportEvent) {
            airStuckCheck.reset(player);
            return;
        }

        if (to == null || from.getWorld() == null
                || to.getWorld() == null
                || !from.getWorld().equals(to.getWorld())) {
            airStuckCheck.reset(player);
            return;
        }

        airStuckCheck.handleMovement(
                player,
                to.getX() - from.getX(),
                to.getY() - from.getY(),
                to.getZ() - from.getZ()
        );
    }

    @EventHandler
    public void onVelocity(PlayerVelocityEvent event) {
        airStuckCheck.reset(event.getPlayer());
    }

    @EventHandler
    public void onTeleport(PlayerTeleportEvent event) {
        airStuckCheck.reset(event.getPlayer());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        airStuckCheck.reset(event.getPlayer());
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        airStuckCheck.reset(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        airStuckCheck.remove(event.getPlayer());
    }
}
