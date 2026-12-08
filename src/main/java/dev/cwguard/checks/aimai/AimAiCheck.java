package dev.cwguard.checks.aimai;

import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import dev.cwguard.checks.PacketCheck;
import dev.cwguard.alerts.AlertManager;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Independent supervised Aim AI.
 *
 * Rotation packets are only buffered. Feature extraction and classification run
 * exclusively after successful direct melee damage to an entity.
 */
public final class AimAiCheck implements PacketCheck, Listener {
    private static final String AI_ALERT_PERMISSION = "cwguard.alerts.ai";
    private static final String DEFAULT_ALERT_FORMAT = "&b[CWAC] &8—> &c[AIM-AI] &8| &f{player} &8| {percent}%";
    private static final String DEFAULT_LOW_ALERT_COLOR = "&a";
    private static final String DEFAULT_MEDIUM_ALERT_COLOR = "&e";
    private static final String DEFAULT_HIGH_ALERT_COLOR = "&c";
    private static final int MAX_ROTATION_SAMPLES = 48;
    private static final int K_NEAREST_NEIGHBORS = 7;
    private static final long ROTATION_WINDOW_NANOS = 500_000_000L;

    private final JavaPlugin plugin;
    private final AlertManager alerts;
    private final int cheatTrainingHits;
    private final int legitTrainingHits;
    private final int maximumSamplesPerClass;
    private final int validationHoldoutPercent;
    private final int mediumScore;
    private final int highScore;
    private final int mediumEvidence;
    private final int highEvidence;
    private final long evidenceWindowNanos;
    private final long attackCancelNanos;
    private final long alertCooldownNanos;
    private final boolean alertsEnabled;
    private final String alertFormat;
    private final String lowAlertColor;
    private final String mediumAlertColor;
    private final String highAlertColor;

    private final File trainingFile;
    private final File alertPreferencesFile;
    private final Map<UUID, RotationState> rotationStates = new ConcurrentHashMap<>();
    // Accessed only from Bukkit's server thread; each attacker keeps a small,
    // short-lived history for the last few PvP targets.
    private final Map<UUID, LinkedHashMap<UUID, TargetObservation>> targetHistories =
            new HashMap<>();
    private final Map<UUID, TrainingSession> trainingSessions = new ConcurrentHashMap<>();
    private final Map<UUID, DetectionState> detectionStates = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastAlertNanos = new ConcurrentHashMap<>();
    private final Map<UUID, Long> attackBlockUntilNanos = new ConcurrentHashMap<>();
    private final List<AimAiValidation.Sample> cheatSamples = new ArrayList<>();
    private final List<AimAiValidation.Sample> legitSamples = new ArrayList<>();
    private final java.util.Set<UUID> disabledAlertRecipients =
            ConcurrentHashMap.newKeySet();

    private volatile AimAiMath.Model model;
    private volatile AimAiValidation.Result validationResult;
    private volatile boolean active = true;

    public AimAiCheck(JavaPlugin plugin, ConfigurationSection config) {
        this(plugin, config, null);
    }

