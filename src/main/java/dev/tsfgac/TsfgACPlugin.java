package dev.tsfgac;

import dev.tsfgac.checks.airstuck.AirStuckCheck;
import dev.tsfgac.listener.MovementListener;
import org.bukkit.plugin.java.JavaPlugin;

public final class TsfgACPlugin extends JavaPlugin {

    private AirStuckCheck airStuckCheck;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        if (getConfig().getBoolean("checks.air-stuck.enabled", true)) {
            int minimumSamples = Math.max(
                    2,
                    getConfig().getInt("checks.air-stuck.minimum-samples", 8)
            );
            double verticalEpsilon = Math.max(
                    0.0,
                    getConfig().getDouble("checks.air-stuck.vertical-delta-epsilon", 0.0001)
            );
            double minimumHorizontalDelta = Math.max(
                    0.0,
                    getConfig().getDouble("checks.air-stuck.minimum-horizontal-delta", 0.01)
            );
            boolean debugCandidates = getConfig().getBoolean(
                    "checks.air-stuck.debug-candidates",
                    false
            );

            airStuckCheck = new AirStuckCheck(
                    this,
                    minimumSamples,
                    verticalEpsilon,
                    minimumHorizontalDelta,
                    debugCandidates
            );

            getServer().getPluginManager().registerEvents(
                    new MovementListener(airStuckCheck),
                    this
            );
            getLogger().info("AirStuck telemetry enabled in observe-only mode.");
        } else {
            getLogger().info("AirStuck telemetry is disabled by configuration.");
        }

        getLogger().info("TsfgAC enabled. No automatic punishments are implemented.");
    }

    @Override
    public void onDisable() {
        if (airStuckCheck != null) {
            airStuckCheck.clear();
        }
    }
}
