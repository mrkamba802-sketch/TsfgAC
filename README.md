# CWguard

CWguard is an experimental server-side anti-cheat plugin by **ClacyWorld** for Paper-compatible Minecraft servers.

## Current milestone

- Plugin name: `CWguard`
- Plugin author: `ClacyWorld`
- Packet layer: **PacketEvents 2.14.0** (`packetevents-spigot`)
- Implemented checks: `AirStuck`, `NoFall`, `NoWeb`, `NoSlow`, `WallHit`, `Reach`, `Velocity`, `ClickPearl`, `FakeHit`, `Baritone-A`, `Baritone-B`, `Baritone-C`, `Aim-A`, `Aim-B`, `Aim-C`, `Aim AI`, `InvHit`
- Staff alerts are configurable and rate-limited per player + check (default: 3 seconds); `{details}` shows check-specific measurements.
- Every violation count is queued and sent in order: x1, x2, x3, x4; counts are not coalesced.
- AirStuck can return a flagged player to the last server-confirmed grounded position.
- NoFall has a configurable rise/descent correction and applies fall-source damage after a confirmed landing.
- NoWeb rolls back confirmed excessive movement to the last safe position before the cobweb and rate-limits its alerts.
- NoSlow models item-use slowdown, retained momentum, surface friction, Speed effects, sprint/jump movement, and finite hit/explosion impulses; alerts include observed and allowed speed.
- Velocity checks grounded direct-melee knockback and tests the full width/height of the expected knockback path for nearby block collisions; obstructed responses are excluded rather than counted as AntiKnockback evidence. It requires eight repeated near-zero responses and is alert-only.
- ClickPearl cancels suspicious PacketEvents use attempts and validates player-fired pearl launches. All alert paths share a per-player cooldown (at least five seconds and longer than the global alert queue interval), so repeated attempts cannot build an endless delayed alert backlog; offhand use is allowed by default.
- FakeHit has a 15–20% random spawn chance after a melee attack and uses one visible client-only player that follows the attacker for five seconds by default.
- Reach cancels out-of-range melee damage using the effective entity-interaction range and alerts after repeated suspicious attempts, including measured/allowed distance.
- FakeHit alerts include the decoy name, approximate client-side hitbox distance, spawn source, and age.
- Aim-A includes GCD rotation-grid consistency and repeated target-centred SNAP analysis; GCD blocks the next melee hit after confirmation, while SNAP blocks the hit that confirms its repeated evidence.
- Aim-B analyses recent camera turns at attack time and looks for repeated, unusually even angular speed and direction while converging on a living target; it cancels the hit that confirms the required evidence.
- Aim-C analyses PacketEvents yaw/pitch time series for repeated target-relative sinusoidal corrections, rapid direction reversals (jitter), and near-constant initial turn speed without a measurable ramp-up. Patterns are confirmed over repeated attack windows and targets; the confirming attack is cancelled.
- InvHit cancels melee attack packets while a server-opened GUI is active. The player's own inventory is observable after its first window-0 click until its close packet.

## Dependencies

CWguard declares PacketEvents as a required runtime plugin dependency. Install PacketEvents 2.x (the build currently targets 2.14.0) on the server before installing CWguard. The library is marked `provided` in Maven and is not shaded into the CWguard JAR.

## Build

Requirements: JDK 21+ and Maven 3.9+.

```bash
mvn clean verify
```

The plugin JAR is created under `target/CWguard-1.0.0.jar`.

## Downloads

The repository keeps the built plugin and a separate Java source archive in `dist/`:

- [CWguard plugin JAR](dist/CWguard-1.0.0.jar)
- [CWguard Java sources JAR](dist/CWguard-1.0.0-sources.jar)

The full editable project source (including Maven configuration, resources, and tests) remains in `src/`. On successful pushes to `work/movement-foundation`, GitHub Actions refreshes the distributable files automatically after the Java 21/25 verification matrix passes.

## Installation

1. Install PacketEvents 2.x into the server's `plugins` directory.
2. Build CWguard with Maven.
3. Place the CWguard JAR in the server's `plugins` directory.
4. Start the server once to generate `plugins/CWguard/config.yml`.
5. Edit the configuration and restart the server.

Grant staff alert permission with:

```
/lp group admin permission set cwguard.alerts true
```

The default config already enables alerts for operators.

Manual FakeHit testing (requires `cwguard.admin`):