    public AimAiCheck(JavaPlugin plugin, ConfigurationSection config, AlertManager alerts) {
        this.plugin = plugin;
        this.alerts = alerts;
        this.cheatTrainingHits = clamp(config.getInt("training.cheat-hits", 60), 60, 1000);
        this.legitTrainingHits = clamp(config.getInt("training.legit-hits", 80), 80, 1000);
        this.maximumSamplesPerClass = clamp(
                config.getInt("training.maximum-samples-per-class", 2000),
                Math.max(200, Math.max(cheatTrainingHits, legitTrainingHits)), 10_000);
        this.validationHoldoutPercent = clamp(
                config.getInt("validation.holdout-percent", 20), 5, 40);
        this.mediumScore = clamp(config.getInt("detection.medium-score", 70), 50, 100);
        this.highScore = clamp(config.getInt("detection.high-score", 85),
                mediumScore, 100);
        this.mediumEvidence = clamp(config.getInt("detection.medium-evidence", 4), 2, 20);
        this.highEvidence = clamp(config.getInt("detection.high-evidence", 8),
                mediumEvidence, 40);
        this.evidenceWindowNanos = millisToNanos(clamp(
                config.getInt("detection.evidence-window-ms", 10_000), 2000, 60_000));
        this.attackCancelNanos = millisToNanos(clamp(
                config.getInt("detection.attack-cancel-ms", 3000), 500, 10_000));
        this.alertCooldownNanos = millisToNanos(clamp(
                config.getInt("alerts.cooldown-ms", 5000), 1000, 60_000));
        this.alertsEnabled = config.getBoolean("alerts.enabled", true);
        String configuredAlertFormat = config.getString("alerts.format", DEFAULT_ALERT_FORMAT);
        this.alertFormat = configuredAlertFormat == null || configuredAlertFormat.isBlank()
                ? DEFAULT_ALERT_FORMAT : configuredAlertFormat;
        this.lowAlertColor = normalizeColor(
                config.getString("alerts.colors.low", DEFAULT_LOW_ALERT_COLOR),
                DEFAULT_LOW_ALERT_COLOR);
        this.mediumAlertColor = normalizeColor(
                config.getString("alerts.colors.medium", DEFAULT_MEDIUM_ALERT_COLOR),
                DEFAULT_MEDIUM_ALERT_COLOR);
        this.highAlertColor = normalizeColor(
                config.getString("alerts.colors.high", DEFAULT_HIGH_ALERT_COLOR),
                DEFAULT_HIGH_ALERT_COLOR);

        String configuredDataFile = config.getString("data-file",
                "aim-ai/training-data.yml");
        this.trainingFile = new File(plugin.getDataFolder(), configuredDataFile);
        this.alertPreferencesFile = new File(plugin.getDataFolder(),
                "aim-ai/alert-preferences.yml");

        loadTrainingData();
        loadAlertPreferences();
        rebuildModel();
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (!active) {
            return;
        }

        // Minecraft 1.8–1.21.11 sends attacks and entity interactions in the
        // same packet. Cancel ATTACK only; right-click interactions remain usable.
        if (event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
            UUID playerId = event.getUser().getUUID();
            if (playerId != null) {
                WrapperPlayClientInteractEntity interaction =
                        new WrapperPlayClientInteractEntity(event);
                if (interaction.getAction()
                        == WrapperPlayClientInteractEntity.InteractAction.ATTACK
                        && isAttackBlocked(playerId, System.nanoTime())) {
                    event.setCancelled(true);
                }
            }
            return;
        }

        if (!WrapperPlayClientPlayerFlying.isFlying(event.getPacketType())) {
            return;
        }

        WrapperPlayClientPlayerFlying packet = new WrapperPlayClientPlayerFlying(event);
        if (!packet.hasRotationChanged()) {
            return;
        }

        com.github.retrooper.packetevents.protocol.world.Location location =
                packet.getLocation();
        if (location == null || !Float.isFinite(location.getYaw())
                || !Float.isFinite(location.getPitch())
                || location.getPitch() < -90.0f || location.getPitch() > 90.0f) {
            return;
        }

        UUID playerId = event.getUser().getUUID();
        if (playerId == null) {
            return;
        }

        long now = System.nanoTime();
        RotationState state = rotationStates.computeIfAbsent(playerId,
                ignored -> new RotationState());
        synchronized (state) {
            if (state.hasRotation) {
                double yawDelta = AimAiMath.wrapDegrees(location.getYaw() - state.lastYaw);
                double pitchDelta = location.getPitch() - state.lastPitch;
                if (Math.hypot(yawDelta, pitchDelta) < 0.001) {
                    state.lastYaw = location.getYaw();
                    state.lastPitch = location.getPitch();
                    return;
                }
            } else {
                state.hasRotation = true;
            }

            state.lastYaw = location.getYaw();
            state.lastPitch = location.getPitch();
            state.samples.addLast(new AimAiMath.RotationSample(
                    location.getYaw(), location.getPitch(), now));
            pruneRotationSamples(state, now);
        }
    }

    /**
     * A melee hit remains valid aim evidence even if absorption hearts or
     * another damage modifier reduce the health damage to zero. Use the
     * pre-modifier damage amount; cancelled events are already ignored above.
     */
    static boolean hasPositiveBaseDamage(double baseDamage) {
        return Double.isFinite(baseDamage) && baseDamage > 0.0;
    }

