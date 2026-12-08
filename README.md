# CWguard

CWguard is an experimental server-side anti-cheat plugin by **ClacyWorld** for Paper-compatible Minecraft servers.

## Current milestone

- Plugin name: `CWguard`
- Plugin author: `ClacyWorld`
- Packet layer: **PacketEvents 2.14.0** (`packetevents-spigot`)
- Implemented checks: `AirStuck`, `NoFall`, `NoWeb`, `NoSlow`, `WallHit`, `FakeHit`
- Staff alerts are configurable and rate-limited per player + check (default: 3 seconds).
- Every violation count is queued and sent in order: x1, x2, x3, x4; counts are not coalesced.
- AirStuck can return a flagged player to the last server-confirmed grounded position.
- NoFall has a configurable rise/descent correction and applies fall-source damage after a confirmed landing.
- NoWeb rolls back confirmed excessive movement to the last safe position before the cobweb and rate-limits its alerts.
- NoSlow models item-use slowdown, retained momentum, surface friction, Speed effects, sprint/jump movement, and finite hit/explosion impulses.
- FakeHit has a 15–20% random spawn chance after a melee attack and uses one visible client-only player that follows the attacker for five seconds by default.
- Aim-A includes GCD rotation-grid consistency and repeated target-centred SNAP analysis. Both use the normal `AlertManager` and are alert-only signals.

## Dependencies

CWguard declares PacketEvents as a required runtime plugin dependency. Install PacketEvents 2.x (the build currently targets 2.14.0) on the server before installing CWguard. The library is marked `provided` in Maven and is not shaded into the CWguard JAR.

## Build

Requirements: JDK 21+ and Maven 3.9+.

```bash
mvn clean verify
```

The plugin JAR is created under `target/CWguard-1.2.0.jar`.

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
/cwguard spawn bot 1h
```

The command creates one visible client-only bot for the command sender. It follows the sender until the requested duration expires; valid units are `s`, `m`, and `h` (maximum seven days). An active bot cannot be duplicated for the same player.

## Alert format

Default:

```
&bCWAC &8» &f{player} &7failed &b{check} &8(x{violations})
```

Placeholders:
- `{player}` — player name
- `{check}` — check name
- `{violations}` — current count for this player/check

Each occurrence is delivered separately in order. With the default 3-second interval, x1 is immediate, x2 follows after 3 seconds, x3 after another 3 seconds, and so on. The queue is per player + check.

## Implemented checks

### AirStuck

AirStuck consumes PacketEvents' player-flying packet family and combines queued packet position samples with server-side collision/context checks. On a confirmed flag, it can return the player to the last server-confirmed grounded position from the current jump. It is an experimental heuristic; test the setback setting on a staging server.

### NoFall

NoFall inspects repeated client-reported `onGround=true` claims during a server-observed fall. A flag requires sufficient downward travel, consecutive claims on separate server ticks, and no server-side collision support at the reported packet position.

The check has exemptions for legitimate movement and fall-mitigation contexts, including water/liquids, cobwebs, slime blocks, honey blocks, beds, hay blocks, powder snow, scaffolding, slow falling, levitation, vehicles, gliding, riptide, teleportation, and velocity events. Server-side velocity changes receive a configurable grace period and reset fall evidence.

When enabled, NoFall uses a configurable correction sequence after a flag and applies a Bukkit fall damage source only after a detected landing on a normal surface. Review the punishment settings and test them on a staging server before enabling them on a live server.

### NoWeb

NoWeb measures the swept player bounding box between server movement events, so it can detect a fast traversal even when the player ends the movement event outside the cobweb. Horizontal limits use the effective movement-speed attribute, which includes vanilla Speed potion levels and other legitimate attribute modifiers. Elytra gliding, riptide, vehicles, flight, teleportation (including pearl teleports), liquids, climbing, and externally applied velocity are treated as exemptions or grace contexts. A confirmed bypass is rolled back to the last safe position before the web. First-contact momentum has a wider allowance, ordinary movement inside webs is ignored, and queued NoWeb alerts are cleared when movement becomes legitimate again.

### Aim-A

Aim-A analyses incoming rotation packets. GCD evaluates whether a rolling series of yaw/pitch deltas fits a plausible vanilla mouse sensitivity quantum and requires repeated low-fit windows before flagging. SNAP looks for repeated large single-packet turns followed shortly by attacks that land very close to a real living target; it requires multiple events and distinct targets. Neither subcheck bans or punishes players, and both share the existing `Aim-A` violation counter and alert format. These are heuristics and must be tuned with ordinary players, different input devices, latency, and aim-assist test clients before being used for punishments.

### NoSlow

NoSlow samples horizontal movement once per server tick while the player has an active item. It compares observed movement with friction-decayed momentum plus a small item-use acceleration allowance. The effective `MOVEMENT_SPEED` attribute includes active Speed potion modifiers and other legitimate attribute changes. Sprinting and airborne/jump movement receive small configurable multipliers. Ice, packed ice, frosted ice, and blue ice use their own slipperiness in the momentum model rather than disabling the check. Server velocity events (such as knockback or explosion impulses) seed a finite, friction-decayed motion model; they do not grant a blanket bypass. A violation requires consistent excess movement over multiple ticks and only sends a staff alert.

## Packet check architecture

AirStuck and NoFall implement `PacketCheck` and are registered through the central `PacketCheckManager`, which is itself registered with PacketEvents. Packet callbacks run on PacketEvents' packet-processing thread; check implementations must only parse packet data and enqueue immutable snapshots there. Bukkit world/player APIs are queried later on the server thread.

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
