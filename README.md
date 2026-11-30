# CWguard

CWguard is an experimental server-side anti-cheat plugin by **ClacyWorld** for Paper-compatible Minecraft servers.

## Current milestone

- Plugin name: `CWguard`
- Plugin author: `ClacyWorld`
- Packet layer: **PacketEvents 2.14.0** (`packetevents-spigot`)
- Implemented checks: `AirStuck`, `NoFall`
- Staff alerts are configurable and rate-limited per player + check (default: 3 seconds).
- Every violation count is queued and sent in order: x1, x2, x3, x4; counts are not coalesced.
- No automatic kicks, setbacks, or bans are implemented.

## Dependencies

CWguard declares PacketEvents as a required runtime plugin dependency. Install PacketEvents 2.x (the build currently targets 2.14.0) on the server before installing CWguard. The library is marked `provided` in Maven and is not shaded into the CWguard JAR.

## Build

Requirements: JDK 21+ and Maven 3.9+.

```bash
mvn clean verify
```

The plugin JAR is created under `target/cwguard-0.1.0-SNAPSHOT.jar`.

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

## Alert format

Default:

```
&bCWAC &8» &f{player} &7—> &c{check} &8(x{violations})
```

Placeholders:
- `{player}` — player name
- `{check}` — check name
- `{violations}` — current count for this player/check

Each occurrence is delivered separately in order. With the default 3-second interval, x1 is immediate, x2 follows after 3 seconds, x3 after another 3 seconds, and so on. The queue is per player + check.

## Implemented checks

### AirStuck

AirStuck consumes PacketEvents' player-flying packet family and combines queued packet position samples with server-side collision/context checks. It is an experimental heuristic and only emits staff alerts.

### NoFall

NoFall inspects repeated client-reported `onGround=true` claims during a server-observed fall. A flag requires sufficient downward travel, consecutive claims on separate server ticks, and no server-side collision support at the reported packet position.

The check has exemptions for legitimate movement and fall-mitigation contexts, including water/liquids, cobwebs, slime blocks, honey blocks, beds, hay blocks, powder snow, scaffolding, slow falling, levitation, vehicles, gliding, riptide, teleportation, and velocity events. Wind Charge use receives a configurable grace period; actual velocity changes also reset the fall evidence.

This is still a heuristic, not a proof of cheating. NoFall only produces staff alerts and does not cancel movement or apply punishments.

## Packet check architecture

Every detection module implements `PacketCheck` and is registered through the central `PacketCheckManager`, which is itself registered with PacketEvents. Packet callbacks run on PacketEvents' packet-processing thread; check implementations must only parse packet data and enqueue immutable snapshots there. Bukkit world/player APIs must be queried later on the server thread.

Planned checks:
- NoSlow
- Criticals
- NoWeb
- BadDig
- VoidClip
- Motion

## Compatibility

The project compiles against the Paper 1.21.4 API and emits Java 21 bytecode. PacketEvents 2.14.0 lists Minecraft 26.3 support, but the complete CWguard plugin must still be runtime-tested on every claimed Paper/Purpur version. Use the Java runtime required by the specific Paper build.

## Important

This is an experimental anti-cheat. AirStuck and NoFall require staging-server testing with ordinary movement, latency, high load, special blocks, custom server mechanics, and plugins that modify velocity or player position. Do not use alerts as the sole basis for punishment.
