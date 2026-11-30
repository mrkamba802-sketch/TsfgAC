# CWguard detection policy

CWguard is developed around a conservative rule:

> A suspicious sample is evidence to investigate, not proof of cheating.

## Packet architecture

PacketEvents 2.x is the required packet-processing layer. Every check module implements `PacketCheck` and is registered through `PacketCheckManager`. The current build uses PacketEvents 2.14.0 and the `packetevents-spigot` module.

Packet callbacks execute on PacketEvents' packet-processing thread. A check must only decode packet data and enqueue immutable values in that callback. All Bukkit player/world access, collision checks, and alert delivery must happen later on the server thread.

## Alerts

Default format:

`&bCWAC &8» &f{player} &7—> &c{check} &8(x{violations})`

Alert output, permission, console forwarding, formatting, and the per-player/per-check cooldown are configured in `config.yml`. The default cooldown is 3 seconds. Detections continue to accumulate during the cooldown; the next alert reports the latest count.

## AirStuck implementation

AirStuck consumes PacketEvents' generic player-flying packet wrapper, which abstracts the client movement packet family across protocol versions. Position-bearing packet samples are queued and combined with server-side position sampling once per tick.

The current candidate requires:
- an unsupported player position, determined with block collision shapes;
- prior evidence of downward movement or sufficient fall distance;
- stable Y for the configured number of consecutive samples;
- either continued horizontal movement with frozen Y, or a full position freeze;
- minimum airborne time.

The check resets evidence around teleports, velocity events, respawns, world changes, support, exempt player states, special movement blocks, unknown/unloaded collision context, and long server tick gaps.

## Important limits

This is a Paper API-level server-side heuristic with PacketEvents packet input, not a complete packet-level Minecraft physics simulator. It can miss some client behaviors and may still need server-specific tuning. It only sends staff alerts; no movement is cancelled and no automatic punishment is implemented.

Do not use the alert count as the sole basis for punishment. Validate on a staging server with ordinary jumps, falling, knockback, explosions, fluids, ladders, scaffolding, webs, vehicles, elytra, riptide, potion effects, teleportation, world changes, chunk edges, high load, and plugins that modify player velocity or position.

## Version policy

The Maven compile baseline is Paper 1.21.4 with Java 21 bytecode. PacketEvents is pinned to 2.14.0, whose release notes state support for Minecraft 26.3. Neither API compatibility nor successful compilation proves runtime compatibility with every target server version. Each target must be tested separately before being advertised as supported.
