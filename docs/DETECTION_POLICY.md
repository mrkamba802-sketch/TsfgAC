# CWguard detection policy

CWguard is developed around a conservative rule:

> A suspicious sample is evidence to investigate, not proof of cheating.

## Alerts

Default format:

`&bCWAC &8» &f{player} &7—> &c{check} &8(x{violations})`

Alert output, permission, console forwarding, formatting, and the per-player/per-check cooldown are configured in `config.yml`. The default cooldown is 3 seconds. Detections continue to accumulate during the cooldown; the next alert reports the latest count.

## AirStuck implementation

AirStuck is sampled once per server tick rather than relying solely on PlayerMoveEvent. This allows the check to observe a player whose server-side position has stopped changing and therefore might not generate ordinary movement events.

The current candidate requires:
- an unsupported player position, determined with block collision shapes;
- prior evidence of downward movement or sufficient fall distance;
- stable Y for the configured number of consecutive samples;
- either continued horizontal movement with frozen Y, or a full position freeze;
- minimum airborne time.

The check resets evidence around teleports, velocity events, respawns, world changes, support, exempt player states, special movement blocks, unknown/unloaded collision context, and long server tick gaps.

## Important limits

This is a Paper API-level server-side heuristic, not a full packet-level physics simulator. It can miss some client behaviors and may still need server-specific tuning. It only sends staff alerts; no movement is cancelled and no automatic punishment is implemented.

Do not use the alert count as the sole basis for punishment. Validate on a staging server with ordinary jumps, falling, knockback, explosions, fluids, ladders, scaffolding, webs, vehicles, elytra, riptide, potion effects, teleportation, world changes, chunk edges, high load, and plugins that modify player velocity or position.

## Version policy

The Maven compile baseline is Paper 1.21.4 with Java 21 bytecode. Paper's API compatibility does not by itself prove runtime compatibility with every later server version. Each target version must be tested separately before being advertised as supported.