```text
/cwguard spawn bot 1s
/cwguard spawn bot 5m
/cwguard spawn bot <ник> 5m
```

The command creates one visible client-only bot for the selected online player. Use `/cwguard spawn bot <duration>` to spawn it for yourself, or `/cwguard spawn bot <player> [duration]` to spawn it for another player (duration omitted means the configured lifetime). Valid units are `s`, `m`, and `h` (maximum seven days). Console can use the player-name form. An active bot cannot be duplicated for the same player.

## Alert format

Default:

```
&8[&bCWguard&8] &f{player} &7→ &c{check} &8| &7VL: &f{violations}
```

Placeholders:
- `{player}` — player name
- `{check}` — check name (including Aim-A subcheck where applicable)
- `{violations}` — current count for this player/check

Each occurrence is delivered separately in order. With the default 3-second interval, x1 is immediate, x2 follows after 3 seconds, x3 after another 3 seconds, and so on. The queue is per player + check.

## Implemented checks

### AirStuck

AirStuck consumes PacketEvents movement packets, Minecraft 1.21.2+ `CLIENT_TICK_END`, and `PLAYER_INPUT` updates, then combines them with server-side collision/context checks. The Air subcheck looks for frozen movement while unsupported after falling evidence. The Ground subcheck checks client/server ground-state disagreement, missing position heartbeats while the client continues ticking, and sustained directional input without corresponding position updates when server collision shapes confirm a clear path. Rotation-only packets do not reset the position heartbeat. Ground mode only alerts and never teleports the player. The Air subcheck can return a confirmed player to the last server-confirmed grounded position from the current jump. These are experimental heuristics; a module that leaves the same packets and movement on the wire is not detectable server-side, so the exact client module should still be verified on a staging server.

### NoFall

NoFall inspects repeated client-reported `onGround=true` claims during a server-observed fall. A flag requires sufficient downward travel, consecutive claims on separate server ticks, and no server-side collision support at the reported packet position.

The check has exemptions for legitimate movement and fall-mitigation contexts, including water/liquids, cobwebs, slime blocks, honey blocks, beds, hay blocks, powder snow, scaffolding, slow falling, levitation, vehicles, gliding, riptide, teleportation, and velocity events. Server-side velocity changes receive a configurable grace period and reset fall evidence.

When enabled, NoFall uses a configurable correction sequence after a flag and applies a Bukkit fall damage source only after a detected landing on a normal surface. Review the punishment settings and test them on a staging server before enabling them on a live server.

### NoWeb

NoWeb measures the swept player bounding box between server movement events, so it can detect a fast traversal even when the player ends the movement event outside the cobweb. Horizontal limits use the effective movement-speed attribute, which includes vanilla Speed potion levels and other legitimate attribute modifiers. Elytra gliding, riptide, vehicles, flight, teleportation (including pearl teleports), liquids, climbing, and externally applied velocity are treated as exemptions or grace contexts. A confirmed bypass is rolled back to the last safe position before the web. First-contact momentum has a wider allowance, ordinary movement inside webs is ignored, and queued NoWeb alerts are cleared when movement becomes legitimate again.

### ClickPearl

ClickPearl checks for quick pearl swapping. A main-hand use is cancelled when a pearl-related inventory click happened in the previous 150 ms, and PacketEvents cancels a main-hand use packet when a pearl hotbar slot was selected less than 50 ms earlier. Outside those short windows, a legitimate throw is allowed immediately when both `PlayerInteractEvent` and the live server inventory confirm a pearl in the actual hand. Offhand use remains allowed when configured. A player-fired `EnderPearl` still needs a short-lived authorization from that validated interaction; otherwise `ProjectileLaunchEvent` cancels it. All violation sources share a per-player alert cooldown that is at least five seconds and longer than the global alert queue interval, so rapid repeated attempts are coalesced instead of creating delayed alerts. These packet-sequence checks are best-effort and should be tested against the specific client/mod.

## Aim-A

Aim-A analyses incoming rotation packets. GCD evaluates whether a rolling series of yaw/pitch deltas fits a plausible vanilla mouse sensitivity quantum. Its defaults now evaluate from 36 samples, every 8 new samples, and flag after two consecutive low-fit windows. SNAP looks for repeated large turns followed shortly by attacks that land very close to a real living target; it requires multiple events and distinct targets. GCD and SNAP use separate alert counters and appear as `Aim-A (GCD)` and `Aim-A (SNAP)`. They are alert-only heuristics and need calibration with ordinary players, different input devices, latency, and aim-assist test clients before any punishment is considered.

