package dev.tsfgac.checks.airstuck;

import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;

import java.util.HashMap;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * Paper-facing adapter for AirStuck evidence collection.
 *
 * Important: a candidate is not a violation. This first milestone deliberately
 * has no VL, setback, kick, or ban path.
 */
public final class AirStuckCheck {

    private final JavaPlugin plugin;
    private final int minimumSamples;
    private final double verticalDeltaEpsilon;
    private final double minimumHorizontalDelta;
    private final boolean debugCandidates;

    private final Map<UUID, AirStuckEvidenceTracker> trackers = new HashMap<>();

    public AirStuckCheck(
            JavaPlugin plugin,
            int minimumSamples,
            double verticalDeltaEpsilon,
            double minimumHorizontalDelta,
            boolean debugCandidates
    ) {
        this.plugin = plugin;
        this.minimumSamples = minimumSamples;
        this.verticalDeltaEpsilon = verticalDeltaEpsilon;
        this.minimumHorizontalDelta = minimumHorizontalDelta;
        this.debugCandidates = debugCandidates;
    }

    public void handleMovement(
            Player player,
            double deltaX,
            double deltaY,
            double deltaZ
    ) {
        AirStuckEvidenceTracker tracker = trackers.computeIfAbsent(
                player.getUniqueId(),
                ignored -> newTracker()
        );

        boolean eligible = isEligible(player);
        // Fall distance is server-maintained context. We avoid Player#isOnGround(),
        // which Paper documents as client-controlled and unreliable.
        boolean hasFallDistanceEvidence = player.getFallDistance() > 0.0F;

        OptionalInt candidate = tracker.observe(
                deltaX,
                deltaY,
                deltaZ,
                hasFallDistanceEvidence,
                eligible
        );

        if (candidate.isPresent() && debugCandidates) {
            plugin.getLogger().info(
                    "[AirStuck candidate] player=" + player.getName()
                            + " samples=" + candidate.getAsInt()
                            + " fallDistance=" + player.getFallDistance()
                            + " (diagnostic only; not a violation)"
            );
        }
    }

    public void reset(Player player) {
        AirStuckEvidenceTracker tracker = trackers.get(player.getUniqueId());
        if (tracker != null) {
            tracker.reset();
        }
    }

    public void remove(Player player) {
        trackers.remove(player.getUniqueId());
    }

    public void clear() {
        trackers.clear();
    }

    private AirStuckEvidenceTracker newTracker() {
        return new AirStuckEvidenceTracker(
                minimumSamples,
                verticalDeltaEpsilon,
                minimumHorizontalDelta
        );
    }

    private boolean isEligible(Player player) {
        GameMode gameMode = player.getGameMode();

        if (gameMode == GameMode.CREATIVE || gameMode == GameMode.SPECTATOR) {
            return false;
        }

        if (player.isDead()
                || player.getAllowFlight()
                || player.isFlying()
                || player.isGliding()
                || player.isSwimming()
                || player.isRiptiding()
                || player.isInsideVehicle()
                || player.isInWater()
                || player.isInLava()
                || !player.hasGravity()) {
            return false;
        }

        // These effects intentionally make the sample inconclusive for now.
        // A later physics model can account for their exact motion instead.
        return !player.hasPotionEffect(PotionEffectType.LEVITATION)
                && !player.hasPotionEffect(PotionEffectType.SLOW_FALLING);
    }
}
