# Detection policy

TsfgAC is being built around a conservative rule:

> A suspicious sample is evidence to investigate, not proof of cheating.

## Check lifecycle

1. **Collect** server-observed movement and relevant context.
2. **Normalize** discontinuities such as teleports, world changes, and velocity events.
3. **Predict** legal movement using a version-aware model.
4. **Compare** observed and predicted movement with explicit uncertainty bounds.
5. **Correlate** repeated evidence across independent samples.
6. **Report** an explainable candidate for staff review.

A check must return an inconclusive result when required context is unavailable.

## AirStuck milestone 0

The first AirStuck implementation is intentionally a telemetry probe only. It records a narrow pattern: repeated airborne movement events with nearly unchanged vertical displacement and some horizontal displacement, gated by non-zero server-recorded fall distance.

This pattern is not sufficient to conclude that a player is cheating. The current implementation:

- does not calculate a violation level;
- does not cancel movement;
- does not teleport, kick, or ban;
- does not claim to detect every AirStuck implementation;
- can only observe movement events delivered by the Bukkit/Paper API;
- deliberately misses some cases rather than using client-controlled ground state as proof.

The probe must not be used as an automatic punishment signal. Before promoting it to a real check, the project needs a server-side movement predictor, collision/context handling, latency-aware sampling, and replay tests against legitimate movement.

## Required test scenarios

At minimum, test normal jumps, falling, knockback, explosions, fluids, ladders/scaffolding/webs, vehicles, elytra, riptide, potion effects, teleportation, world changes, high ping, low TPS, and server-side plugins that modify velocity or position.

## Version policy

Use the oldest supported API as the compile baseline where possible. Keep version-sensitive physics in dedicated profiles; do not scatter version-specific constants throughout checks. A version is not considered supported until its runtime behavior has been tested on that server version.
