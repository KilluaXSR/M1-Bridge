# M1-Bridge

A lightweight, authenticated LAN companion for the M1 Minecraft mod, designed for Fold Craft Launcher (FCL) on Android.

## Goal

Let a second device on the same trusted Wi-Fi network (initially an iPad) send commands to the M1 mod running inside Minecraft on the Android phone, without running Termux or a separate Node.js process beside Minecraft.

## Confirmed M1 protocol

- M1 listens on loopback at `127.0.0.1:26000`.
- Only one M1 TCP client is supported at a time.
- The client must send `RAW ON` after connecting.
- Replies are framed by a line containing `<<END`; the greeting on connect must be discarded.
- Unsolicited event lines may arrive between command replies and must not be lost.
- M1 is available only after the game client has loaded a world.

The companion must preserve bytes after a reply sentinel and serialize requests so replies cannot become desynchronized.

## Proposed architecture (to validate before implementation)

Prefer a small Fabric companion mod running inside the same Minecraft/FCL process:

1. A local TCP client connects to M1 at `127.0.0.1:26000`.
2. A minimal HTTP/WebSocket server exposes a control page and command channel to the iPad over the local Wi-Fi network.
3. The LAN interface is protected by a one-time pairing secret / bearer token, with explicit pairing and the ability to revoke it.
4. The bridge serializes commands, handles the `<<END` framing correctly, and forwards asynchronous M1 events separately.
5. The bridge stops cleanly when the game client exits and reconnects when the M1 socket becomes available.

This design avoids a second runtime process. It is a proposal, not yet a verified implementation: compatibility with the exact Minecraft 26.2 + Fabric environment and FCL's Android runtime must be tested.

## Security requirements

- Never expose the bridge to the public internet.
- Do not ship with unauthenticated LAN control.
- Bind only to the phone's LAN interface / intended local network, not a public interface.
- Require a strong random pairing secret; do not put it in public logs or repository files.
- Validate origin/host and authenticate every command connection.
- Support revoking paired clients and stopping the listener.
- Do not accept arbitrary shell commands; the bridge forwards only M1 protocol commands.
- One M1 socket and one serialized command queue only.

## Implementation stages

1. **Compatibility audit:** verify M1 0.17.5, Minecraft 26.2, Fabric Loader/API, Java runtime, and FCL networking constraints.
2. **Protocol core:** implement and unit-test M1 TCP framing, greeting discard, RAW ON, queued commands, sentinel handling, and asynchronous events.
3. **LAN control:** add authenticated pairing, minimal responsive web UI, status, send, stop, and event display.
4. **Android/FCL validation:** build the mod, install it in the per-version mods folder, test with the world loaded, then connect from the iPad.
5. **Hardening:** test disconnects, reconnects, malformed requests, duplicate clients, and shutdown.

## Explicit non-goals

- No cloud server or paid API key.
- No login/account system.
- No direct claim that this makes the current ChatGPT conversation automatically connect to the phone. It first provides a secure local control surface; ChatGPT-to-LAN integration is a separate capability that must be proven.
- No changes to the original M1 mod or its repository.

## Upstream references

- M1 source and build guide: https://github.com/Kishku7/m1
- Official MCP-Minecraft bridge: https://github.com/Kishku7/m1/tree/main/mcp-minecraft
