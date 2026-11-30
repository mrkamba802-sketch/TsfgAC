package dev.tsfgac.listener;

import dev.tsfgac.alerts.AlertManager;
import dev.tsfgac.checks.airstuck.AirStuckCheck;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;

public final class PlayerStateListener implements Listener {

    private final AirStuckCheck airStuckCheck;
    private final AlertManager alertManager;

    public PlayerStateListener(AirStuckCheck airStuckCheck, AlertManager alertManager) {
        this.airStuckCheck = airStuckCheck;
        this.alertManager = alertManager;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        airStuckCheck.grantTeleportGrace(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVelocity(PlayerVelocityEvent event) {
        airStuckCheck.grantVelocityGrace(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        airStuckCheck.grantRespawnGrace(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        airStuckCheck.grantTeleportGrace(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        airStuckCheck.remove(event.getPlayer());
        alertManager.remove(event.getPlayer().getUniqueId());
    }
}