### Aim-B

Aim-B checks the recent camera-rotation path only when the player attacks a living target. It compares angular speed between rotation packets, direction consistency, and whether the camera converged toward the attacked target. A single smooth turn is not enough: the default requires four suspicious attack-synchronised observations in a ten-second evidence window. This is an experimental heuristic; ordinary players can track smoothly too, so validate its thresholds on a staging server before using alerts for staff decisions or any punishment.

### Aim-C

Aim-C analyses PacketEvents rotation samples captured shortly before melee attacks. Unlike Aim-A SNAP, it does not depend on one large rotation packet; unlike Aim-B, it looks at a short sequence of small corrections. A candidate must show a meaningful initial aim error, repeated small steps, a highly monotonic reduction in angular error, and very small final error. The default requires three qualifying attacks across at least two distinct targets inside an eight-second window. Only the attack that confirms the repeated evidence is cancelled. This is an experimental heuristic and must be calibrated against ordinary players, different mouse sensitivities, latency, and aim-assist test clients.

### Aim AI

Aim AI is an independent supervised k-nearest-neighbours classifier. Start data collection with /cwguard start cheat <player> or /cwguard start legit <player>. By default it collects 60 successful PvP melee hits for CHEAT or 80 for LEGIT. Only player-versus-player melee hits are used; hits against mobs, NPCs, item frames, and other non-player entities are excluded so PvP data is not mixed with unrelated combat. Cancelled hits, zero-damage hits, projectile damage, and non-melee damage are not counted.

Rotation packets are kept in a short in-memory buffer and are not classified on their own. A feature vector is extracted only for a successful direct PvP melee hit. The v2 feature set contains 16 values: the original seven rotation/aim descriptors, packet angular speed, peak speed, speed variation, angular acceleration, average packet interval, plus same-target angular motion, camera/target tracking alignment, aim-error change between attacks, and a flag indicating whether a valid target history was available. Target history is kept only in memory, is limited to the last eight targets per attacker, and expires after five seconds.

Training data is saved locally in plugins/CWguard/aim-ai/training-data.yml under data-v3. Each row stores the attacker's UUID with its feature vector so that all examples from one player stay in the same data group. Old v1/v2 samples remain in the YAML file but are not loaded into v3 because those rows do not contain the player grouping needed for an independent test.

The default player holdout is 20% (configurable with aim-ai.validation.holdout-percent). A deterministic group split reserves complete players for validation; those players are excluded from the live KNN model. At least two distinct CHEAT players and two distinct LEGIT players are required before independent metrics can be calculated. Until that is possible, the model may train on all available samples but validation metrics are explicitly marked unavailable, not estimated from training data. Once a holdout can be formed, the model trains only on the remaining players; its minimum CHEAT/LEGIT training-sample requirements apply to that training portion.

Use /cwguard ai validate to inspect the independent results: Accuracy, Precision, Recall, F1, false-positive rate, and the TP/FP/TN/FN counts. These metrics are calculated per hit at the configured score threshold; they are not a calibrated probability or a player-level ban decision. /cwguard ai info also shows the current validation status. The validation threshold defaults to the medium detection score. Adding new labelled players can change which deterministic groups are reserved, so compare reported metrics only for a fixed dataset snapshot.

The displayed live score is the percentage of nearest neighbours labelled CHEAT, not a calibrated probability. A confirmed suspicion cancels PvP attacks for the configured attack-cancel window; the plugin does not automatically kick or ban players. /cwguard alerts toggles only the recipient's Aim AI alerts. Operators and players with cwguard.alerts.ai receive them by default; preferences are stored separately under plugins/CWguard/aim-ai/alert-preferences.yml.

As with every heuristic anti-cheat, this experimental model must be evaluated against held-out legitimate and cheat-labelled players with different mouse sensitivities, ping, CPS, and combat styles. A successful build or an in-sample score does not establish real-server detection accuracy.

### InvHit

InvHit cancels incoming melee attack packets while a server-opened container window is active (for example chests, crafting tables, furnaces, anvils, and other server-backed menus). It also tracks the player's own inventory after the first observed click in window id 0, ending that state when the close-window packet arrives. **Protocol limitation:** in Minecraft 1.21.4 the client does not send an open-screen packet when the player presses E to open their own inventory. Therefore a server-only check cannot know that this local screen has opened until a click in window 0 is observed. Container screens opened by the server are tracked from their open packet.

