# M1-Bridge

A Fabric companion mod for M1, running inside Minecraft/Fold Craft Launcher (FCL) on Android. The project is evolving from a local command bridge into the execution and perception layer for an AI Minecraft player.

## Product goal

The intended end state is an AI agent that can play Minecraft like an ordinary player:
- perceive the actual game view and understand the surrounding world;
- combine screenshots with structured player/world state;
- plan short steps toward a natural-language goal;
- control movement, jumping, sprinting, sneaking and camera direction with simultaneous inputs;
- observe the result, verify progress and adapt its next action.

The required loop is **perceive -> reason -> act -> verify -> repeat**. The current branch is an intermediate prototype, not a completed autonomous player.

## Current architecture

1. **M1 protocol client:** connects to M1 at `127.0.0.1:26000`, preserves response framing and serializes requests.
2. **Authenticated LAN bridge:** exposes a local pairing-protected control surface to a second device on the same trusted Wi-Fi.
3. **Tick-driven input controller:** applies bounded simultaneous player inputs on Minecraft's client thread. This code is awaiting successful CI and in-game validation.
4. **Planned perception layer:** timestamped structured observations plus a screenshot of the actual rendered game view. Screenshot capture is not implemented yet.
5. **Planned agent/transport layer:** persistent low-latency local transport, planning, feedback and (later) separately secured remote relay integration.

## Confirmed M1 protocol facts

- M1 listens on loopback at `127.0.0.1:26000`.
- Only one M1 TCP client is supported at a time.
- The client must send `RAW ON` after connecting.
- Replies are framed by a line containing `<<END`; the greeting on connect must be discarded.
- Unsolicited event lines may arrive between command replies and must not be lost.
- M1 is available only after the game client has loaded a world.

The companion preserves bytes after a reply sentinel and serializes requests so replies cannot become desynchronized. Do not send concurrent requests through the same M1 stream.

## Security and reliability

- Never expose the bridge to the public internet.
- Require pairing and authenticate every control request.
- Keep the bridge bound to the phone's private LAN interface.
- Revoke paired clients when access is no longer needed.
- Do not commit pairing codes, bearer tokens or API credentials.
- Do not expose arbitrary shell or unrestricted server commands.
- Ask before destructive world edits or replacing existing blocks.
- Do not add attack/combat automation.
- Release all held inputs on stop, GUI open, disconnect, world unload and shutdown.

## Development roadmap

1. Resolve Minecraft 26.2 API compatibility and achieve a clean CI build.
2. Validate simultaneous movement/camera input in the actual Android/FCL game.
3. Add timestamped structured observations (player state, inventory, nearby world).
4. Add actual rendered-frame screenshot capture and a protected local observation endpoint.
5. Upgrade to a persistent low-latency local transport with heartbeat and cancellation.
6. Implement the perception/planning/action/feedback loop.
7. Evaluate a secure remote relay separately; GitHub is for code and CI, not real-time gameplay.

See [docs/multi-action-control.md](docs/multi-action-control.md) for the full architecture and acceptance criteria.

## Explicit limitations

- The current ChatGPT conversation cannot directly access the phone's private LAN address.
- GitHub Actions builds and repository updates do not provide a live gameplay connection.
- The current local HTTP control surface is not yet a verified real-time remote-control path.
- Screenshot perception, autonomous planning and remote relay are not implemented.