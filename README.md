# TsfgAC

TsfgAC is an experimental server-side anti-cheat project for Minecraft Java servers.

## Goals

- Prioritize trustworthy detections over raw flag volume.
- Never punish a player from a single heuristic or one suspicious movement sample.
- Keep checks explainable: every candidate should include the evidence and context used.
- Treat uncertain movement as **inconclusive**, not as a violation.
- Build a shared movement/context layer before implementing individual checks.

## Compatibility target

The initial project targets the common Paper API surface available from Paper 1.21.4 and newer. The first build uses Java 21 bytecode so it can run on a Java 21 server (1.21.x) and on newer Java runtimes, subject to API compatibility testing.

Paper 26.1+ requires Java 25 to run. This does not mean the plugin must itself be compiled to Java 25 when it only uses APIs available in the 1.21.4 baseline.

Purpur compatibility is intended through its Paper API compatibility, but must be verified with runtime tests.

## Development status

**Early scaffold — not production-ready.**

No automatic kicks or bans are implemented. The first milestone is an auditable movement telemetry foundation and test harness. Checks must remain in observe-only mode until their false-positive behavior has been measured on real server sessions.

## Planned checks

- NoSlow
- NoFall
- Criticals
- AirStuck
- NoWeb
- BadDig
- VoidClip
- Motion

## Build

Requirements: JDK 21+ and Maven 3.9+.

```bash
mvn test
mvn package
```

The plugin JAR will be created under `target/`.

## Safety and testing policy

Do not deploy experimental checks as automatic punishments on a live server. Record candidate evidence, review it, and test against ordinary gameplay, latency, server load, teleports, knockback, vehicles, fluids, custom mechanics, and supported protocol versions first.
