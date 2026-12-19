# Cloudflare relay

This directory contains the Cloudflare Worker source for the M1 remote relay.

## Architecture
- ChatGPT pushes bounded command messages to the existing Cloudflare Queue through the connected Cloudflare API integration.
- The Queue consumer forwards each message to the M1Relay Durable Object.
- The phone opens an outbound WSS connection to /ws; no inbound phone port is exposed.
- Pairing uses the 8-digit code shown in Minecraft chat. A random 256-bit token is delivered over WSS and retained by the phone client.

## Deployment requirements
- Worker name: m1-control-bridge
- Durable Object binding: M1_RELAY
- Durable Object class: M1Relay
- SQLite migration: new_sqlite_classes: [M1Relay]
- Queue consumer: existing queue m1-control-commands, consumer type worker, script m1-control-bridge
- Configure a small max_wait_time_ms, modest batch size, and bounded retries. The browser sends authenticated commands directly to `/command`; Queue messages use the internal Durable Object `/queue-command` path.

## Command envelope
Control: { type: control, commandId, issuedAt, expiresAt, keys, durationTicks, yawDelta, pitchDelta }
Stop: { type: stop, commandId, issuedAt, expiresAt }

The Worker rejects expired commands, unknown keys, duplicate IDs within the active object instance, durations outside 1-20 ticks, and camera deltas outside +/-45 degrees. Phone-side authentication, durable replay protection, and in-game integration must be completed and tested before enabling control.