    /**
     * Aim AI is trained and evaluated only on player-versus-player melee hits.
     * This keeps PvP aim samples separate from mob and utility-entity combat.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSuccessfulMeleeHit(EntityDamageByEntityEvent event) {
        if (!active || !(event.getDamager() instanceof Player attacker)
                || !hasPositiveBaseDamage(event.getDamage())
                || (event.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK
                && event.getCause() != EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK)) {
            return;
        }

        if (!(event.getEntity() instanceof Player target)
                || target.getUniqueId().equals(attacker.getUniqueId())
                || !target.getWorld().equals(attacker.getWorld())) {
            return;
        }

        double[] features = extractFeatures(attacker, target);
        UUID attackerId = attacker.getUniqueId();
        TrainingSession session = trainingSessions.get(attackerId);
        if (session != null) {
            recordTrainingHit(attacker, session, features, "PLAYER");
            return;
        }

        long now = System.nanoTime();
        if (isAttackBlocked(attackerId, now)) {
            event.setCancelled(true);
            return;
        }

        AimAiMath.Model currentModel = model;
        if (currentModel != null && updateDetection(attacker, currentModel.scoreCheat(features))) {
            attackBlockUntilNanos.put(attackerId, now + attackCancelNanos);
            if (alerts != null) {
                alerts.recordViolationSilently(attacker, "AIM-AI");
            }
            event.setCancelled(true);
        }
    }

    private boolean isAttackBlocked(UUID playerId, long nowNanos) {
        Long until = attackBlockUntilNanos.get(playerId);
        if (!shouldCancelAttackPacket(true, until, nowNanos)) {
            if (until != null && nowNanos >= until) {
                attackBlockUntilNanos.remove(playerId, until);
            }
            return false;
        }
        return true;
    }

    static boolean shouldCancelAttackPacket(boolean attackAction,
                                             Long blockedUntilNanos,
                                             long nowNanos) {
        return attackAction && blockedUntilNanos != null && blockedUntilNanos > nowNanos;
    }

    private double[] extractFeatures(Player attacker, Player target) {
        long now = System.nanoTime();
        List<AimAiMath.RotationSample> samples = new ArrayList<>();
        RotationState state = rotationStates.get(attacker.getUniqueId());
        if (state != null) {
            synchronized (state) {
                pruneRotationSamples(state, now);
                samples.addAll(state.samples);
            }
        }

        Location eye = attacker.getEyeLocation();
        Location camera = attacker.getLocation();
        var box = target.getBoundingBox();
        double dx = box.getCenterX() - eye.getX();
        double dy = box.getCenterY() - eye.getY();
        double dz = box.getCenterZ() - eye.getZ();
        double horizontalDistance = Math.hypot(dx, dz);
        double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double targetPitch = -Math.toDegrees(Math.atan2(dy, horizontalDistance));

        if (samples.isEmpty()) {
            samples.add(new AimAiMath.RotationSample(
                    camera.getYaw(), camera.getPitch(), now));
        }

        double currentAimError = AimAiMath.angularError(
                camera.getYaw(), camera.getPitch(), targetYaw, targetPitch);
        AimAiMath.TargetMotionFeatures targetMotion = observeTargetMotion(
                attacker, target, now, targetYaw, targetPitch,
                camera.getYaw(), camera.getPitch(), currentAimError);
        return AimAiMath.extractFeatures(samples, targetYaw, targetPitch, targetMotion);
    }

    private AimAiMath.TargetMotionFeatures observeTargetMotion(
            Player attacker, Player target, long now,
            double targetYaw, double targetPitch,
            float playerYaw, float playerPitch, double currentAimError) {
        UUID attackerId = attacker.getUniqueId();
        UUID targetId = target.getUniqueId();
        LinkedHashMap<UUID, TargetObservation> history =
                targetHistories.computeIfAbsent(attackerId, ignored -> new LinkedHashMap<>());

        history.values().removeIf(previous ->
                now - previous.timestampNanos() > 5_000_000_000L);

        TargetObservation previous = history.remove(targetId);
        AimAiMath.TargetMotionFeatures result =
                new AimAiMath.TargetMotionFeatures(0.0, 0.0, 0.0, false);

        if (previous != null) {
            long elapsedNanos = now - previous.timestampNanos();
            if (elapsedNanos >= 30_000_000L && elapsedNanos <= 1_500_000_000L) {
                double elapsedSeconds = elapsedNanos / 1_000_000_000.0;
                double targetYawDelta = AimAiMath.wrapDegrees(targetYaw - previous.targetYaw());
                double targetPitchDelta = targetPitch - previous.targetPitch();
                double playerYawDelta = AimAiMath.wrapDegrees(playerYaw - previous.playerYaw());
                double playerPitchDelta = playerPitch - previous.playerPitch();

                double targetTurn = Math.hypot(targetYawDelta, targetPitchDelta);
                double playerTurn = Math.hypot(playerYawDelta, playerPitchDelta);
                double alignment = 0.0;
                if (targetTurn > 0.01 && playerTurn > 0.01) {
                    alignment = (targetYawDelta * playerYawDelta
                            + targetPitchDelta * playerPitchDelta)
                            / (targetTurn * playerTurn);
                    alignment = Math.max(-1.0, Math.min(1.0, alignment));
                }

                double targetAngularSpeed = targetTurn / elapsedSeconds;
                double aimErrorChange = (currentAimError - previous.aimError())
                        / elapsedSeconds;
                result = new AimAiMath.TargetMotionFeatures(
                        Double.isFinite(targetAngularSpeed) ? targetAngularSpeed : 0.0,
                        Double.isFinite(alignment) ? alignment : 0.0,
                        Double.isFinite(aimErrorChange) ? aimErrorChange : 0.0,
                        true);
            }
        }

        history.put(targetId, new TargetObservation(
                targetYaw, targetPitch, playerYaw, playerPitch,
                currentAimError, now));
        while (history.size() > 8) {
            UUID oldestTarget = history.keySet().iterator().next();
            history.remove(oldestTarget);
        }
        return result;
    }

    private void recordTrainingHit(Player attacker, TrainingSession session,
                                   double[] features, String targetType) {
        if (trainingSessions.get(attacker.getUniqueId()) != session) {
            return;
        }

        session.hits++;
        session.samples.add(features);
        session.lastTargetType = targetType;

        if (session.hits % 10 == 0 && session.hits < session.requiredHits) {
            sendToTrainingAudience(session, "&e[Aim AI] &f" + session.playerName
                    + " &7training: &f" + session.hits + "/" + session.requiredHits
                    + " &7successful hits");
        }

        if (session.hits >= session.requiredHits
                && trainingSessions.remove(attacker.getUniqueId(), session)) {
            List<AimAiValidation.Sample> destination = session.label == TrainingLabel.CHEAT
                    ? cheatSamples : legitSamples;
            for (double[] sample : session.samples) {
                destination.add(new AimAiValidation.Sample(
                        session.playerId, sample, session.label == TrainingLabel.CHEAT));
            }
            trimSamples(destination);
            saveTrainingData();
            rebuildModel();

            sendToTrainingAudience(session, "&a[Aim AI] &f" + session.playerName
                    + " &7training complete: &f" + session.label.name()
                    + " &7| Hits: &f" + session.hits
                    + " &7| Last target type: &f" + session.lastTargetType);
            if (model == null) {
                sendToTrainingAudience(session,
                        "&e[Aim AI] &7Waiting for both datasets: CHEAT "
                                + cheatSamples.size() + "/" + cheatTrainingHits
                                + ", LEGIT " + legitSamples.size() + "/" + legitTrainingHits);
            } else {
                sendToTrainingAudience(session,
                        "&a[Aim AI] &7Training data is ready; attack-only detection is active.");
            }
        }
    }

    private boolean updateDetection(Player attacker, int score) {
        long now = System.nanoTime();
        long nowMillis = System.currentTimeMillis();
        UUID playerId = attacker.getUniqueId();
        DetectionState state = detectionStates.computeIfAbsent(playerId,
                ignored -> new DetectionState());

        int level;
        int averageScore;
        boolean newlyDetected;
        boolean detectionActive;
        boolean shouldAlert;
        synchronized (state) {
            while (!state.scores.isEmpty()
                    && now - state.scores.peekFirst().timestampNanos() > evidenceWindowNanos) {
                state.scores.removeFirst();
            }
            if (state.scores.isEmpty()) {
                state.lastLevel = 0;
            }
            if (score >= mediumScore) {
                state.scores.addLast(new ScoredHit(now, score));
            }
            while (state.scores.size() > 40) {
                state.scores.removeFirst();
            }

            int evidenceCount = state.scores.size();
            int scoreSum = 0;
            for (ScoredHit hit : state.scores) {
                scoreSum += hit.score();
            }
            averageScore = evidenceCount == 0 ? score : scoreSum / evidenceCount;

            level = 0;
            if (evidenceCount >= mediumEvidence && averageScore >= mediumScore) {
                level = 1;
            }
            if (evidenceCount >= highEvidence && averageScore >= highScore) {
                level = 2;
            }

            state.lastScore = clamp(score, 0, 100);
            state.lastAverageScore = clamp(averageScore, 0, 100);
            state.lastEvidenceCount = evidenceCount;
            state.lastEvaluatedAtMillis = nowMillis;
            detectionActive = isDetectionActive(level);
            if (!detectionActive) {
                return false;
            }

            newlyDetected = isNewDetection(level, state.lastLevel);
            if (newlyDetected) {
                state.lastDetectedAtMillis = nowMillis;
            }
            state.lastLevel = Math.max(state.lastLevel, level);

            Long lastAlert = lastAlertNanos.get(playerId);
            shouldAlert = lastAlert == null || now - lastAlert >= alertCooldownNanos;
            if (shouldAlert) {
                lastAlertNanos.put(playerId, now);
            }
        }

        if (shouldAlert) {
            sendAiAlert(attacker, averageScore);
        }
        // Keep refreshing the packet-level attack lock for every hit while
        // the rolling evidence window still confirms the player. A detection
        // level does not need to increase again to remain actionable.
        return detectionActive;
    }

    static boolean isDetectionActive(int detectionLevel) {
        return detectionLevel > 0;
    }

    static boolean isNewDetection(int currentLevel, int previousLevel) {
        return currentLevel > previousLevel;
    }

    private void sendAiAlert(Player offender, int score) {
        if (!alertsEnabled) {
            return;
        }
        String percentColor = resolveAlertPercentColor(
                score, highScore, lowAlertColor, mediumAlertColor, highAlertColor);
        String message = formatAlertMessage(
                alertFormat, "AIM-AI", offender.getName(), score, percentColor);

        for (Player recipient : Bukkit.getOnlinePlayers()) {
            UUID recipientId = recipient.getUniqueId();
            if (!(recipient.isOp() || recipient.hasPermission(AI_ALERT_PERMISSION))
                    || disabledAlertRecipients.contains(recipientId)) {
                continue;
            }
            recipient.sendMessage(message);
        }
    }

    static String formatAlertMessage(String format, String checkName,
                                     String playerName, int percent) {
        return formatAlertMessage(format, checkName, playerName, percent,
                DEFAULT_MEDIUM_ALERT_COLOR);
    }

    static String formatAlertMessage(String format, String checkName,
                                     String playerName, int percent,
                                     String percentColor) {
        String template = format == null || format.isBlank()
                ? DEFAULT_ALERT_FORMAT : format;
        String resolvedColor = normalizeColor(percentColor, DEFAULT_MEDIUM_ALERT_COLOR);
        String expanded = template
                .replace("{check}", checkName)
                .replace("{player}", playerName)
                .replace("{percent}", resolvedColor + Integer.toString(clamp(percent, 0, 100)));
        return ChatColor.translateAlternateColorCodes('&', expanded);
    }

    static String resolveAlertPercentColor(int percent, int highThreshold,
                                           String lowColor, String mediumColor, String highColor) {
        int boundedPercent = clamp(percent, 0, 100);
        if (boundedPercent <= 40) {
            return normalizeColor(lowColor, DEFAULT_LOW_ALERT_COLOR);
        }
        return boundedPercent >= clamp(highThreshold, 0, 100)
                ? normalizeColor(highColor, DEFAULT_HIGH_ALERT_COLOR)
                : normalizeColor(mediumColor, DEFAULT_MEDIUM_ALERT_COLOR);
    }

    public boolean startTraining(Player target, TrainingLabel label,
                                 CommandSender requester) {
        if (!active || trainingSessions.containsKey(target.getUniqueId())) {
            return false;
        }
        int requiredHits = label == TrainingLabel.CHEAT
                ? cheatTrainingHits : legitTrainingHits;
        TrainingSession session = new TrainingSession(
                target.getUniqueId(), target.getName(), label, requiredHits, requester);
        if (trainingSessions.putIfAbsent(target.getUniqueId(), session) != null) {
            return false;
        }

        sendToTrainingAudience(session, "&a[Aim AI] &7Training started for &f"
                + target.getName() + " &7| Label: &f" + label.name()
                + " &7| Required successful PvP melee hits: &f" + requiredHits);
        target.sendMessage(ChatColor.translateAlternateColorCodes('&',
                "&e[CWguard] &7Your successful player-vs-player melee hits are being sampled for Aim AI training."));
        return true;
    }

    public boolean stopTraining(Player target, CommandSender requester) {
        if (!active) {
            return false;
        }
        TrainingSession session = trainingSessions.remove(target.getUniqueId());
        if (session == null) {
            return false;
        }
        sendToTrainingAudience(session, "&c[Aim AI] &7Training cancelled for &f"
                + session.playerName + " &7| Partial samples discarded: &f"
                + session.hits + "/" + session.requiredHits);
        return true;
    }

    /**
     * Rebuilds the in-memory classifier from all completed, labelled samples.
     * The current data file is saved again, and no server/plugin restart is needed.
     * Partially completed training sessions are deliberately excluded until finished.
     */
    public TrainingResult trainFromCollectedData() {
        if (!active) {
            return new TrainingResult(false, cheatSamples.size(), legitSamples.size(),
                    cheatTrainingHits, legitTrainingHits, model != null);
        }
        rebuildModel();
        saveTrainingData();
        return new TrainingResult(true, cheatSamples.size(), legitSamples.size(),
                cheatTrainingHits, legitTrainingHits, model != null);
    }

