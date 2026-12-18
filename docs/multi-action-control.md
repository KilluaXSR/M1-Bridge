# Multi-Action Control Engine

Status: design baseline for `feat/multi-action-control`. No runtime behavior is changed by this document.

## Goal

Replace slow one-command/one-response player control with bounded action groups. The controller must support simultaneous movement inputs (forward/back/left/right, jump, sneak, sprint where valid) and camera yaw/pitch updates in one Minecraft client tick. It must also support ordered action sequences and an immediate stop.

## Important protocol distinction

The existing `M1Protocol.sendCommand` deliberately serializes one M1 request at a time because M1 uses a single TCP connection and `<<END` response framing. Sending several M1 commands concurrently would desynchronize replies and is not a valid speed optimization.

Therefore:
- Keep M1 TCP requests serialized.
- Use a new in-game tick-driven input controller for simultaneous key state and camera updates.
- Keep M1 commands for semantic tasks such as `where`, `scan`, `look`, inventory and supported interactions.
- Never claim a batch of sequential M1 commands is simultaneous.

## Proposed action model

A control frame is a short-lived desired state, not a pile of independent key taps:

```json
{
  "id": "unique-command-id",
  "type": "control",
  "durationTicks": 8,
  "keys": ["forward", "jump"],
  "look": { "yawDelta": 12.0, "pitchDelta": -2.0 }
}
```

Allowed initial keys: `forward`, `back`, `left`, `right`, `jump`, `sneak`, `sprint`.
Camera input is expressed as bounded yaw/pitch deltas or a target orientation. Clamp pitch to the game's valid range and validate all numeric values.

A sequence is a bounded list of frames with optional observation checkpoints. A stop request clears every held key immediately. All held keys must also clear on disconnect, world unload, timeout, exception, or bridge shutdown.

## Safety and reliability limits

- Do not expose arbitrary shell or Minecraft server commands.
- Do not add attack/combat automation.
- Require explicit user confirmation for destructive world edits or block replacement.
- Enforce small maximum frame duration, sequence length, request body size and rate.
- Use monotonically unique IDs and deduplication so polling/retries cannot repeat an action.
- Acknowledge accepted, started, completed, stopped and failed states separately.
- One active control lease at a time; a newer lease cancels the old one.
- Expire the lease automatically if no heartbeat arrives.
- Keep a high-priority stop path that does not wait behind normal work.

## Low-latency transport direction

The proposed GitHub polling channel is a bootstrap/fallback, not a real-time input transport. Polling GitHub adds network and API latency and is unsuitable for per-tick movement or camera updates.

Use GitHub only to exchange task-level intents/results if needed. For responsive control, the phone should maintain an outbound authenticated connection to a relay, or the iPad browser should connect directly to the phone's LAN WebSocket while ChatGPT uses a supported tool/relay to submit task-level plans. Do not put GitHub tokens or bridge bearer tokens in public files, browser JavaScript, logs, or commits.

## Implementation stages

1. Audit the exact M1 command capabilities and Minecraft 26.2 mapped input APIs.
2. Implement and test a client-tick input controller with immediate stop and automatic key release.
3. Add bounded control-frame and sequence endpoints to the authenticated local bridge.
4. Add command IDs, acknowledgements, cancellation, heartbeat and result reporting.
5. Benchmark local WebSocket latency separately from GitHub task synchronization.
6. Only after local control is stable, add a secure remote relay for ChatGPT.

## Acceptance tests

- Forward + jump + camera yaw happen during the same tick window.
- Left + forward + sneak can be held together.
- Stop releases every held key within one client tick.
- Disconnect/world unload releases every held key.
- Duplicate request IDs do not repeat actions.
- Invalid keys, excessive durations and out-of-range camera values are rejected.
- Existing M1 command framing remains serialized and unchanged.
