# Player-Agent Architecture and Multi-Action Control

Status: target architecture for M1 Bridge. The input controller is implemented in the current branch but still requires a successful build and in-game validation. Perception and autonomous planning are not implemented yet.

## Product goal

The goal is for an AI agent to play Minecraft as an ordinary player: understand what the player sees and what surrounds them, choose actions toward a user-requested goal, execute those actions through normal player inputs, then inspect the result and adapt.

This is not merely a command relay. It is a continuous perception -> reasoning -> action -> feedback loop.

## Four cooperating layers

1. **Perception (eyes):** obtain a screenshot from the actual game view, plus structured world/player observations when available. The screenshot is needed to understand terrain, structures, entities, UI and visual obstacles. Structured data complements the image with precise position, orientation, health, hunger, inventory, dimension and nearby block/entity information.
2. **Reasoning and planning (brain):** convert a natural-language goal into bounded short-horizon steps. Re-plan after observations rather than assuming the world stayed unchanged.
3. **Action (body):** apply ordinary player inputs through the Minecraft client tick: simultaneous movement keys, jump/sneak/sprint and camera yaw/pitch, plus supported non-combat interactions.
4. **Feedback:** observe the result, compare it with the intended outcome, detect failure/stuck states and select the next step.

Neither screenshots alone nor structured game data alone are sufficient. The agent should combine both and retain timestamps so it can detect stale observations.

## Multi-action input model

A control frame represents a short-lived desired input state, not a list of independent commands. Movement keys and camera changes are applied in the client tick window, allowing combinations such as forward + jump + a camera adjustment.

Initial allowed keys: `forward`, `back`, `left`, `right`, `jump`, `sneak`, `sprint`.

Constraints:
- Frames are limited to 1-20 ticks.
- Camera deltas are bounded to +/-45 degrees per frame; pitch is clamped to the game's valid range.
- Only the Minecraft client thread touches player and key-mapping objects.
- Stop has priority over queued frames and releases all held keys on the next client tick.
- GUI open, missing player/world, timeout, disconnect and shutdown must release held keys.
- This control API is a prototype until compile and in-game tests pass.

## M1 protocol distinction

The existing M1 TCP interface at `127.0.0.1:26000` supports semantic observations and actions such as `where`, `scan`, `look` and inventory queries. Its response framing is serialized through one connection and `<<END`; concurrent writes to that stream would corrupt response matching.

Therefore:
- Keep M1 TCP requests serialized.
- Use the tick-driven controller for simultaneous physical input.
- Use M1 for structured observations and supported semantic interactions.
- Do not represent several sequential M1 commands as simultaneous actions.

## Observation contract to implement

A future authenticated observation endpoint should return a single timestamped snapshot containing:
- screenshot of the current game view (bounded dimensions and image format);
- player position, yaw/pitch, health, hunger and dimension;
- inventory summary;
- nearby blocks/entities or scan result where supported;
- current screen/UI state and whether the world is loaded;
- capture timestamp and a monotonically increasing observation ID.

The screenshot must be captured from the actual rendered client frame on the correct render/client thread, not inferred from coordinates. Avoid exposing chat secrets, pairing codes or bearer tokens in captured output. Define explicit privacy behavior for screenshots before forwarding them outside the local device.

## Planning and execution contract

- Accept a user goal, decompose it into short steps and state the current subgoal.
- Every step has a bounded duration and an expected observable result.
- Observe between steps or when a meaningful event occurs.
- Stop and re-plan when the player is stuck, the expected result is absent, the world changes, or confidence is low.
- Ask before destructive world edits or replacing existing blocks.
- Do not add attack/combat automation.
- Do not expose arbitrary shell commands or unrestricted server commands.
- Keep command IDs, deduplication, cancellation, heartbeat and execution status in the protocol design.

## Low-latency transport

GitHub is for source control, CI builds and task-level development coordination. It is not a real-time gameplay transport.

The current local HTTP bridge is a pairing-protected prototype. For responsive control, evolve it to a persistent authenticated local WebSocket or equivalent stream. A remote AI connection will require a separately designed outbound authenticated relay or a supported client-side integration. Do not expose the phone's LAN port to the public internet and never place bearer tokens or GitHub credentials in browser code, logs or commits.

## Implementation roadmap

1. Fix Minecraft 26.2 API compatibility and get a clean CI build.
2. Validate simultaneous inputs, camera movement, stop priority and key release in the actual FCL client.
3. Implement timestamped structured observations using M1 (`where`, `scan`, inventory and supported read-only queries).
4. Implement safe screenshot capture from the rendered game frame and a local authenticated observation endpoint.
5. Upgrade local transport to a persistent low-latency channel with heartbeat, command IDs and cancellation.
6. Build the planner/agent loop: observe -> plan -> act -> verify -> re-plan.
7. Only then design remote ChatGPT/relay integration and measure end-to-end latency.

## Acceptance tests

- Forward + jump + camera yaw work in the same tick window.
- Left + forward + sneak can be held together.
- Stop takes priority and releases every held key within one client tick.
- GUI open, disconnect and world unload release all held keys.
- Invalid keys, excessive durations and out-of-range camera values are rejected.
- M1 TCP framing remains serialized and unchanged.
- Observation snapshots are timestamped and clearly distinguish unavailable data from empty data.
- A screenshot corresponds to the same observation window as its structured player state.
- The planner verifies outcomes rather than assuming commands succeeded.