    public PlayerAiInfo getPlayerAiInfo(UUID playerId) {
        DetectionState state = detectionStates.get(playerId);
        int score = 0;
        int averageScore = 0;
        int evidenceCount = 0;
        int level = 0;
        long lastDetectedAtMillis = 0L;
        long lastEvaluatedAtMillis = 0L;
        if (state != null) {
            long now = System.nanoTime();
            synchronized (state) {
                while (!state.scores.isEmpty()
                        && now - state.scores.peekFirst().timestampNanos() > evidenceWindowNanos) {
                    state.scores.removeFirst();
                }
                if (state.scores.isEmpty()) {
                    state.lastLevel = 0;
                }
                score = state.lastScore;
                evidenceCount = state.scores.size();
                if (evidenceCount == 0) {
                    averageScore = state.lastScore;
                } else {
                    int scoreSum = 0;
                    for (ScoredHit hit : state.scores) {
                        scoreSum += hit.score();
                    }
                    averageScore = scoreSum / evidenceCount;
                }
                level = state.lastLevel;
                lastDetectedAtMillis = state.lastDetectedAtMillis;
                lastEvaluatedAtMillis = state.lastEvaluatedAtMillis;
            }
        }
        long remainingBlockMillis = 0L;
        Long blockUntil = attackBlockUntilNanos.get(playerId);
        if (blockUntil != null) {
            long remainingNanos = blockUntil - System.nanoTime();
            if (remainingNanos > 0L) {
                remainingBlockMillis = (remainingNanos + 999_999L) / 1_000_000L;
            } else {
                attackBlockUntilNanos.remove(playerId, blockUntil);
            }
        }
        return new PlayerAiInfo(model != null, score, averageScore, evidenceCount,
                level, lastDetectedAtMillis, lastEvaluatedAtMillis, remainingBlockMillis);
    }

