package dev.tsfgac.listener;

import dev.tsfgac.alerts.AlertManager;
import dev.tsfgac.checks.airstuck.AirStuckCheck;
import dev.tsfgac.checks.nofall.NoFallCheck;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;

public final class PlayerStateListener implements Listener {

    private final AirStuckCheck airStuckCheck;
    private final NoFallCheck noFallCheck;
    private final AlertManager alertManager;

    public PlayerStateListener(
            AirStuckCheck airStuckCheck,
            NoFallCheck noFallCheck,
            AlertManager alertManager
    ) {
        this.airStuckCheck = airStuckCheck;
        this.noFallCheck = noFallCheck;
        this.alertManager = alertManager;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (airStuckCheck != null) {
            airStuckCheck.grantTeleportGrace(event.getPlayer());
        }
        if (noFallCheck != null) {
            noFallCheck.grantTeleportGrace(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVelocity(PlayerVelocityEvent event) {
        if (airStuckCheck != null) {
            airStuckCheck.grantVelocityGrace(event.getPlayer());
        }
        if (noFallCheck != null) {
            noFallCheck.grantVelocityGrace(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWindChargeUse(PlayerInteractEvent event) {
        if (noFallCheck == null || event.getItem() == null) {
            return;
        }

        if ("WIND_CHARGE".equals(event.getItem().getType().name())) {
            noFallCheck.grantWindChargeGrace(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        if (airStuckCheck != null) {
            airStuckCheck.grantRespawnGrace(event.getPlayer());
        }
        if (noFallCheck != null) {
            noFallCheck.grantTeleportGrace(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        if (airStuckCheck != null) {
            airStuckCheck.grantTeleportGrace(event.getPlayer());
        }
        if (noFallCheck != null) {
            noFallCheck.grantTeleportGrace(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (airStuckCheck != null) {
            airStuckCheck.remove(event.getPlayer());
        }
        if (noFallCheck != null) {
            noFallCheck.remove(event.getPlayer());
        }
        alertManager.remove(event.getPlayer().getUniqueId());
    }
}