### Velocity

Velocity is a deliberately conservative, alert-only AntiKnockback heuristic. It only evaluates grounded direct melee hits, waits three server ticks, and treats any horizontal displacement above 0.08 blocks in any direction as inconclusive. Before treating a near-zero response as suspicious, it ray-traces nine paths spanning the player's approximate width and height in the knockback direction. If a nearby block intersects the swept hitbox before the expected displacement, the sample is discarded and prior evidence is reset. It still requires eight near-zero directional responses in a 20-second window. Validate on a staging server with latency, sprinting, knockback enchantments, knockback resistance, and custom combat plugins before relying on alerts.

## Baritone-A [PacketEvents]

Baritone-A is driven by incoming PacketEvents packets. It tracks player rotation and the `PLAYER_DIGGING` START, ABORT and STOP actions; it does not depend on Bukkit block-damage or block-break callbacks. It initializes camera state for players already online, and can still build a cadence from completed STOP packets when a client omits the matching START. Four completed targets are evaluated for regular cadence, a repeated horizontal straight-line direction with stable yaw, or repeated right-angle turns. Predominantly vertical routes are excluded. ABORT removes only the pending target and does not erase completed evidence. On confirmation, the STOP packet that completes the pattern is cancelled, followed by a three-second lock on further digging and block-placement packets. Packet-only detection remains a heuristic and needs staging-server calibration.

## Baritone-B [PacketEvents]

Baritone-B is a separate alert-only mining heuristic. It analyses PacketEvents START/ABORT/STOP sequences and requires a long horizontal sequence with repeatable break timing, regular target cadence, and almost no camera rotation. It now seeds the current view for already-online players and can evaluate STOP-only clients by using a bounded synthetic start time when START is omitted. A vertical shaft, changing camera direction, or variable mining time is not sufficient evidence. Baritone-B never cancels mining packets; validate its thresholds against ordinary players, tools, enchantments, ping, and server load before using its alerts for enforcement.

### Baritone-C [Bukkit events]

Baritone-C is an independent, alert-only check based on successful `BlockBreakEvent` events. It does not need to pair client START/STOP packets. The default signature requires eight unique blocks of the same material, a mostly straight three-dimensional route, highly repeatable break intervals, and almost unchanged camera direction inside a 20-second evidence window. This can cover clients whose packet sequence is not useful to A/B; it is still a behavioural heuristic, not proof of automation. Calibrate with ordinary mining, Efficiency tools, Haste, different block types, and server performance before using alerts for enforcement.

## NoSlow

NoSlow samples horizontal movement once per server tick while the player has an active item. It compares observed movement with friction-decayed momentum plus a small item-use acceleration allowance. The effective `MOVEMENT_SPEED` attribute includes active Speed potion modifiers and other legitimate attribute changes. Sprinting and airborne/jump movement receive small configurable multipliers. Ice, packed ice, frosted ice, and blue ice use their own slipperiness in the momentum model rather than disabling the check. Server velocity events (such as knockback or explosion impulses) seed a finite, friction-decayed motion model; they do not grant a blanket bypass. A violation requires consistent excess movement over multiple ticks and only sends a staff alert.

## Packet check architecture

AirStuck and NoFall implement `PacketCheck` and are registered through the central `PacketCheckManager`, which is itself registered with PacketEvents. Packet callbacks run on PacketEvents' packet-processing thread. The central dispatcher forwards both incoming and outgoing packets; checks update thread-safe packet-derived state there, while Bukkit world/player APIs and alert delivery remain on the server thread. Bukkit world/player APIs are queried later on the server thread.

NoWeb uses Bukkit's server-side movement events and collision context instead of PacketEvents.
NoSlow uses a one-tick server-side movement sampler and Bukkit's active-item, attribute, block-friction, and velocity-event APIs.

Planned checks:
- Criticals
- BadDig
- VoidClip
- Motion

## Compatibility

The project compiles against the Paper 1.21.4 API and emits Java 21 bytecode. PacketEvents 2.14.0 lists Minecraft 26.3 support, but the complete CWguard plugin must still be runtime-tested on every claimed Paper/Purpur version. Use the Java runtime required by the specific Paper build.

## Important

This is an experimental anti-cheat. AirStuck, NoFall, NoWeb, and NoSlow require staging-server testing with ordinary movement, latency, high load, special blocks, custom server mechanics, and plugins that modify velocity or player position. Do not use alerts as the sole basis for punishment.