    public TrainingStats getTrainingStats() {
        List<TrainingProgress> sessions = new ArrayList<>();
        for (TrainingSession session : trainingSessions.values()) {
            sessions.add(new TrainingProgress(
                    session.playerName, session.label, session.hits, session.requiredHits));
        }
        sessions.sort((left, right) ->
                left.playerName().compareToIgnoreCase(right.playerName()));
        return new TrainingStats(
                cheatSamples.size(),
                legitSamples.size(),
                cheatTrainingHits,
                legitTrainingHits,
                maximumSamplesPerClass,
                model != null,
                sessions
        );
    }

    public boolean toggleAlerts(Player player) {
        if (!active) {
            return false;
        }
        UUID playerId = player.getUniqueId();
        boolean enabled;
        if (disabledAlertRecipients.remove(playerId)) {
            enabled = true;
        } else {
            disabledAlertRecipients.add(playerId);
            enabled = false;
        }
        saveAlertPreferences();
        return enabled;
    }

    private void sendToTrainingAudience(TrainingSession session, String message) {
        String formatted = ChatColor.translateAlternateColorCodes('&',
                "&a[CWguard] " + message);
        session.requester.sendMessage(formatted);
        Player trainee = Bukkit.getPlayer(session.playerId);
        if (trainee != null && !sameSender(session.requester, trainee)) {
            trainee.sendMessage(formatted);
        }
    }

