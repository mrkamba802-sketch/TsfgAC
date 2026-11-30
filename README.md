# CWguard

CWguard is an experimental server-side anti-cheat plugin by **ClacyWorld** for Paper-compatible Minecraft servers.

## Current milestone

- Plugin name: `CWguard`
- Plugin author: `ClacyWorld`
- First implemented check: `AirStuck`
- Staff alerts are configurable, formatted, and rate-limited (default: 3 seconds per player + check).
- AirStuck samples player position once per server tick and checks precise block collision shapes.
- No automatic kicks, setbacks, or bans are implemented.

## Build

Requirements: JDK 21+ and Maven 3.9+.

```bash
mvn test
mvn package
```

The plugin JAR is created under `target/cwguard-0.1.0-SNAPSHOT.jar`.

## Installation

1. Build the JAR with Maven.
2. Place the JAR in the server's `plugins` directory.
3. Start the server once to generate `plugins/CWguard/config.yml`.
4. Edit the configuration and restart the server.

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

## Compatibility

The project compiles against the Paper 1.21.4 API and emits Java 21 bytecode. Newer Java runtimes can load Java 21 bytecode, but the plugin must still be runtime-tested on every claimed Paper/Purpur version. Paper 26.x should be run on the Java version required by that Paper build.

## Important

This is an experimental anti-cheat. AirStuck is a heuristic and only emits staff alerts. Test it on a staging server before using detections for moderation decisions.
