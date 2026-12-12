package dev.cwguard.listener;

import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.airstuck.AirStuckCheck;
import dev.cwguard.checks.airstuck.AirStuckGroundCheck;
import dev.cwguard.checks.nofall.NoFallCheck;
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
    private final AirStuckGroundCheck airStuckGroundCheck;
    private final NoFallCheck noFallCheck;
    private final AlertManager alertManager;

    public PlayerStateListener(
            AirStuckCheck airStuckCheck,
            AirStuckGroundCheck airStuckGroundCheck,
            NoFallCheck noFallCheck,
            AlertManager alertManager
    ) {
        this.airStuckCheck = airStuckCheck;
        this.airStuckGroundCheck = airStuckGroundCheck;
        this.noFallCheck = noFallCheck;
        this.alertManager = alertManager;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (airStuckCheck != null) {
            airStuckCheck.grantTeleportGrace(event.getPlayer());
        }
        if (airStuckGroundCheck != null) {
            airStuckGroundCheck.grantTeleportGrace(event.getPlayer());
        }
        if (noFallCheck != null) {
            noFallCheck.grantTeleportGrace(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVelocity(PlayerVelocityEvent event) {
        if (airStuckCheck != null) {
            airStuckCheck.grantVelocityGrace(event.getPlayer());
        }
        if (airStuckGroundCheck != null) {
            airStuckGroundCheck.recordVelocity(event.getPlayer(), event.getVelocity());
        }
        if (noFallCheck != null) {
            // Any server-applied impulse is treated as an inconclusive movement transition.
            noFallCheck.grantVelocityGrace(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        if (airStuckCheck != null) {
            airStuckCheck.grantRespawnGrace(event.getPlayer());
        }
        if (airStuckGroundCheck != null) {
            airStuckGroundCheck.grantRespawnGrace(event.getPlayer());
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
        if (airStuckGroundCheck != null) {
            airStuckGroundCheck.grantTeleportGrace(event.getPlayer());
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
        if (airStuckGroundCheck != null) {
            airStuckGroundCheck.remove(event.getPlayer());
        }
        if (noFallCheck != null) {
            noFallCheck.remove(event.getPlayer());
        }
        alertManager.remove(event.getPlayer().getUniqueId());
    }
}