    private boolean sameSender(CommandSender sender, Player player) {
        return sender instanceof Player senderPlayer
                && senderPlayer.getUniqueId().equals(player.getUniqueId());
    }

    private void trimSamples(List<AimAiValidation.Sample> samples) {
        if (samples.size() > maximumSamplesPerClass) {
            samples.subList(0, samples.size() - maximumSamplesPerClass).clear();
        }
    }

    private void rebuildModel() {
        List<AimAiValidation.Sample> allSamples = new ArrayList<>(
                cheatSamples.size() + legitSamples.size());
        allSamples.addAll(cheatSamples);
        allSamples.addAll(legitSamples);

        AimAiValidation.Split split = AimAiValidation.splitByPlayer(
                allSamples, validationHoldoutPercent);
        // Until enough distinct players exist for a valid group holdout, keep
        // detection operational but do not publish in-sample metrics.
        List<AimAiValidation.Sample> trainingSamples = split.available()
                ? split.training() : allSamples;

        List<double[]> trainingCheat = featuresFor(trainingSamples, true);
        List<double[]> trainingLegit = featuresFor(trainingSamples, false);
        if (trainingCheat.size() < cheatTrainingHits
                || trainingLegit.size() < legitTrainingHits) {
            model = null;
            String reason = split.available()
                    ? "После выделения независимых игроков не хватает обучающих образцов."
                    : split.reason();
            validationResult = AimAiValidation.unavailable(reason, split, mediumScore);
            return;
        }

        model = AimAiMath.train(trainingCheat, trainingLegit, K_NEAREST_NEIGHBORS);
        if (model == null) {
            validationResult = AimAiValidation.unavailable(
                    "Не удалось построить классификатор.", split, mediumScore);
            return;
        }

        if (split.available()) {
            validationResult = AimAiValidation.evaluate(model, split, mediumScore);
        } else {
            validationResult = AimAiValidation.unavailable(
                    split.reason(), split, mediumScore);
        }
    }

    private List<double[]> featuresFor(List<AimAiValidation.Sample> samples,
                                       boolean cheat) {
        List<double[]> features = new ArrayList<>();
        for (AimAiValidation.Sample sample : samples) {
            if (sample.cheat() == cheat) {
                features.add(sample.features());
            }
        }
        return features;
    }

