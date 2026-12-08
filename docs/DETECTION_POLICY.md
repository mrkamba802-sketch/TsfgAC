# CWguard detection policy

CWguard is developed around a conservative rule:

> A suspicious sample is evidence to investigate, not proof of cheating.

## Packet architecture

PacketEvents 2.x is the required packet-processing layer. Every packet check module implements `PacketCheck` and is registered through `PacketCheckManager`, which forwards both clientbound and serverbound packet events. The current build uses PacketEvents 2.14.0 and the `packetevents-spigot` module.

Packet callbacks execute on PacketEvents' packet-processing thread. A check must only decode packet data and update thread-safe packet-derived state in those callbacks. All Bukkit player/world access, collision checks, and alert delivery must happen later on the server thread.

## Alerts

Default format:

`&8[&bCWguard&8] &f{player} &7→ &c{check} &8| &7VL: &f{violations}`

Alert output, permission, console forwarding, formatting, and the per-player/per-check interval are configured in `config.yml`. The default interval is 3 seconds. Every violation count is queued independently and delivered in order; an alert stream does not collapse x2/x3/x4 into a single later count.

## AirStuck

AirStuck consumes PacketEvents' generic player-flying packet wrapper. Position-bearing packet samples are queued and combined with server-side position sampling and block collision shapes.

It is a narrow experimental heuristic and only sends staff alerts. It is not a full packet-level Minecraft physics simulator.

## NoFall

NoFall consumes PacketEvents movement packets and inspects the client-supplied `onGround` bit while the player has accumulated enough downward travel. A candidate requires repeated claims on distinct server ticks while exact server collision geometry reports no support at the packet-reported position.

The check resets fall evidence on real collision support, upward motion, world changes, teleportation, respawn, velocity changes, and uncertain/unloaded collision context. It ignores configured movement states and mitigation contexts, including liquids/water, cobwebs, slime blocks, honey blocks, hay blocks, beds, powder snow, scaffolding, bubble columns, sweet berry bushes, levitation, slow falling, vehicles, gliding, swimming, riptide, and server-side velocity grace periods.

Slime and honey blocks are treated as mitigation contexts to favor avoiding false positives; this may intentionally miss some edge cases. The check is heuristic and only produces staff alerts. It does not cancel movement or apply automatic punishments.

## Important limits

Neither check proves cheating on its own. Validate on a staging server with ordinary jumps, falling, knockback, explosions, fluids, ladders, scaffolding, webs, vehicles, elytra, riptide, potion effects, teleportation, world changes, chunk edges, high load, and plugins that modify player velocity or position.

## Aim-C

Aim-C stores short rotation-packet sequences and evaluates them only when the corresponding melee attack is processed. Its evidence is a repeated sequence of small corrections that monotonically reduce angular error to the attacked target and finish unusually close to the target centre. It requires multiple qualifying attacks and distinct targets before cancelling the confirming hit. It is an experimental signal, not standalone proof of aim assistance.

## InvHit

InvHit observes server-to-client open/close-container packets and client-to-server window click/close packets. It cancels melee attack packets while a server-opened container is active, and during the observable part of a local player-inventory session. The local inventory screen opened with E is client-side in Minecraft 1.21.4 and has no dedicated open packet; window 0 becomes observable on the first inventory click. An attack before any such click while the local inventory is open cannot be distinguished from an attack while it is closed using vanilla packets alone.

## Version policy

The Maven compile baseline is Paper 1.21.4 with Java 21 bytecode. PacketEvents is pinned to 2.14.0, whose release notes state support for Minecraft 26.3. Neither API compatibility nor successful compilation proves runtime compatibility with every target server version. Each target must be tested separately before being advertised as supported.
