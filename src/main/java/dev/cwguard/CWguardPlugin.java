package dev.cwguard;

import dev.cwguard.alerts.AlertManager;
import dev.cwguard.checks.airstuck.AirStuckCheck;
import dev.cwguard.checks.baritone.BaritoneMiningCheck;
import dev.cwguard.checks.baritone.BaritoneBCheck;
import dev.cwguard.checks.baritone.BaritoneCCheck;
import dev.cwguard.checks.fakehit.FakeHitCheck;
import dev.cwguard.checks.aima.AimACheck;
import dev.cwguard.checks.aimb.AimBCheck;
import dev.cwguard.checks.aimc.AimCCheck;
import dev.cwguard.checks.aimai.AimAiCheck;
import dev.cwguard.checks.aimai.AimAiValidation;
import dev.cwguard.checks.invhit.InvHitCheck;
import dev.cwguard.checks.nofall.NoFallCheck;
import dev.cwguard.checks.noweb.NoWebCheck;
import dev.cwguard.checks.noslow.NoSlowCheck;
import dev.cwguard.checks.reach.ReachCheck;
import dev.cwguard.checks.wallhit.WallHitCheck;
import dev.cwguard.checks.velocity.VelocityCheck;
import dev.cwguard.checks.clickpearl.ClickPearlCheck;
import dev.cwguard.listener.PlayerStateListener;
import dev.cwguard.hologram.ViolationHologramManager;
import dev.cwguard.menu.ViolationInfoMenu;
import dev.cwguard.packet.PacketCheckManager;
import dev.cwguard.packet.PacketEventsHook;
import org.bukkit.ChatColor;
import org.bukkit.event.HandlerList;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CWguardPlugin extends JavaPlugin implements org.bukkit.command.CommandExecutor, TabCompleter {

    private static final Pattern BOT_DURATION_PATTERN = Pattern.compile("^(\\d+)([smh])$", Pattern.CASE_INSENSITIVE);
    private static final long MAX_MANUAL_BOT_DURATION_SECONDS = 7L * 24L * 60L * 60L;
    private static final String ALERT_FORMAT = "&8[&bCWguard&8] &f{player} &7→ &c{check} &8| &7{details} &8| &7VL: &f{violations}";
    private static final String OLD_ALERT_FORMAT = "&8[&bCWguard&8] &f{player} &7→ &c{check} &8| &7VL: &f{violations}";

    private AlertManager alertManager;
    private ViolationHologramManager hologramManager;
    private ViolationInfoMenu violationInfoMenu;
    private AirStuckCheck airStuckCheck;
    private NoFallCheck noFallCheck;
    private NoWebCheck noWebCheck;
    private BaritoneMiningCheck baritoneMiningCheck;
    private BaritoneBCheck baritoneBCheck;
    private BaritoneCCheck baritoneCCheck;
    private NoSlowCheck noSlowCheck;
    private WallHitCheck wallHitCheck;
    private ReachCheck reachCheck;
    private VelocityCheck velocityCheck;
    private ClickPearlCheck clickPearlCheck;
    private FakeHitCheck fakeHitCheck;
    private AimACheck aimACheck;
    private AimBCheck aimBCheck;
    private AimCCheck aimCCheck;
    private AimAiCheck aimAiCheck;
    private InvHitCheck invHitCheck;
    private PacketCheckManager packetCheckManager;
    private PacketEventsHook packetEventsHook;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        if (getCommand("cwguard") != null) {
            getCommand("cwguard").setExecutor(this);
            getCommand("cwguard").setTabCompleter(this);
        }

        ConfigurationSection alertConfig = getConfig().getConfigurationSection("alerts");
        if (alertConfig == null) {
            alertConfig = getConfig().createSection("alerts");
        }

        String configuredAlertFormat = alertConfig.getString("format");
        if (configuredAlertFormat == null
                || isLegacyAlertFormat(configuredAlertFormat)
                || configuredAlertFormat.equals(OLD_ALERT_FORMAT)) {
            alertConfig.set("format", ALERT_FORMAT);
            saveConfig();
        }

        alertManager = new AlertManager(
                this,
                alertConfig.getBoolean("enabled", true),
                alertConfig.getString("permission", "cwguard.alerts"),
                alertConfig.getString("format", ALERT_FORMAT),
                alertConfig.getBoolean("send-to-console", true),
                Math.max(0.0, alertConfig.getDouble("cooldown-seconds", 3.0))
        );
        getServer().getPluginManager().registerEvents(alertManager, this);

        ConfigurationSection hologramConfig = getConfig().getConfigurationSection("holograms");
        boolean hologramConfigChanged = hologramConfig == null;
        if (hologramConfig == null) {
            hologramConfig = getConfig().createSection("holograms");
        }
        Object[][] hologramDefaults = {
            {"enabled", true},
            {"permission", "cwguard.holo"},
            {"format", "&c{check} &8| &fVL: {violations}"},
            {"update-interval-ticks", 10}
        };
        for (Object[] setting : hologramDefaults) {
            String key = (String) setting[0];
            if (!hologramConfig.contains(key)) {
                hologramConfig.set(key, setting[1]);
                hologramConfigChanged = true;
            }
        }
        if (hologramConfigChanged) {
            saveConfig();
        }
        hologramManager = new ViolationHologramManager(this, alertManager, hologramConfig);
        getServer().getPluginManager().registerEvents(hologramManager, this);
        hologramManager.start();

        ConfigurationSection airStuckConfig =
                getConfig().getConfigurationSection("checks.air-stuck");
        if (airStuckConfig != null) {
            ConfigurationSection groundConfig = airStuckConfig.getConfigurationSection("ground");
            if (groundConfig == null) {
                groundConfig = airStuckConfig.createSection("ground");
            }
            boolean groundConfigChanged = false;
            if (!groundConfig.contains("enabled")) {
                groundConfig.set("enabled", true);
                groundConfigChanged = true;
            }
            if (!groundConfig.contains("required-suspicious-ticks")) {
                groundConfig.set("required-suspicious-ticks", 8);
                groundConfigChanged = true;
            }
            if (!groundConfig.contains("maximum-evidence-gap-ticks")) {
                groundConfig.set("maximum-evidence-gap-ticks", 40);
                groundConfigChanged = true;
            }
            if (!groundConfig.contains("required-heartbeat-ticks")) {
                groundConfig.set("required-heartbeat-ticks", 4);
                groundConfigChanged = true;
            }
            if (!groundConfig.contains("minimum-client-ticks-without-position")) {
                groundConfig.set("minimum-client-ticks-without-position", 30);
                groundConfigChanged = true;
            }
            if (!groundConfig.contains("maximum-client-tick-end-gap-ms")) {
                groundConfig.set("maximum-client-tick-end-gap-ms", 250);
                groundConfigChanged = true;
            }
            if (!groundConfig.contains("required-input-mismatch-ticks")) {
                groundConfig.set("required-input-mismatch-ticks", 4);
                groundConfigChanged = true;
            }
            if (!groundConfig.contains("minimum-input-ticks-without-position")) {
                groundConfig.set("minimum-input-ticks-without-position", 8);
                groundConfigChanged = true;
            }
            if (!groundConfig.contains("maximum-vertical-delta")) {
                groundConfig.set("maximum-vertical-delta", 0.01);
                groundConfigChanged = true;
            }
            if (!groundConfig.contains("maximum-vertical-velocity")) {
                groundConfig.set("maximum-vertical-velocity", 0.03);
                groundConfigChanged = true;
            }
            if (!groundConfig.contains("repeat-flag-interval-ticks")) {
                groundConfig.set("repeat-flag-interval-ticks", 60);
                groundConfigChanged = true;
            }
            if (groundConfigChanged) {
                saveConfig();
            }
            if (airStuckConfig.getBoolean("enabled", true)) {
                airStuckCheck = new AirStuckCheck(this, airStuckConfig, alertManager);
            }
        }

        ConfigurationSection noFallConfig =
                getConfig().getConfigurationSection("checks.no-fall");
        if (noFallConfig != null && noFallConfig.getBoolean("enabled", true)) {
            noFallCheck = new NoFallCheck(this, noFallConfig, alertManager);
        }

        ConfigurationSection noWebConfig =
                getConfig().getConfigurationSection("checks.no-web");
        if (noWebConfig != null && noWebConfig.getBoolean("enabled", true)) {
            noWebCheck = new NoWebCheck(this, noWebConfig, alertManager);
        }

        // Existing config.yml files are not automatically merged when a new
        // check is added. Create only the missing section so WallHit is enabled
        // by default without overwriting any of the server's existing settings.
        ConfigurationSection checksConfig = getConfig().getConfigurationSection("checks");
        if (checksConfig == null) {
            checksConfig = getConfig().createSection("checks");
        }
        ConfigurationSection legacyBaritoneConfig = checksConfig.getConfigurationSection("baritone");
        ConfigurationSection baritoneConfig = checksConfig.getConfigurationSection("baritone-a");
        boolean baritoneConfigChanged = baritoneConfig == null;
        if (baritoneConfig == null) {
            baritoneConfig = checksConfig.createSection("baritone-a");
        }
        if (legacyBaritoneConfig != null) {
            for (String key : legacyBaritoneConfig.getKeys(false)) {
                if (!baritoneConfig.contains(key)) {
                    baritoneConfig.set(key, legacyBaritoneConfig.get(key));
                }
            }
            checksConfig.set("baritone", null);
            baritoneConfigChanged = true;
        }
        Object[][] baritoneDefaults = {
            {"enabled", true},
            {"check-name", "Baritone-A"},
            {"required-blocks", 4},
            {"maximum-start-interval-cv", 0.20},
            {"minimum-straight-path-ratio", 0.67},
            {"minimum-stable-yaw-ratio", 0.67},
            {"minimum-quarter-turn-ratio", 0.67},
            {"maximum-target-step", 4},
            {"maximum-transition-delay-ms", 650},
            {"maximum-average-cycle-ms", 1200},
            {"maximum-block-duration-ms", 10000},
            {"evidence-window-ms", 20000},
            {"suspicion-cancel-duration-ms", 3000},
            {"alert-cooldown-ms", 6000}
        };
        for (Object[] setting : baritoneDefaults) {
            String key = (String) setting[0];
            if (!baritoneConfig.contains(key)) {
                baritoneConfig.set(key, setting[1]);
                baritoneConfigChanged = true;
            }
        }
        // Migrate old detector defaults that were too restrictive or depended
        // on Bukkit block events. Keep administrator overrides intact.
        if (baritoneConfig.getInt("required-blocks", 4) == 7) {
            baritoneConfig.set("required-blocks", 4);
            baritoneConfigChanged = true;
        }
        double oldBaritoneCv = baritoneConfig.getDouble("maximum-start-interval-cv", 0.20);
        if (Math.abs(oldBaritoneCv - 0.08) < 0.000001
                || Math.abs(oldBaritoneCv - 0.14) < 0.000001) {
            baritoneConfig.set("maximum-start-interval-cv", 0.20);
            baritoneConfigChanged = true;
        }
        double oldQuarterTurnRatio = baritoneConfig.getDouble("minimum-quarter-turn-ratio", 0.67);
        if (Math.abs(oldQuarterTurnRatio - 0.90) < 0.000001) {
            baritoneConfig.set("minimum-quarter-turn-ratio", 0.67);
            baritoneConfigChanged = true;
        }
        long oldTransitionDelay = baritoneConfig.getLong("maximum-transition-delay-ms", 650L);
        if (oldTransitionDelay == 180L || oldTransitionDelay == 600L) {
            baritoneConfig.set("maximum-transition-delay-ms", 650);
            baritoneConfigChanged = true;
        }
        if (baritoneConfig.getLong("maximum-block-duration-ms", 10000L) == 8000L) {
            baritoneConfig.set("maximum-block-duration-ms", 10000);
            baritoneConfigChanged = true;
        }
        if (Math.abs(baritoneConfig.getDouble("minimum-straight-path-ratio", 0.67) - 0.80) < 0.000001) {
            baritoneConfig.set("minimum-straight-path-ratio", 0.67);
            baritoneConfigChanged = true;
        }
        if (baritoneConfig.getLong("maximum-straight-handoff-average-ms", -1L) >= 0L
                || baritoneConfig.contains("angle-tolerance-degrees")
                || baritoneConfig.contains("minimum-block-duration-ms")) {
            baritoneConfig.set("maximum-straight-handoff-average-ms", null);
            baritoneConfig.set("angle-tolerance-degrees", null);
            baritoneConfig.set("minimum-block-duration-ms", null);
            baritoneConfigChanged = true;
        }
        if ("Baritone / AutoMine".equals(
                baritoneConfig.getString("check-name", "Baritone-A"))) {
            baritoneConfig.set("check-name", "Baritone-A");
            baritoneConfigChanged = true;
        }
        if (baritoneConfigChanged) {
            saveConfig();
        }
        if (baritoneConfig.getBoolean("enabled", true)) {
            baritoneMiningCheck = new BaritoneMiningCheck(this, baritoneConfig, alertManager);
        }

        ConfigurationSection baritoneBConfig =
                checksConfig.getConfigurationSection("baritone-b");
        boolean baritoneBConfigChanged = baritoneBConfig == null;
        if (baritoneBConfig == null) {
            baritoneBConfig = checksConfig.createSection("baritone-b");
        }
        Object[][] baritoneBDefaults = {
            {"enabled", true},
            {"check-name", "Baritone-B"},
            {"required-blocks", 8},
            {"maximum-start-interval-cv", 0.08},
            {"maximum-break-duration-cv", 0.15},
            {"maximum-camera-delta-degrees", 0.35},
            {"minimum-stable-camera-ratio", 0.875},
            {"maximum-target-step", 3},
            {"maximum-average-start-interval-ms", 1250},
            {"maximum-average-break-duration-ms", 1250},
            {"evidence-window-ms", 20000},
            {"alert-cooldown-ms", 6000}
        };
        for (Object[] setting : baritoneBDefaults) {
            String key = (String) setting[0];
            if (!baritoneBConfig.contains(key)) {
                baritoneBConfig.set(key, setting[1]);
                baritoneBConfigChanged = true;
            }
        }
        if (baritoneBConfigChanged) {
            saveConfig();
        }
        if (baritoneBConfig.getBoolean("enabled", true)) {
            baritoneBCheck = new BaritoneBCheck(this, baritoneBConfig, alertManager);
        }

        ConfigurationSection baritoneCConfig =
                checksConfig.getConfigurationSection("baritone-c");
        boolean baritoneCConfigChanged = baritoneCConfig == null;
        if (baritoneCConfig == null) {
            baritoneCConfig = checksConfig.createSection("baritone-c");
        }
        Object[][] baritoneCDefaults = {
            {"enabled", true},
            {"check-name", "Baritone-C"},
            {"required-blocks", 8},
            {"maximum-break-interval-cv", 0.12},
            {"minimum-straight-path-ratio", 0.83},
            {"maximum-camera-delta-degrees", 1.25},
            {"minimum-stable-camera-ratio", 0.875},
            {"maximum-average-break-interval-ms", 1000},
            {"maximum-target-step", 2},
            {"evidence-window-ms", 20000},
            {"alert-cooldown-ms", 8000}
        };
        for (Object[] setting : baritoneCDefaults) {
            String key = (String) setting[0];
            if (!baritoneCConfig.contains(key)) {
                baritoneCConfig.set(key, setting[1]);
                baritoneCConfigChanged = true;
            }
        }
        if (baritoneCConfigChanged) {
            saveConfig();
        }
        if (baritoneCConfig.getBoolean("enabled", true)) {
            baritoneCCheck = new BaritoneCCheck(this, baritoneCConfig, alertManager);
        }

        ConfigurationSection wallHitConfig = checksConfig.getConfigurationSection("wall-hit");
        if (wallHitConfig == null) {
            wallHitConfig = checksConfig.createSection("wall-hit");
            wallHitConfig.set("enabled", true);
            wallHitConfig.set("check-name", "WallHit");
            wallHitConfig.set("required-blocked-hits", 3);
            wallHitConfig.set("suspicion-window-ms", 2000);
            wallHitConfig.set("ray-end-padding", 0.025);
            wallHitConfig.set("maximum-check-distance", 6.0);
            wallHitConfig.set("exemptions.spectator", true);
            wallHitConfig.set("debug.enabled", false);
            saveConfig();
        }
        // Migrate the original WallHit default: it was too conservative
        // near partially exposed hitboxes and caused visible targets to be blocked.
        double oldRayPadding = wallHitConfig.getDouble("ray-end-padding", 0.025);
        if (Math.abs(oldRayPadding - 0.08) < 0.000001) {
            wallHitConfig.set("ray-end-padding", 0.025);
            saveConfig();
        }
        if (wallHitConfig.getBoolean("enabled", true)) {
            wallHitCheck = new WallHitCheck(this, wallHitConfig, alertManager);
        }

        ConfigurationSection noSlowConfig =
                getConfig().getConfigurationSection("checks.no-slow");
        if (noSlowConfig != null && noSlowConfig.getBoolean("enabled", true)) {
            noSlowCheck = new NoSlowCheck(this, noSlowConfig, alertManager);
        }

        // Add defaults for existing installations without overwriting their
        // existing settings. FakeHit is opt-in enabled on first upgrade.
        ConfigurationSection fakeHitConfig = checksConfig.getConfigurationSection("fake-hit");
        boolean fakeHitConfigChanged = fakeHitConfig == null;
        if (fakeHitConfig == null) {
            fakeHitConfig = checksConfig.createSection("fake-hit");
            fakeHitConfig.set("enabled", true);
            fakeHitConfig.set("check-name", "FakeHit");
            fakeHitConfig.set("minimum-spawn-chance", 0.15);
            fakeHitConfig.set("maximum-spawn-chance", 0.20);
            fakeHitConfig.set("lifetime-ticks", 100);
            fakeHitConfig.set("maximum-fake-ping-ms", 120);
            fakeHitConfig.set("debug.enabled", false);
        }

        if (!fakeHitConfig.contains("lifetime-ticks")
                || fakeHitConfig.getInt("lifetime-ticks", 100) == 200
                || fakeHitConfig.getInt("lifetime-ticks", 100) == 120) {
            // Migrate prior defaults to the new five-second bot lifetime.
            fakeHitConfig.set("lifetime-ticks", 100);
            fakeHitConfigChanged = true;
        }
        if (Math.abs(fakeHitConfig.getDouble("minimum-spawn-chance", 0.15) - 0.30) < 0.000001
                && Math.abs(fakeHitConfig.getDouble("maximum-spawn-chance", 0.20) - 0.45) < 0.000001) {
            // Upgrade the original 30-45% spawn defaults to 15-20%.
            fakeHitConfig.set("minimum-spawn-chance", 0.15);
            fakeHitConfig.set("maximum-spawn-chance", 0.20);
            fakeHitConfigChanged = true;
        }
        if (!fakeHitConfig.contains("maximum-fake-ping-ms")) {
            fakeHitConfig.set("maximum-fake-ping-ms", 120);
            fakeHitConfigChanged = true;
        }
        String[] obsoleteFakeHitSettings = {
                "minimum-base-lifetime-ticks",
                "maximum-base-lifetime-ticks",
                "maximum-lifetime-ticks",
                "ping-ticks-divisor"
        };
        for (String obsoleteSetting : obsoleteFakeHitSettings) {
            if (fakeHitConfig.contains(obsoleteSetting)) {
                fakeHitConfig.set(obsoleteSetting, null);
                fakeHitConfigChanged = true;
            }
        }
        if (fakeHitConfigChanged) {
            saveConfig();
        }

        if (fakeHitConfig.getBoolean("enabled", true)) {
            fakeHitCheck = new FakeHitCheck(this, fakeHitConfig, alertManager);
        }

        // Reach uses the player's effective entity-interaction attribute and a
        // small configurable edge tolerance. Add defaults to existing configs.
        ConfigurationSection reachConfig = checksConfig.getConfigurationSection("reach");
        boolean reachConfigChanged = reachConfig == null;
        if (reachConfig == null) {
            reachConfig = checksConfig.createSection("reach");
            reachConfig.set("enabled", true);
            reachConfig.set("check-name", "Reach");
            reachConfig.set("tolerance", 0.25);
            reachConfig.set("required-suspicious-hits", 2);
            reachConfig.set("suspicion-window-ms", 1500);
            reachConfig.set("exemptions.spectator", true);
            reachConfig.set("debug.enabled", false);
        }
        if (!reachConfig.contains("tolerance")) {
            reachConfig.set("tolerance", 0.25);
            reachConfigChanged = true;
        }
        if (!reachConfig.contains("required-suspicious-hits")) {
            reachConfig.set("required-suspicious-hits", 2);
            reachConfigChanged = true;
        }
        if (!reachConfig.contains("suspicion-window-ms")) {
            reachConfig.set("suspicion-window-ms", 1500);
            reachConfigChanged = true;
        }
        if (!reachConfig.contains("exemptions.spectator")) {
            reachConfig.set("exemptions.spectator", true);
            reachConfigChanged = true;
        }
        if (!reachConfig.contains("debug.enabled")) {
            reachConfig.set("debug.enabled", false);
            reachConfigChanged = true;
        }
        if (reachConfigChanged) {
            saveConfig();
        }
        if (reachConfig.getBoolean("enabled", true)) {
            reachCheck = new ReachCheck(this, reachConfig, alertManager);
        }

        // Velocity compares player movement with Paper's applied knockback
        // vector. The event vector reflects the player's effective resistance attributes.
        ConfigurationSection velocityConfig = checksConfig.getConfigurationSection("velocity");
        boolean velocityConfigChanged = velocityConfig == null;
        if (velocityConfig == null) {
            velocityConfig = checksConfig.createSection("velocity");
            velocityConfig.set("enabled", true);
            velocityConfig.set("check-name", "Velocity");
            velocityConfig.set("minimum-horizontal-impulse", 0.20);
            velocityConfig.set("sample-ticks", 3);
            velocityConfig.set("expected-displacement-multiplier", 1.25);
            velocityConfig.set("minimum-opposing-initial-speed", 0.06);
            velocityConfig.set("minimum-response-ratio", 0.01);
            velocityConfig.set("maximum-horizontal-displacement", 0.08);
            velocityConfig.set("required-suspicious-events", 8);
            velocityConfig.set("evidence-window-ms", 20000);
            velocityConfig.set("debug.enabled", false);
        }
        if (!velocityConfig.contains("minimum-horizontal-impulse")) {
            velocityConfig.set("minimum-horizontal-impulse", 0.20);
            velocityConfigChanged = true;
        }
        if (Math.abs(velocityConfig.getDouble("minimum-horizontal-impulse", 0.20) - 0.12) < 0.000001) {
            velocityConfig.set("minimum-horizontal-impulse", 0.20);
            velocityConfigChanged = true;
        }
        if (!velocityConfig.contains("sample-ticks")) {
            velocityConfig.set("sample-ticks", 2);
            velocityConfigChanged = true;
        }
        // Use a slightly longer sample and stricter grounded-melee-only evidence.
        if (velocityConfig.getInt("sample-ticks", 3) == 2
                || velocityConfig.getInt("sample-ticks", 3) == 4) {
            velocityConfig.set("sample-ticks", 3);
            velocityConfigChanged = true;
        }
        if (!velocityConfig.contains("expected-displacement-multiplier")) {
            velocityConfig.set("expected-displacement-multiplier", 1.25);
            velocityConfigChanged = true;
        }
        if (!velocityConfig.contains("minimum-opposing-initial-speed")) {
            velocityConfig.set("minimum-opposing-initial-speed", 0.06);
            velocityConfigChanged = true;
        }
        if (!velocityConfig.contains("minimum-response-ratio")) {
            velocityConfig.set("minimum-response-ratio", 0.01);
            velocityConfigChanged = true;
        }
        if (Math.abs(velocityConfig.getDouble("minimum-response-ratio", 0.01) - 0.04) < 0.000001
                || Math.abs(velocityConfig.getDouble("minimum-response-ratio", 0.01) - 0.12) < 0.000001) {
            velocityConfig.set("minimum-response-ratio", 0.01);
            velocityConfigChanged = true;
        }
        if (!velocityConfig.contains("maximum-horizontal-displacement")) {
            velocityConfig.set("maximum-horizontal-displacement", 0.08);
            velocityConfigChanged = true;
        }
        if (!velocityConfig.contains("required-suspicious-events")) {
            velocityConfig.set("required-suspicious-events", 8);
            velocityConfigChanged = true;
        }
        if (velocityConfig.getInt("required-suspicious-events", 8) == 5
                || velocityConfig.getInt("required-suspicious-events", 8) == 3) {
            velocityConfig.set("required-suspicious-events", 8);
            velocityConfigChanged = true;
        }
        if (!velocityConfig.contains("evidence-window-ms")) {
            velocityConfig.set("evidence-window-ms", 20000);
            velocityConfigChanged = true;
        }
        if (velocityConfig.getLong("evidence-window-ms", 20000L) == 12000L
                || velocityConfig.getLong("evidence-window-ms", 20000L) == 8000L) {
            velocityConfig.set("evidence-window-ms", 20000);
            velocityConfigChanged = true;
        }
        if (!velocityConfig.contains("debug.enabled")) {
            velocityConfig.set("debug.enabled", false);
            velocityConfigChanged = true;
        }
        if (velocityConfigChanged) {
            saveConfig();
        }
        if (velocityConfig.getBoolean("enabled", true)) {
            velocityCheck = new VelocityCheck(this, velocityConfig, alertManager);
        }

        // ClickPearl blocks pearl use that follows a transient hotbar/inventory swap.
        ConfigurationSection clickPearlConfig = checksConfig.getConfigurationSection("click-pearl");
        boolean clickPearlConfigChanged = clickPearlConfig == null;
        if (clickPearlConfig == null) {
            clickPearlConfig = checksConfig.createSection("click-pearl");
            clickPearlConfig.set("enabled", true);
            clickPearlConfig.set("check-name", "ClickPearl");
            clickPearlConfig.set("minimum-held-time-ms", 50);
            clickPearlConfig.set("inventory-click-window-ms", 150);
            clickPearlConfig.set("rapid-slot-swap-window-ms", 300);
            clickPearlConfig.set("allow-offhand", true);
            clickPearlConfig.set("debug.enabled", false);
        }
        if (!clickPearlConfig.contains("minimum-held-time-ms")) {
            clickPearlConfig.set("minimum-held-time-ms", 50);
            clickPearlConfigChanged = true;
        }
        if (clickPearlConfig.getLong("minimum-held-time-ms", 50L) == 100L
                || clickPearlConfig.getLong("minimum-held-time-ms", 50L) == 75L) {
            clickPearlConfig.set("minimum-held-time-ms", 50);
            clickPearlConfigChanged = true;
        }
        if (!clickPearlConfig.contains("inventory-click-window-ms")) {
            clickPearlConfig.set("inventory-click-window-ms", 150);
            clickPearlConfigChanged = true;
        }
        if (clickPearlConfig.getLong("inventory-click-window-ms", 150L) == 500L
                || clickPearlConfig.getLong("inventory-click-window-ms", 150L) == 350L) {
            clickPearlConfig.set("inventory-click-window-ms", 150);
            clickPearlConfigChanged = true;
        }
        if (!clickPearlConfig.contains("rapid-slot-swap-window-ms")) {
            clickPearlConfig.set("rapid-slot-swap-window-ms", 300);
            clickPearlConfigChanged = true;
        }
        if (clickPearlConfig.getLong("rapid-slot-swap-window-ms", 300L) == 250L) {
            clickPearlConfig.set("rapid-slot-swap-window-ms", 300);
            clickPearlConfigChanged = true;
        }
        if (!clickPearlConfig.contains("alert-cooldown-ms")) {
            clickPearlConfig.set("alert-cooldown-ms", 5000);
            clickPearlConfigChanged = true;
        }
        if (!clickPearlConfig.contains("allow-offhand")) {
            clickPearlConfig.set("allow-offhand", true);
            clickPearlConfigChanged = true;
        }
        if (!clickPearlConfig.contains("debug.enabled")) {
            clickPearlConfig.set("debug.enabled", false);
            clickPearlConfigChanged = true;
        }
        if (clickPearlConfigChanged) {
            saveConfig();
        }
        if (clickPearlConfig.getBoolean("enabled", true)) {
            clickPearlCheck = new ClickPearlCheck(this, clickPearlConfig, alertManager);
            for (org.bukkit.entity.Player online : getServer().getOnlinePlayers()) {
                clickPearlCheck.initialize(online);
            }
        }

        // Add Aim-A defaults for existing config files without overwriting
        // thresholds already chosen by the server owner.
        ConfigurationSection aimAConfig = checksConfig.getConfigurationSection("aim-a");
        boolean aimAConfigChanged = aimAConfig == null;
        if (aimAConfig == null) {
            aimAConfig = checksConfig.createSection("aim-a");
            aimAConfig.set("enabled", true);
            aimAConfig.set("check-name", "Aim-A");
            aimAConfig.set("gcd.enabled", true);
            aimAConfig.set("gcd.minimum-samples", 36);
            aimAConfig.set("gcd.evaluate-every-samples", 8);
            aimAConfig.set("gcd.required-failed-windows", 2);
            aimAConfig.set("gcd.minimum-fit-ratio", 0.78);
            aimAConfig.set("snap.enabled", true);
            aimAConfig.set("snap.minimum-angle", 35.0);
            aimAConfig.set("snap.attack-window-ms", 120);
            aimAConfig.set("snap.evidence-window-ms", 6000);
            aimAConfig.set("snap.required-events", 3);
            aimAConfig.set("snap.minimum-distinct-targets", 2);
            aimAConfig.set("snap.minimum-pre-aim-error", 18.0);
            aimAConfig.set("snap.maximum-final-error", 4.0);
            aimAConfig.set("snap.minimum-improvement", 15.0);
            aimAConfig.set("debug.enabled", false);
        }
        // Upgrade only the built-in GCD defaults; preserve server-specific thresholds.
        if (aimAConfig.getInt("gcd.minimum-samples", 36) == 48) {
            aimAConfig.set("gcd.minimum-samples", 36);
            aimAConfigChanged = true;
        }
        if (aimAConfig.getInt("gcd.evaluate-every-samples", 8) == 16) {
            aimAConfig.set("gcd.evaluate-every-samples", 8);
            aimAConfigChanged = true;
        }
        if (aimAConfig.getInt("gcd.required-failed-windows", 2) == 3) {
            aimAConfig.set("gcd.required-failed-windows", 2);
            aimAConfigChanged = true;
        }
        if (aimAConfigChanged) {
            saveConfig();
        }
        if (aimAConfig.getBoolean("enabled", true)) {
            aimACheck = new AimACheck(this, aimAConfig, alertManager);
        }

        ConfigurationSection aimBConfig = checksConfig.getConfigurationSection("aim-b");
        if (aimBConfig == null) {
            aimBConfig = checksConfig.createSection("aim-b");
            aimBConfig.set("enabled", true);
            aimBConfig.set("check-name", "Aim-B");
            aimBConfig.set("analysis-window-ms", 1200);
            aimBConfig.set("minimum-window-ms", 350);
            aimBConfig.set("minimum-samples", 10);
            aimBConfig.set("minimum-total-rotation", 5.0);
            aimBConfig.set("maximum-angular-speed-cv", 0.28);
            aimBConfig.set("minimum-direction-consistency", 0.94);
            aimBConfig.set("minimum-improvement", 5.0);
            aimBConfig.set("maximum-final-error", 10.0);
            aimBConfig.set("maximum-target-distance", 6.0);
            aimBConfig.set("evidence-window-ms", 10000);
            aimBConfig.set("required-events", 4);
            aimBConfig.set("minimum-distinct-targets", 1);
            aimBConfig.set("minimum-event-interval-ms", 300);
            aimBConfig.set("debug.enabled", false);
            saveConfig();
        }
        if (aimBConfig.getBoolean("enabled", true)) {
            aimBCheck = new AimBCheck(this, aimBConfig, alertManager);
        }

        // Aim-C: short multi-packet target-convergence analysis.
        ConfigurationSection aimCConfig = checksConfig.getConfigurationSection("aim-c");
        boolean aimCConfigChanged = aimCConfig == null;
        if (aimCConfig == null) {
            aimCConfig = checksConfig.createSection("aim-c");
            aimCConfig.set("enabled", true);
            aimCConfig.set("check-name", "Aim-C");
        }
        Object[][] aimCDefaults = {
            {"analysis-window-ms", 450}, {"minimum-window-ms", 90},
            {"maximum-window-ms", 480}, {"minimum-samples", 8},
            {"minimum-total-rotation", 2.5}, {"maximum-total-rotation", 75.0},
            {"minimum-start-error", 5.0}, {"maximum-final-error", 8.0},
            {"minimum-improvement", 1.5}, {"maximum-target-distance", 7.0},
            {"minimum-patterns-per-attack", 2}, {"evidence-window-ms", 9000},
            {"required-events", 3}, {"minimum-distinct-targets", 2},
            {"minimum-pattern-evidence-hits", 4}, {"minimum-event-interval-ms", 200},
            {"debug.enabled", false}
        };
        for (Object[] setting : aimCDefaults) {
            String key = (String) setting[0];
            if (!aimCConfig.contains(key)) {
                aimCConfig.set(key, setting[1]);
                aimCConfigChanged = true;
            }
        }
        // Migrate the previous convergence-only defaults to pattern analysis.
        if (aimCConfig.getInt("analysis-window-ms", 450) == 280) {
            aimCConfig.set("analysis-window-ms", 450);
            aimCConfigChanged = true;
        }
        if (aimCConfig.getInt("minimum-window-ms", 90) == 50) {
            aimCConfig.set("minimum-window-ms", 90);
            aimCConfigChanged = true;
        }
        if (aimCConfig.getInt("maximum-window-ms", 480) == 260) {
            aimCConfig.set("maximum-window-ms", 480);
            aimCConfigChanged = true;
        }
        if (aimCConfig.getInt("minimum-samples", 8) == 4) {
            aimCConfig.set("minimum-samples", 8);
            aimCConfigChanged = true;
        }
        if (Math.abs(aimCConfig.getDouble("minimum-total-rotation", 2.5) - 5.0) < 0.000001) {
            aimCConfig.set("minimum-total-rotation", 2.5);
            aimCConfigChanged = true;
        }
        if (Math.abs(aimCConfig.getDouble("maximum-total-rotation", 75.0) - 35.0) < 0.000001) {
            aimCConfig.set("maximum-total-rotation", 75.0);
            aimCConfigChanged = true;
        }
        if (Math.abs(aimCConfig.getDouble("minimum-start-error", 5.0) - 7.0) < 0.000001) {
            aimCConfig.set("minimum-start-error", 5.0);
            aimCConfigChanged = true;
        }
        if (Math.abs(aimCConfig.getDouble("maximum-final-error", 8.0) - 1.25) < 0.000001) {
            aimCConfig.set("maximum-final-error", 8.0);
            aimCConfigChanged = true;
        }
        if (Math.abs(aimCConfig.getDouble("minimum-improvement", 1.5) - 6.0) < 0.000001) {
            aimCConfig.set("minimum-improvement", 1.5);
            aimCConfigChanged = true;
        }
        if (Math.abs(aimCConfig.getDouble("maximum-target-distance", 7.0) - 6.0) < 0.000001) {
            aimCConfig.set("maximum-target-distance", 7.0);
            aimCConfigChanged = true;
        }
        if (aimCConfig.getInt("evidence-window-ms", 9000) == 8000) {
            aimCConfig.set("evidence-window-ms", 9000);
            aimCConfigChanged = true;
        }
        if (aimCConfig.getInt("minimum-event-interval-ms", 200) == 300) {
            aimCConfig.set("minimum-event-interval-ms", 200);
            aimCConfigChanged = true;
        }
        if (aimCConfig.contains("maximum-single-step")
                || aimCConfig.contains("minimum-monotonic-ratio")) {
            aimCConfig.set("maximum-single-step", null);
            aimCConfig.set("minimum-monotonic-ratio", null);
            aimCConfigChanged = true;
        }
        if (aimCConfigChanged) {
            saveConfig();
        }
        if (aimCConfig.getBoolean("enabled", true)) {
            aimCCheck = new AimCCheck(this, aimCConfig, alertManager);
        }

        // Aim AI uses its own training data and alert delivery; it does not call AlertManager.
        ConfigurationSection aimAiConfig = getConfig().getConfigurationSection("aim-ai");
        boolean aimAiConfigChanged = aimAiConfig == null;
        if (aimAiConfig == null) {
            aimAiConfig = getConfig().createSection("aim-ai");
            aimAiConfig.set("enabled", true);
        }
        String previousDefaultAiAlertFormat = "&c[AI] &f{check} &8| &f{player} &8| &c{percent}%";
        String currentDefaultAiAlertFormat = "&c[AIM-AI] &8—> &f{player} &8| {percent} %";
        if (previousDefaultAiAlertFormat.equals(aimAiConfig.getString("alerts.format"))) {
            aimAiConfig.set("alerts.format", currentDefaultAiAlertFormat);
            aimAiConfigChanged = true;
        }
        String previousAiAlertFormat = "&c[AIM-AI] &8—> &f{player} &8| {percent} %";
        String currentAiAlertFormat = "&b[CWAC] &8—> &c[AIM-AI] &8| &f{player} &8| {percent}%";
        if (previousAiAlertFormat.equals(aimAiConfig.getString("alerts.format"))) {
            aimAiConfig.set("alerts.format", currentAiAlertFormat);
            aimAiConfigChanged = true;
        }
        if (aimAiConfig.getInt("training.cheat-hits", 60) == 65) {
            aimAiConfig.set("training.cheat-hits", 60);
            aimAiConfigChanged = true;
        }
        Object[][] aimAiDefaults = {
            {"training.cheat-hits", 60},
            {"training.legit-hits", 80},
            {"training.maximum-samples-per-class", 2000},
            {"validation.holdout-percent", 20},
            {"detection.medium-score", 70},
            {"detection.high-score", 85},
            {"detection.medium-evidence", 4},
            {"detection.high-evidence", 8},
            {"detection.evidence-window-ms", 10000},
            {"detection.attack-cancel-ms", 3000},
            {"alerts.enabled", true},
            {"alerts.cooldown-ms", 5000},
            {"alerts.format", "&b[CWAC] &8—> &c[AIM-AI] &8| &f{player} &8| {percent}%"},
            {"alerts.colors.low", "&a"},
            {"alerts.colors.medium", "&e"},
            {"alerts.colors.high", "&c"},
            {"data-file", "aim-ai/training-data.yml"}
        };
        for (Object[] setting : aimAiDefaults) {
            String key = (String) setting[0];
            if (!aimAiConfig.contains(key)) {
                aimAiConfig.set(key, setting[1]);
                aimAiConfigChanged = true;
            }
        }
        if (aimAiConfigChanged) {
            saveConfig();
        }
        if (aimAiConfig.getBoolean("enabled", true)) {
            aimAiCheck = new AimAiCheck(this, aimAiConfig, alertManager);
        }

        // InvHit: server-opened GUIs and the observable window-0 inventory session.
        ConfigurationSection invHitConfig = checksConfig.getConfigurationSection("inv-hit");
        boolean invHitConfigChanged = invHitConfig == null;
        if (invHitConfig == null) {
            invHitConfig = checksConfig.createSection("inv-hit");
            invHitConfig.set("enabled", true);
            invHitConfig.set("check-name", "InvHit");
        }
        if (!invHitConfig.contains("alert-cooldown-ms")) {
            invHitConfig.set("alert-cooldown-ms", 1500);
            invHitConfigChanged = true;
        }
        if (!invHitConfig.contains("debug.enabled")) {
            invHitConfig.set("debug.enabled", false);
            invHitConfigChanged = true;
        }
        if (invHitConfigChanged) {
            saveConfig();
        }
        if (invHitConfig.getBoolean("enabled", true)) {
            invHitCheck = new InvHitCheck(this, invHitConfig, alertManager);
        }

        if (airStuckCheck != null || noFallCheck != null || noWebCheck != null) {
            getServer().getPluginManager().registerEvents(
                    new PlayerStateListener(airStuckCheck, noFallCheck, alertManager),
                    this
            );
        }

        if (airStuckCheck != null || noFallCheck != null || fakeHitCheck != null
                || aimACheck != null || aimBCheck != null || aimCCheck != null || aimAiCheck != null
                || invHitCheck != null || clickPearlCheck != null
                || baritoneMiningCheck != null || baritoneBCheck != null) {
            packetCheckManager = new PacketCheckManager(this);
            if (airStuckCheck != null) {
                packetCheckManager.registerCheck(airStuckCheck);
                airStuckCheck.start();
                getLogger().info("AirStuck packet check enabled.");
            }
            if (noFallCheck != null) {
                packetCheckManager.registerCheck(noFallCheck);
                noFallCheck.start();
                getLogger().info("NoFall packet check enabled.");
            }
            if (baritoneMiningCheck != null) {
                packetCheckManager.registerCheck(baritoneMiningCheck);
                getLogger().info("Baritone-A PacketEvents check enabled.");
            }
            if (baritoneBCheck != null) {
                packetCheckManager.registerCheck(baritoneBCheck);
                getLogger().info("Baritone-B PacketEvents check enabled.");
            }
            if (fakeHitCheck != null) {
                packetCheckManager.registerCheck(fakeHitCheck);
                getLogger().info("FakeHit packet check enabled.");
            }
            if (aimACheck != null) {
                packetCheckManager.registerCheck(aimACheck);
                getLogger().info("Aim-A packet check enabled.");
            }
            if (aimBCheck != null) {
                packetCheckManager.registerCheck(aimBCheck);
                getLogger().info("Aim-B packet check enabled.");
            }
            if (aimCCheck != null) {
                packetCheckManager.registerCheck(aimCCheck);
                getLogger().info("Aim-C packet check enabled.");
            }
            if (aimAiCheck != null) {
                packetCheckManager.registerCheck(aimAiCheck);
                getLogger().info("Aim AI packet sampler enabled (attack-only analysis).");
            }
            if (invHitCheck != null) {
                packetCheckManager.registerCheck(invHitCheck);
                getLogger().info("InvHit packet check enabled.");
            }

            if (clickPearlCheck != null) {
                packetCheckManager.registerCheck(clickPearlCheck);
                getLogger().info("ClickPearl packet check enabled.");
            }

            packetEventsHook = new PacketEventsHook(this, packetCheckManager);
            packetEventsHook.register();
        }

        if (noWebCheck != null) {
            getServer().getPluginManager().registerEvents(noWebCheck, this);
            getLogger().info("NoWeb movement check enabled.");
        }

        if (baritoneMiningCheck != null) {
            getServer().getPluginManager().registerEvents(baritoneMiningCheck, this);
            getLogger().info("Baritone-A PacketEvents mining-pattern check enabled.");
        }

        if (baritoneBCheck != null) {
            getServer().getPluginManager().registerEvents(baritoneBCheck, this);
            getLogger().info("Baritone-B PacketEvents mining-pattern check enabled (alert-only).");
        }

        if (baritoneCCheck != null) {
            getServer().getPluginManager().registerEvents(baritoneCCheck, this);
            getLogger().info("Baritone-C successful-block-break pattern check enabled (alert-only).");
        }

        if (noSlowCheck != null) {
            getServer().getPluginManager().registerEvents(noSlowCheck, this);
            noSlowCheck.start();
            getLogger().info("NoSlow movement check enabled.");
        }

        if (wallHitCheck != null) {
            getServer().getPluginManager().registerEvents(wallHitCheck, this);
            getLogger().info("WallHit melee occlusion check enabled.");
        }

        if (reachCheck != null) {
            getServer().getPluginManager().registerEvents(reachCheck, this);
            getLogger().info("Reach melee distance check enabled.");
        }

        if (velocityCheck != null) {
            getServer().getPluginManager().registerEvents(velocityCheck, this);
            getLogger().info("Velocity knockback response check enabled (alert-only).");
        }

        if (clickPearlCheck != null) {
            getServer().getPluginManager().registerEvents(clickPearlCheck, this);
            getLogger().info("ClickPearl held-item enforcement enabled.");
        }

        if (fakeHitCheck != null) {
            getServer().getPluginManager().registerEvents(fakeHitCheck, this);
            getLogger().info("FakeHit decoy check enabled.");
        }

        if (aimACheck != null) {
            getServer().getPluginManager().registerEvents(aimACheck, this);
            getLogger().info("Aim-A rotation check enabled.");
        }

        if (aimBCheck != null) {
            getServer().getPluginManager().registerEvents(aimBCheck, this);
            getLogger().info("Aim-B smooth-rotation check enabled.");
        }
        if (aimCCheck != null) {
            getServer().getPluginManager().registerEvents(aimCCheck, this);
            getLogger().info("Aim-C short-rotation check enabled.");
        }
        if (aimAiCheck != null) {
            getServer().getPluginManager().registerEvents(aimAiCheck, this);
            getLogger().info("Aim AI supervised attack-only check enabled.");
        }
        violationInfoMenu = new ViolationInfoMenu(this, alertManager);
        getServer().getPluginManager().registerEvents(violationInfoMenu, this);

        if (invHitCheck != null) {
            getServer().getPluginManager().registerEvents(invHitCheck, this);
            getLogger().info("InvHit GUI attack block enabled.");
        }

        if (airStuckCheck == null && noFallCheck == null
                && noWebCheck == null && noSlowCheck == null
                && baritoneMiningCheck == null && baritoneBCheck == null && baritoneCCheck == null
                && wallHitCheck == null && reachCheck == null && velocityCheck == null
                && clickPearlCheck == null && fakeHitCheck == null
                && aimACheck == null && aimBCheck == null
                && aimCCheck == null && aimAiCheck == null && invHitCheck == null) {
            getLogger().info("All checks are disabled in config.yml.");
        }

        getLogger().info("CWguard by ClacyWorld enabled.");
    }


    @Override
    public boolean onCommand(
            CommandSender sender,
            Command command,
            String label,
            String[] args
    ) {
        if (!command.getName().equalsIgnoreCase("cwguard")) {
            return false;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            sendHelp(sender);
            return true;
        }

        if (args[0].equalsIgnoreCase("ai")) {
            if (args.length == 1 || args[1].equalsIgnoreCase("help")) {
                sendAiHelp(sender);
                return true;
            }
            if (args.length == 2 && args[1].equalsIgnoreCase("info")) {
                if (!sender.hasPermission("cwguard.admin")) {
                    sender.sendMessage("§cНужно право cwguard.admin.");
                    return true;
                }
                sendAimAiInfo(sender);
                return true;
            }
            if (args.length == 2 && args[1].equalsIgnoreCase("validate")) {
                if (!sender.hasPermission("cwguard.admin")) {
                    sender.sendMessage("§cНужно право cwguard.admin.");
                    return true;
                }
                sendAimAiValidation(sender);
                return true;
            }
            sendAiHelp(sender);
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("alerts")) {
            if (!(sender instanceof org.bukkit.entity.Player player)) {
                sender.sendMessage("§cЭта настройка доступна только игроку.");
                return true;
            }
            if (!(player.isOp() || player.hasPermission("cwguard.alerts.ai"))) {
                player.sendMessage("§cНужно право cwguard.alerts.ai.");
                return true;
            }
            if (aimAiCheck == null) {
                player.sendMessage("§cAim AI отключён в config.yml.");
                return true;
            }
            boolean enabled = aimAiCheck.toggleAlerts(player);
            player.sendMessage(enabled
                    ? "§aОтдельные алерты Aim AI включены."
                    : "§eОтдельные алерты Aim AI отключены.");
            return true;
        }

        if (!sender.hasPermission("cwguard.admin")) {
            sender.sendMessage("§cНужно право cwguard.admin. Доступные команды смотри: /cwguard help");
            return true;
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("train")
                && args[1].equalsIgnoreCase("ai")) {
            if (aimAiCheck == null) {
                sender.sendMessage("§cAim AI отключён в config.yml.");
                return true;
            }

            sender.sendMessage("§eAim AI: переобучение на собранных данных...");
            AimAiCheck.TrainingResult result = aimAiCheck.trainFromCollectedData();
            if (!result.active()) {
                sender.sendMessage("§cAim AI сейчас выключен; обучение не запущено.");
                return true;
            }

            sender.sendMessage("§7CHEAT: §f" + result.cheatSamples()
                    + "/" + result.requiredCheatSamples());
            sender.sendMessage("§7LEGIT: §f" + result.legitSamples()
                    + "/" + result.requiredLegitSamples());
            if (result.modelReady()) {
                sender.sendMessage("§aМодель Aim AI переобучена и активна. Перезапуск сервера не требуется.");
            } else {
                int missingCheat = Math.max(0,
                        result.requiredCheatSamples() - result.cheatSamples());
                int missingLegit = Math.max(0,
                        result.requiredLegitSamples() - result.legitSamples());
                sender.sendMessage("§eНедостаточно данных для активации модели.");
                sender.sendMessage("§7Нужно ещё: CHEAT §f" + missingCheat
                        + "§7, LEGIT §f" + missingLegit + "§7 образцов.");
            }
            sender.sendMessage("§7Учитываются только завершённые обучающие сессии.");
            return true;
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("vl")) {
            if (!(sender instanceof org.bukkit.entity.Player viewer)) {
                sender.sendMessage("§cКоманда /cwguard vl открывает меню и доступна только игроку.");
                return true;
            }
            org.bukkit.entity.Player target = getServer().getPlayerExact(args[1]);
            if (target == null) {
                sender.sendMessage("§cИгрок §f" + args[1] + " §cне найден или не в сети.");
                return true;
            }
            if (violationInfoMenu == null) {
                sender.sendMessage("§cМеню статистики CWguard недоступно.");
                return true;
            }
            violationInfoMenu.open(viewer, target, aimAiCheck);
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            sender.sendMessage("§eПерезагружаю конфигурацию и проверки CWguard...");
            getServer().getPluginManager().disablePlugin(this);
            reloadConfig();
            getServer().getPluginManager().enablePlugin(this);
            if (isEnabled()) {
                sender.sendMessage("§aCWguard успешно перезагружен.");
            } else {
                sender.sendMessage("§cНе удалось включить CWguard после перезагрузки. Проверь консоль.");
            }
            return true;
        }

        if (args.length == 3 && args[0].equalsIgnoreCase("start")
                && (args[1].equalsIgnoreCase("cheat") || args[1].equalsIgnoreCase("legit"))) {
            if (aimAiCheck == null) {
                sender.sendMessage("§cAim AI отключён в config.yml.");
                return true;
            }
            org.bukkit.entity.Player target = getServer().getPlayerExact(args[2]);
            if (target == null) {
                sender.sendMessage("§cИгрок §f" + args[2] + " §cне найден или не в сети.");
                sender.sendMessage("§7Указанный игрок должен быть онлайн для сбора PvP-образцов.");
                return true;
            }
            AimAiCheck.TrainingLabel trainingLabel = args[1].equalsIgnoreCase("cheat")
                    ? AimAiCheck.TrainingLabel.CHEAT : AimAiCheck.TrainingLabel.LEGIT;
            if (!aimAiCheck.startTraining(target, trainingLabel, sender)) {
                sender.sendMessage("§cДля §f" + target.getName()
                        + " §cуже идёт обучающая сессия Aim AI.");
            }
            return true;
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("stop")) {
            org.bukkit.entity.Player target = getServer().getPlayerExact(args[1]);
            if (target == null) {
                sender.sendMessage("§cИгрок §f" + args[1] + " §cне найден или не в сети.");
                return true;
            }
            if (aimAiCheck == null || !aimAiCheck.stopTraining(target, sender)) {
                sender.sendMessage("§cУ игрока §f" + target.getName()
                        + " §cнет активной сессии Aim AI.");
            }
            return true;
        }

        if (args.length >= 3 && args.length <= 4
                && args[0].equalsIgnoreCase("spawn")
                && args[1].equalsIgnoreCase("bot")) {
            if (fakeHitCheck == null) {
                sender.sendMessage("§cПроверка FakeHit отключена в config.yml.");
                return true;
            }

            org.bukkit.entity.Player target;
            String durationInput = null;
            boolean durationOnly = args.length == 3
                    && BOT_DURATION_PATTERN.matcher(args[2]).matches();

            if (durationOnly) {
                if (!(sender instanceof org.bukkit.entity.Player player)) {
                    sender.sendMessage("§cДля консоли укажи ник: /cwguard spawn bot <игрок> [время].");
                    return true;
                }
                target = player;
                durationInput = args[2];
            } else {
                target = getServer().getPlayerExact(args[2]);
                if (target == null) {
                    sender.sendMessage("§cИгрок §f" + args[2] + " §cне найден или не в сети.");
                    return true;
                }
                if (args.length == 4) {
                    durationInput = args[3];
                }
            }

            long durationTicks;
            try {
                durationTicks = durationInput == null
                        ? Math.max(20L, Math.min(MAX_MANUAL_BOT_DURATION_SECONDS * 20L,
                                getConfig().getLong("checks.fake-hit.lifetime-ticks", 100L)))
                        : parseBotDurationTicks(durationInput);
            } catch (IllegalArgumentException exception) {
                sender.sendMessage("§eИспользование: /cwguard spawn bot <1s|5m|1h>");
                sender.sendMessage("§eИли: /cwguard spawn bot <игрок> [1s|5m|1h]");
                sender.sendMessage("§7Допустимое время: от 1 секунды до 7 дней.");
                return true;
            }

            if (!fakeHitCheck.spawnManualBot(target, durationTicks)) {
                sender.sendMessage("§cУ игрока §f" + target.getName()
                        + " §cуже есть активный FakeHit-бот.");
                return true;
            }

            String durationLabel = durationInput == null
                    ? "по настройке lifetime-ticks"
                    : durationInput;
            sender.sendMessage("§aFakeHit-бот создан для §f" + target.getName()
                    + " §aна §f" + durationLabel + "§a.");
            if (!(sender instanceof org.bukkit.entity.Player player)
                    || !player.getUniqueId().equals(target.getUniqueId())) {
                target.sendMessage("§aДля тебя создан FakeHit-бот на §f"
                        + durationLabel + "§a.");
            }
            return true;
        }

        sendHelp(sender);
        return true;
    }

    private void sendHelp(CommandSender sender) {
        sender.sendMessage("");
        sender.sendMessage("§8§m----------------------------------------");
        sender.sendMessage("§b§lCWguard §8» §fСправка по командам");
        sender.sendMessage("§8§m----------------------------------------");
        sender.sendMessage("§7Основное:");
        sender.sendMessage("§f/cwguard §8— открыть эту справку");
        sender.sendMessage("§f/cwguard help §8— показать список команд");
        sender.sendMessage("§f/cwguard reload §8— перечитать конфигурацию и проверки");
        sender.sendMessage("§f/cwguard alerts §8— включить/выключить личные AI-алерты");
        sender.sendMessage("§f/cwguard vl <игрок> §8— открыть меню подозрений и VL игрока");
        sender.sendMessage("");
        sender.sendMessage("§7Обучение Aim AI:");
        sender.sendMessage("§f/cwguard start cheat <игрок> §8— обучить метке CHEAT");
        sender.sendMessage("§f/cwguard start legit <игрок> §8— обучить метке LEGIT");
        sender.sendMessage("§f/cwguard stop <игрок> §8— остановить обучение игрока");
        sender.sendMessage("§f/cwguard ai info §8— статистика образцов и состояние модели");
        sender.sendMessage("§f/cwguard ai validate §8— независимая проверка на отложенных игроках");
        sender.sendMessage("§f/cwguard train ai §8— переобучить модель без перезапуска сервера");
        sender.sendMessage("");
        sender.sendMessage("§7FakeHit:");
        sender.sendMessage("§f/cwguard spawn bot <1s|5m|1h> §8— создать бота для себя");
        sender.sendMessage("§f/cwguard spawn bot <игрок> [время] §8— создать бота игроку");
        sender.sendMessage("");
        sender.sendMessage("§7Админ-команды требуют право §fcwguard.admin§7.");
        sender.sendMessage("§7Для §f/cwguard alerts §7нужно право §fcwguard.alerts.ai§7.");
        sender.sendMessage("§7Для голограмм над игроками нужно право §fcwguard.holo§7.");
        sender.sendMessage("§8§m----------------------------------------");
    }

    private void sendAiHelp(CommandSender sender) {
        sender.sendMessage("");
        sender.sendMessage("§8§m------------- §bAim AI §8§m-------------");
        sender.sendMessage("§f/cwguard ai info §8— количество сохранённых образцов, прогресс и модель");
        sender.sendMessage("§f/cwguard ai validate §8— независимая проверка на отложенных игроках");
        sender.sendMessage("§f/cwguard train ai §8— вручную переобучить модель на завершённых сессиях");
        sender.sendMessage("§f/cwguard start cheat <игрок> §8— сбор примеров с меткой CHEAT");
        sender.sendMessage("§f/cwguard start legit <игрок> §8— сбор примеров с меткой LEGIT");
        sender.sendMessage("§f/cwguard stop <игрок> §8— отменить текущую сессию");
        sender.sendMessage("§7Считаются только успешные PvP-удары игрока по другому игроку.");
        sender.sendMessage("§7Команды обучения и info требуют право §fcwguard.admin§7.");
        sender.sendMessage("§8§m--------------------------------------");
    }

    private void sendAimAiInfo(CommandSender sender) {
        sender.sendMessage("");
        sender.sendMessage("§8§m------------- §bCWguard §8» §fAim AI §8§m-------------");
        if (aimAiCheck == null) {
            sender.sendMessage("§cСтатус: Aim AI отключён.");
            sender.sendMessage("§7Проверь параметр §faim-ai.enabled §7в config.yml.");
            sender.sendMessage("§8§m-----------------------------------------------");
            return;
        }

        AimAiCheck.TrainingStats stats = aimAiCheck.getTrainingStats();
        int activeCheat = 0;
        int activeLegit = 0;
        for (AimAiCheck.TrainingProgress session : stats.activeSessions()) {
            if (session.label() == AimAiCheck.TrainingLabel.CHEAT) {
                activeCheat += session.hits();
            } else {
                activeLegit += session.hits();
            }
        }

        int cheatTotal = stats.savedCheatSamples() + activeCheat;
        int legitTotal = stats.savedLegitSamples() + activeLegit;
        int savedTotal = stats.savedCheatSamples() + stats.savedLegitSamples();
        int activeTotal = activeCheat + activeLegit;

        sender.sendMessage("§7Статус: §aВключена");
        sender.sendMessage("§7Общий объём собранных образцов: §b" + (savedTotal + activeTotal));
        sender.sendMessage("§7Записано на диск: §f" + savedTotal
                + " §8| §7В активных сессиях: §f" + activeTotal);
        sendTrainingProgress(sender, "CHEAT", cheatTotal, stats.requiredCheatSamples());
        sendTrainingProgress(sender, "LEGIT", legitTotal, stats.requiredLegitSamples());
        sender.sendMessage("§7Лимит хранения: §f" + stats.maximumSamplesPerClass()
                + " §7образцов на каждую метку.");
        sender.sendMessage("§7Модель: " + (stats.modelReady()
                ? "§aГОТОВА §8(классификация включена)"
                : "§eЕЩЁ НЕ ГОТОВА §8(нужны обе выборки)"));
        sender.sendMessage("§7Режим данных: §fPvP §8| §7Признаки: §f16 §8(повороты, тайминги, сопровождение цели)");
        sendAimAiValidation(sender);

        if (stats.activeSessions().isEmpty()) {
            sender.sendMessage("§7Активные сессии: §8нет");
        } else {
            sender.sendMessage("§7Активные сессии обучения:");
            int shown = 0;
            for (AimAiCheck.TrainingProgress session : stats.activeSessions()) {
                if (shown >= 8) {
                    sender.sendMessage("§8... и ещё " + (stats.activeSessions().size() - shown));
                    break;
                }
                sender.sendMessage(" §8• §f" + session.playerName()
                        + " §7— §f" + session.label().name()
                        + " §8| §b" + session.hits() + "/" + session.requiredHits());
                shown++;
            }
        }

        sender.sendMessage("§7Файл данных: §fplugins/CWguard/aim-ai/training-data.yml");
        sender.sendMessage("§8§m-----------------------------------------------");
    }


    private void sendAimAiValidation(CommandSender sender) {
        if (aimAiCheck == null) {
            sender.sendMessage("§cAim AI отключён.");
            return;
        }

        AimAiValidation.Result result = aimAiCheck.getValidationResult();
        sender.sendMessage("");
        sender.sendMessage("§8§m------------- §bAim AI Validation §8§m-------------");
        sender.sendMessage("§7Разделение: §fпо UUID игрока §8| §7Порог: §f"
                + result.scoreThreshold() + "%");
        sender.sendMessage("§7Игроки: обучение §f" + result.trainingPlayers()
                + " §8| §7тест §f" + result.validationPlayers());
        sender.sendMessage("§7Образцы: обучение CHEAT §f" + result.trainingCheatSamples()
                + "§7, LEGIT §f" + result.trainingLegitSamples());
        sender.sendMessage("§7Тест: CHEAT §f" + result.validationCheatSamples()
                + "§7, LEGIT §f" + result.validationLegitSamples());
        sender.sendMessage("§7Метрики считаются по отдельным ударам при указанном пороге; "
                + "это не вероятность читерства.");

        if (!result.available()) {
            sender.sendMessage("§eНезависимая проверка пока недоступна.");
            sender.sendMessage("§7" + result.reason());
            sender.sendMessage("§7Для метрик нужны разные игроки в обеих группах.");
        } else {
            sender.sendMessage("§aНезависимая проверка готова.");
            sender.sendMessage("§7Accuracy: §f" + String.format(Locale.ROOT, "%.1f%%",
                    result.accuracy() * 100.0)
                    + " §8| §7Precision: §f" + String.format(Locale.ROOT, "%.1f%%",
                    result.precision() * 100.0));
            sender.sendMessage("§7Recall: §f" + String.format(Locale.ROOT, "%.1f%%",
                    result.recall() * 100.0)
                    + " §8| §7F1: §f" + String.format(Locale.ROOT, "%.1f%%",
                    result.f1() * 100.0));
            sender.sendMessage("§7False Positive Rate: §f"
                    + String.format(Locale.ROOT, "%.1f%%",
                    result.falsePositiveRate() * 100.0));
            sender.sendMessage("§7TP: §f" + result.truePositives()
                    + " §8| §7FP: §f" + result.falsePositives()
                    + " §8| §7TN: §f" + result.trueNegatives()
                    + " §8| §7FN: §f" + result.falseNegatives());
            sender.sendMessage("§8Тестовые игроки не участвуют в рабочей модели.");
        }
        sender.sendMessage("§8§m-----------------------------------------------");
    }

    private void sendTrainingProgress(CommandSender sender, String label, int current, int required) {
        int percent = required <= 0 ? 100 : Math.min(100, (int) Math.round(current * 100.0 / required));
        int filled = Math.min(10, Math.max(0, (int) Math.round(percent / 10.0)));
        String bar = "§a" + "■".repeat(filled) + "§7" + "□".repeat(10 - filled);
        sender.sendMessage("§7" + label + ": §f" + current + "/" + required
                + " §8[" + bar + "§8] §f" + percent + "%");
    }

    @Override
    public List<String> onTabComplete(
            CommandSender sender,
            Command command,
            String alias,
            String[] args
    ) {
        if (!command.getName().equalsIgnoreCase("cwguard") || args.length == 0) {
            return List.of();
        }

        boolean admin = sender.hasPermission("cwguard.admin");
        boolean alertRecipient = sender instanceof org.bukkit.entity.Player player
                && (player.isOp() || player.hasPermission("cwguard.alerts.ai"));

        List<String> candidates = new ArrayList<>();
        if (args.length == 1) {
            candidates.add("help");
            if (alertRecipient) {
                candidates.add("alerts");
            }
            if (admin) {
                candidates.addAll(List.of("start", "stop", "reload", "ai", "train", "vl", "spawn"));
            }
        } else if (args.length == 2) {
            if (admin && args[0].equalsIgnoreCase("start")) {
                candidates.addAll(List.of("cheat", "legit"));
            } else if (admin && args[0].equalsIgnoreCase("ai")) {
                candidates.addAll(List.of("info", "validate", "help"));
            } else if (admin && args[0].equalsIgnoreCase("train")) {
                candidates.add("ai");
            } else if (admin && args[0].equalsIgnoreCase("vl")) {
                for (org.bukkit.entity.Player player : getServer().getOnlinePlayers()) {
                    candidates.add(player.getName());
                }
            } else if (admin && args[0].equalsIgnoreCase("stop")) {
                for (org.bukkit.entity.Player player : getServer().getOnlinePlayers()) {
                    candidates.add(player.getName());
                }
            } else if (admin && args[0].equalsIgnoreCase("spawn")) {
                candidates.add("bot");
            }
        } else if (args.length == 3) {
            if (admin && args[0].equalsIgnoreCase("start")
                    && (args[1].equalsIgnoreCase("cheat") || args[1].equalsIgnoreCase("legit"))) {
                for (org.bukkit.entity.Player player : getServer().getOnlinePlayers()) {
                    candidates.add(player.getName());
                }
            } else if (admin && args[0].equalsIgnoreCase("spawn")
                    && args[1].equalsIgnoreCase("bot")) {
                for (org.bukkit.entity.Player player : getServer().getOnlinePlayers()) {
                    candidates.add(player.getName());
                }
                if (sender instanceof org.bukkit.entity.Player) {
                    candidates.addAll(List.of("5s", "10s", "30s", "1m"));
                }
            }
        } else if (args.length == 4 && admin && args[0].equalsIgnoreCase("spawn")
                && args[1].equalsIgnoreCase("bot")) {
            candidates.addAll(List.of("5s", "10s", "30s", "1m", "5m"));
        }

        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String candidate : candidates) {
            if (candidate.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                matches.add(candidate);
            }
        }
        return matches;
    }

    private static boolean isLegacyAlertFormat(String format) {
        if (format == null) {
            return false;
        }
        String plain = ChatColor.stripColor(ChatColor.translateAlternateColorCodes('&', format));
        String oldPrefix = new String(new char[]{'C', 'W', 'A', 'C'});
        return plain != null && plain.startsWith(oldPrefix);
    }

    private long parseBotDurationTicks(String input) {
        Matcher matcher = BOT_DURATION_PATTERN.matcher(input.toLowerCase(Locale.ROOT));
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Invalid duration format.");
        }

        final long amount;
        try {
            amount = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("Duration is out of range.", exception);
        }
        if (amount < 1L) {
            throw new IllegalArgumentException("Duration must be positive.");
        }

        long secondsPerUnit = switch (matcher.group(2).charAt(0)) {
            case 's' -> 1L;
            case 'm' -> 60L;
            case 'h' -> 60L * 60L;
            default -> throw new IllegalArgumentException("Unsupported duration unit.");
        };

        try {
            long seconds = Math.multiplyExact(amount, secondsPerUnit);
            if (seconds > MAX_MANUAL_BOT_DURATION_SECONDS) {
                throw new IllegalArgumentException("Duration exceeds seven days.");
            }
            return Math.multiplyExact(seconds, 20L);
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("Duration is out of range.", exception);
        }
    }

    @Override
    public void onDisable() {
        // Unregister Bukkit handlers before tearing down checks or closing the plugin classloader.
        HandlerList.unregisterAll(this);

        if (hologramManager != null) {
            hologramManager.clear();
        }
        if (violationInfoMenu != null) {
            violationInfoMenu.clear();
        }
        if (packetEventsHook != null) {
            packetEventsHook.unregister();
        }
        if (packetCheckManager != null) {
            packetCheckManager.clear();
        }
        if (airStuckCheck != null) {
            airStuckCheck.stop();
        }
        if (noFallCheck != null) {
            noFallCheck.stop();
        }
        if (noWebCheck != null) {
            noWebCheck.clear();
        }
        if (baritoneMiningCheck != null) {
            baritoneMiningCheck.clear();
        }
        if (baritoneBCheck != null) {
            baritoneBCheck.clear();
        }
        if (baritoneCCheck != null) {
            baritoneCCheck.clear();
        }
        if (noSlowCheck != null) {
            noSlowCheck.stop();
        }
        if (wallHitCheck != null) {
            wallHitCheck.clear();
        }
        if (reachCheck != null) {
            reachCheck.clear();
        }
        if (velocityCheck != null) {
            velocityCheck.clear();
        }
        if (clickPearlCheck != null) {
            clickPearlCheck.clear();
        }
        if (fakeHitCheck != null) {
            fakeHitCheck.clear();
        }
        if (aimACheck != null) {
            aimACheck.clear();
        }
        if (aimBCheck != null) {
            aimBCheck.clear();
        }
        if (aimCCheck != null) {
            aimCCheck.clear();
        }
        if (invHitCheck != null) {
            invHitCheck.clear();
        }
        if (aimAiCheck != null) {
            aimAiCheck.clear();
        }
        if (alertManager != null) {
            alertManager.clear();
        }

        // Clear references so /cwguard reload can rebuild only enabled checks.
        alertManager = null;
        hologramManager = null;
        violationInfoMenu = null;
        airStuckCheck = null;
        noFallCheck = null;
        noWebCheck = null;
        baritoneMiningCheck = null;
        baritoneBCheck = null;
        baritoneCCheck = null;
        noSlowCheck = null;
        wallHitCheck = null;
        reachCheck = null;
        velocityCheck = null;
        clickPearlCheck = null;
        fakeHitCheck = null;
        aimACheck = null;
        aimBCheck = null;
        aimCCheck = null;
        invHitCheck = null;
        aimAiCheck = null;
        packetCheckManager = null;
        packetEventsHook = null;
    }
}