    public AimAiValidation.Result getValidationResult() {
        AimAiValidation.Result result = validationResult;
        return result == null
                ? AimAiValidation.unavailable("Проверка ещё не запускалась.", null, mediumScore)
                : result;
    }

    private void loadTrainingData() {
        File parent = trainingFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            plugin.getLogger().warning("Could not create Aim AI data folder: " + parent);
            return;
        }
        FileConfiguration data = YamlConfiguration.loadConfiguration(trainingFile);
        int formatVersion = data.getInt("format-version", 1);
        if (formatVersion == 3) {
            readSamples(data.getStringList("data-v3.cheat"), cheatSamples, true);
            readSamples(data.getStringList("data-v3.legit"), legitSamples, false);
        } else if (data.contains("data-v2.cheat") || data.contains("data-v2.legit")
                || data.contains("data.cheat") || data.contains("data.legit")) {
            plugin.getLogger().info("Aim AI: legacy training samples were preserved but "
                    + "cannot be used for player-independent validation. Collect new CHEAT "
                    + "and LEGIT PvP samples.");
        }
        trimSamples(cheatSamples);
        trimSamples(legitSamples);
    }

    private void readSamples(List<String> encoded,
                             List<AimAiValidation.Sample> destination,
                             boolean cheat) {
        for (String line : encoded) {
            int separator = line.indexOf('|');
            if (separator <= 0 || separator == line.length() - 1) {
                continue;
            }
            try {
                UUID playerId = UUID.fromString(line.substring(0, separator));
                String[] parts = line.substring(separator + 1).split(",");
                if (parts.length != AimAiMath.FEATURE_COUNT) {
                    continue;
                }
                double[] features = new double[parts.length];
                boolean valid = true;
                for (int i = 0; i < parts.length; i++) {
                    features[i] = Double.parseDouble(parts[i]);
                    if (!Double.isFinite(features[i])) {
                        valid = false;
                        break;
                    }
                }
                if (valid) {
                    destination.add(new AimAiValidation.Sample(playerId, features, cheat));
                }
            } catch (IllegalArgumentException ignored) {
                // Invalid UUID or numeric value: skip the damaged row.
            }
        }
    }

    private void saveTrainingData() {
        // Keep legacy v1/v2 sections intact; the v3 schema stores each sample's
        // player UUID so whole players can be reserved for independent testing.
        FileConfiguration data = YamlConfiguration.loadConfiguration(trainingFile);
        data.set("format-version", 3);
        data.set("feature-count", AimAiMath.FEATURE_COUNT);
        data.set("validation.holdout-percent", validationHoldoutPercent);
        data.set("data-v3.cheat", encodeSamples(cheatSamples));
        data.set("data-v3.legit", encodeSamples(legitSamples));
        try {
            File parent = trainingFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("Could not create " + parent);
            }
            data.save(trainingFile);
        } catch (IOException exception) {
            plugin.getLogger().severe("Could not save Aim AI training data: "
                    + exception.getMessage());
        }
    }

    private List<String> encodeSamples(List<AimAiValidation.Sample> samples) {
        List<String> encoded = new ArrayList<>(samples.size());
        for (AimAiValidation.Sample sample : samples) {
            List<String> values = new ArrayList<>(AimAiMath.FEATURE_COUNT);
            for (double value : sample.features()) {
                values.add(String.format(Locale.ROOT, "%.6f", value));
            }
            encoded.add(sample.playerId() + "|" + String.join(",", values));
        }
        return encoded;
    }

    private void loadAlertPreferences() {
        File parent = alertPreferencesFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            plugin.getLogger().warning("Could not create Aim AI preferences folder: " + parent);
            return;
        }
        FileConfiguration preferences =
                YamlConfiguration.loadConfiguration(alertPreferencesFile);
        for (String value : preferences.getStringList("disabled")) {
            try {
                disabledAlertRecipients.add(UUID.fromString(value));
            } catch (IllegalArgumentException ignored) {
                plugin.getLogger().warning("Ignoring invalid Aim AI alert preference UUID.");
            }
        }
    }

    private void saveAlertPreferences() {
        FileConfiguration preferences = new YamlConfiguration();
        List<String> disabled = new ArrayList<>();
        for (UUID playerId : disabledAlertRecipients) {
            disabled.add(playerId.toString());
        }
        Collections.sort(disabled);
        preferences.set("disabled", disabled);
        try {
            File parent = alertPreferencesFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("Could not create " + parent);
            }
            preferences.save(alertPreferencesFile);
        } catch (IOException exception) {
            plugin.getLogger().severe("Could not save Aim AI alert preferences: "
                    + exception.getMessage());
        }
    }

    private void pruneRotationSamples(RotationState state, long now) {
        while (!state.samples.isEmpty()
                && now >= state.samples.peekFirst().timestampNanos()
                && now - state.samples.peekFirst().timestampNanos() > ROTATION_WINDOW_NANOS) {
            state.samples.removeFirst();
        }
        while (state.samples.size() > MAX_ROTATION_SAMPLES) {
            state.samples.removeFirst();
        }
    }

    private void clearTargetHistory(UUID playerId) {
        targetHistories.remove(playerId);
        for (LinkedHashMap<UUID, TargetObservation> history : targetHistories.values()) {
            history.remove(playerId);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (!active) {
            return;
        }
        UUID playerId = event.getPlayer().getUniqueId();
        rotationStates.remove(playerId);
        clearTargetHistory(playerId);
        detectionStates.remove(playerId);
        lastAlertNanos.remove(playerId);
        attackBlockUntilNanos.remove(playerId);
        TrainingSession session = trainingSessions.remove(playerId);
        if (session != null) {
            session.requester.sendMessage(ChatColor.translateAlternateColorCodes('&',
                    "&c[CWguard] [Aim AI] Training stopped: " + session.playerName
                            + " disconnected; partial samples were discarded."));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        if (active) {
            UUID playerId = event.getPlayer().getUniqueId();
            rotationStates.remove(playerId);
            clearTargetHistory(playerId);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (active) {
            UUID playerId = event.getPlayer().getUniqueId();
            rotationStates.remove(playerId);
            clearTargetHistory(playerId);
        }
    }

    public void clear() {
        if (!active) {
            return;
        }
        active = false;
        HandlerList.unregisterAll(this);

        for (TrainingSession session : trainingSessions.values()) {
            session.requester.sendMessage(ChatColor.translateAlternateColorCodes('&',
                    "&c[CWguard] [Aim AI] Training interrupted by plugin shutdown."));
        }
        trainingSessions.clear();
        rotationStates.clear();
        targetHistories.clear();
        detectionStates.clear();
        lastAlertNanos.clear();
        attackBlockUntilNanos.clear();
        disabledAlertRecipients.clear();
        model = null;
    }

    private static String normalizeColor(String color, String fallback) {
        return color == null || color.isBlank() ? fallback : color;
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private static long millisToNanos(int milliseconds) {
        return milliseconds * 1_000_000L;
    }

    public record PlayerAiInfo(
            boolean modelReady,
            int lastScore,
            int averageScore,
            int evidenceCount,
            int detectionLevel,
            long lastDetectedAtMillis,
            long lastEvaluatedAtMillis,
            long attackBlockRemainingMillis
    ) {
    }

    public record TrainingResult(
            boolean active,
            int cheatSamples,
            int legitSamples,
            int requiredCheatSamples,
            int requiredLegitSamples,
            boolean modelReady
    ) {
    }

    public record TrainingStats(
            int savedCheatSamples,
            int savedLegitSamples,
            int requiredCheatSamples,
            int requiredLegitSamples,
            int maximumSamplesPerClass,
            boolean modelReady,
            List<TrainingProgress> activeSessions
    ) {
        public TrainingStats {
            activeSessions = List.copyOf(activeSessions);
        }
    }

    public record TrainingProgress(
            String playerName,
            TrainingLabel label,
            int hits,
            int requiredHits
    ) {
    }

    public enum TrainingLabel {
        CHEAT,
        LEGIT
    }

    private record ScoredHit(long timestampNanos, int score) {
    }

    private static final class RotationState {
        private final ArrayDeque<AimAiMath.RotationSample> samples = new ArrayDeque<>();
        private boolean hasRotation;
        private float lastYaw;
        private float lastPitch;
    }

    private record TargetObservation(
            double targetYaw,
            double targetPitch,
            float playerYaw,
            float playerPitch,
            double aimError,
            long timestampNanos
    ) {
    }

    private static final class DetectionState {
        private final ArrayDeque<ScoredHit> scores = new ArrayDeque<>();
        private int lastLevel;
        private int lastScore;
        private int lastAverageScore;
        private int lastEvidenceCount;
        private long lastDetectedAtMillis;
        private long lastEvaluatedAtMillis;
    }

    private static final class TrainingSession {
        private final UUID playerId;
        private final String playerName;
        private final TrainingLabel label;
        private final int requiredHits;
        private final CommandSender requester;
        private final List<double[]> samples = new ArrayList<>();
        private int hits;
        private String lastTargetType = "UNKNOWN";

        private TrainingSession(UUID playerId, String playerName, TrainingLabel label,
                                int requiredHits, CommandSender requester) {
            this.playerId = playerId;
            this.playerName = playerName;
            this.label = label;
            this.requiredHits = requiredHits;
            this.requester = requester;
        }
    }
}
