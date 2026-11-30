# CWguard

CWguard is an experimental server-side anti-cheat plugin by **ClacyWorld** for Paper-compatible Minecraft servers.

## Current milestone

- Plugin name: `CWguard`
- Plugin author: `ClacyWorld`
- Packet layer: **PacketEvents 2.14.0** (`packetevents-spigot`)
- First implemented check: `AirStuck`
- Staff alerts are configurable, formatted, and rate-limited (default: 3 seconds per player + check).
- AirStuck consumes incoming movement packets through PacketEvents and evaluates queued data on the server thread.
- Collision shapes and Bukkit player/world state are read only on the server thread.
- No automatic kicks, setbacks, or bans are implemented.

## Dependencies

CWguard declares PacketEvents as a required runtime plugin dependency. Install **PacketEvents 2.14.0** on the server before installing CWguard. The library is marked `provided` in Maven and is not shaded into the CWguard JAR.

PacketEvents 2.14.0 release notes list Minecraft 26.3 support. The project still requires runtime tests on every server version it advertises.

## Build

Requirements: JDK 21+ and Maven 3.9+.

```bash
mvn clean verify
```

The plugin JAR is created under `target/cwguard-0.1.0-SNAPSHOT.jar`.

## Installation

1. Install PacketEvents 2.14.0 into the server's `plugins` directory.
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

All alert options and AirStuck thresholds/exemptions are in `config.yml`.

## Packet check architecture

Every detection module implements `PacketCheck` and is registered through the central `PacketCheckManager`, which is itself registered with PacketEvents. Packet callbacks run on PacketEvents' packet-processing thread; check implementations must only parse packet data and enqueue immutable snapshots there. Bukkit world/player APIs must be queried later on the server thread.

Planned checks:
- NoSlow
- NoFall
- Criticals
- AirStuck
- NoWeb
- BadDig
- VoidClip
- Motion

Only AirStuck currently has detection logic. The remaining checks are not yet implemented.

## Compatibility

The project compiles against the Paper 1.21.4 API and emits Java 21 bytecode. PacketEvents 2.14.0 supports Minecraft 26.3 according to its release notes, but the complete CWguard plugin must still be runtime-tested on every claimed Paper/Purpur version. Use the Java runtime required by the specific Paper build.

## Important

This is an experimental anti-cheat. AirStuck is a heuristic and only emits staff alerts. Test it on a staging server before using detections for moderation decisions.
