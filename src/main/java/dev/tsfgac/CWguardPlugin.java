package dev.tsfgac;

import com.github.retrooper.packetevents.event.PacketListenerCommon;
import dev.tsfgac.alerts.AlertManager;
import dev.tsfgac.checks.airstuck.AirStuckCheck;
import dev.tsfgac.listener.PlayerStateListener;
import dev.tsfgac.packet.PacketCheckManager;
import dev.tsfgac.packet.PacketEventsHook;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

public final class CWguardPlugin extends JavaPlugin {

    private AlertManager alertManager;
    private AirStuckCheck airStuckCheck;
    private PacketCheckManager packetCheckManager;
    private PacketEventsHook packetEventsHook;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        ConfigurationSection alertConfig = getConfig().getConfigurationSection("alerts");
        if (alertConfig == null) {
            alertConfig = getConfig().createSection("alerts");
        }

        alertManager = new AlertManager(
                this,
                alertConfig.getBoolean("enabled", true),
                alertConfig.getString("permission", "cwguard.alerts"),
                alertConfig.getString(
                        "format",
                        "&bCWAC &8» &f{player} &7—> &c{check} &8(x{violations})"
                ),
                alertConfig.getBoolean("send-to-console", true),
                Math.max(0.0, alertConfig.getDouble("cooldown-seconds", 3.0))
        );

        ConfigurationSection airStuckConfig =
                getConfig().getConfigurationSection("checks.air-stuck");

        if (airStuckConfig != null && airStuckConfig.getBoolean("enabled", true)) {
            airStuckCheck = new AirStuckCheck(this, airStuckConfig, alertManager);
            getServer().getPluginManager().registerEvents(
                    new PlayerStateListener(airStuckCheck, alertManager),
                    this
            );

            packetCheckManager = new PacketCheckManager(this);
            packetCheckManager.registerCheck(airStuckCheck);

            packetEventsHook = new PacketEventsHook(this, packetCheckManager);
            packetEventsHook.register();

            airStuckCheck.start();
            getLogger().info("AirStuck packet check enabled (staff alerts only; no automatic punishments).");
        } else {
            getLogger().info("AirStuck check is disabled in config.yml.");
        }

        getLogger().info("CWguard by ClacyWorld enabled.");
    }

    @Override
    public void onDisable() {
        if (packetEventsHook != null) {
            packetEventsHook.unregister();
        }
        if (packetCheckManager != null) {
            packetCheckManager.clear();
        }
        if (airStuckCheck != null) {
            airStuckCheck.stop();
        }
        if (alertManager != null) {
            alertManager.clear();
        }
    }
}
