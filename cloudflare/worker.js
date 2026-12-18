const DEVICE_ID = "m1-phone";
const PAIR_PAGE = '<!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Pair M1 Bridge</title><style>body{font:16px system-ui;max-width:420px;margin:12vh auto;padding:24px;background:#101114;color:#f4f4f5}main{border:1px solid #45464b;border-radius:16px;padding:24px}input,button{box-sizing:border-box;width:100%;padding:14px;margin-top:12px;border-radius:9px;font:inherit}input{background:#1d1f24;color:white;border:1px solid #666}button{background:#eee;color:#111;border:0;font-weight:650}p{color:#b8bac2}</style><main><h2>Pair M1 Bridge</h2><p>Enter the 8-digit pairing code shown in Minecraft chat. It is used once to establish a private device token.</p><form id="f"><input id="code" inputmode="numeric" autocomplete="one-time-code" maxlength="8" pattern="[0-9]{8}" required placeholder="8-digit code"><button>Pair device</button></form><p id="result" role="status"></p></main><script>document.getElementById("f").addEventListener("submit",async e=>{e.preventDefault();const out=document.getElementById("result");out.textContent="Pairing…";try{const r=await fetch("/pair",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({code:document.getElementById("code").value})});const d=await r.json();out.textContent=r.ok?"Device paired. Return to Minecraft.":(d.error||"Pairing failed.");}catch{out.textContent="Connection failed.";}});</script></html>';

export class M1Relay {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.socket = null;
    this.authenticated = false;
    this.seen = new Set();
  }

  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === "/ws") {
      if (request.headers.get("Upgrade") !== "websocket") return new Response("WebSocket required", { status: 426 });
      const pair = new WebSocketPair();
      const client = pair[0];
      const server = pair[1];
      server.accept();
      this.socket = server;
      this.authenticated = false;
      server.addEventListener("message", event => this.onSocketMessage(server, event.data));
      server.addEventListener("close", () => this.clearSocket(server));
      server.addEventListener("error", () => this.clearSocket(server));
      return new Response(null, { status: 101, webSocket: client });
    }
    if (url.pathname === "/pair" && request.method === "GET") return new Response(PAIR_PAGE, { headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" } });
    if (url.pathname === "/pair" && request.method === "POST") return this.pair(request);
    if (url.pathname === "/command" && request.method === "POST") return this.forwardCommand(request);
    if (url.pathname === "/status" && request.method === "GET") {
      return Response.json({ connected: !!this.socket, paired: this.authenticated });
    }
    return new Response("Not found", { status: 404 });
  }

  clearSocket(socket) {
    if (this.socket === socket) {
      this.socket = null;
      this.authenticated = false;
    }
  }

  async onSocketMessage(socket, raw) {
    if (socket !== this.socket || typeof raw !== "string" || raw.length > 2048) {
      try { socket.close(1008, "Invalid message"); } catch {}
      return;
    }
    let msg;
    try { msg = JSON.parse(raw); } catch {
      socket.close(1008, "Invalid JSON");
      return;
    }
    if (msg.type === "hello" && typeof msg.pairingCode === "string") {
      if (!/^[0-9]{8}$/.test(msg.pairingCode)) {
        socket.close(1008, "Invalid pairing code");
        return;
      }
      await this.state.storage.put("pendingPairHash", await sha256(msg.pairingCode));
      await this.state.storage.put("pendingPairExpires", Date.now() + 5 * 60 * 1000);
      this.authenticated = false;
      socket.send(JSON.stringify({ type: "pair_pending" }));
      return;
    }
    if (msg.type === "hello" && typeof msg.token === "string") {
      const expected = await this.state.storage.get("tokenHash");
      const expires = await this.state.storage.get("tokenExpires");
      if (expected && expires > Date.now() && constantTimeEqual(await sha256(msg.token), expected)) {
        this.authenticated = true;
        socket.send(JSON.stringify({ type: "ready" }));
        return;
      }
      socket.close(1008, "Authentication failed");
      return;
    }
    if (msg.type === "ack" && this.authenticated) return;
    socket.close(1008, "Unexpected message");
  }

  async pair(request) {
    const now = Date.now();
    let windowStart = await this.state.storage.get("pairWindowStart") || 0;
    let attempts = await this.state.storage.get("pairAttempts") || 0;
    if (now - windowStart >= 60000) {
      windowStart = now;
      attempts = 0;
      await this.state.storage.put("pairWindowStart", windowStart);
    }
    attempts++;
    await this.state.storage.put("pairAttempts", attempts);
    if (attempts > 5) return Response.json({ error: "Too many attempts; wait one minute." }, { status: 429 });
    let body;
    try { body = await request.json(); } catch { return Response.json({ error: "Invalid JSON" }, { status: 400 }); }
    if (typeof body.code !== "string" || !/^[0-9]{8}$/.test(body.code)) {
      return Response.json({ error: "Invalid pairing code" }, { status: 400 });
    }
    const expected = await this.state.storage.get("pendingPairHash");
    const expires = await this.state.storage.get("pendingPairExpires");
    if (!expected || !expires || expires < now || !constantTimeEqual(await sha256(body.code), expected)) {
      return Response.json({ error: "Pairing code is incorrect or expired" }, { status: 401 });
    }
    if (!this.socket || this.socket.readyState !== WebSocket.OPEN) {
      return Response.json({ error: "Phone is not connected" }, { status: 503 });
    }
    const token = randomToken();
    await this.state.storage.put("tokenHash", await sha256(token));
    await this.state.storage.put("tokenExpires", now + 30 * 24 * 60 * 60 * 1000);
    await this.state.storage.delete("pendingPairHash");
    await this.state.storage.delete("pendingPairExpires");
    this.authenticated = true;
    this.socket.send(JSON.stringify({ type: "paired", token }));
    return Response.json({ paired: true });
  }

  async forwardCommand(request) {
    if (!this.authenticated || !this.socket || this.socket.readyState !== WebSocket.OPEN) {
      return Response.json({ error: "Phone is not connected and paired" }, { status: 503 });
    }
    let command;
    try { command = await request.json(); } catch { return Response.json({ error: "Invalid JSON" }, { status: 400 }); }
    if (!validCommand(command) || command.expiresAt <= Date.now()) {
      return Response.json({ error: "Invalid or expired command" }, { status: 400 });
    }
    if (this.seen.has(command.commandId)) return Response.json({ duplicate: true });
    this.seen.add(command.commandId);
    if (this.seen.size > 256) this.seen.delete(this.seen.values().next().value);
    this.socket.send(JSON.stringify(command));
    return Response.json({ accepted: true, commandId: command.commandId });
  }
}

function validCommand(c) {
  if (!c || typeof c !== "object" || typeof c.commandId !== "string" ||
      c.commandId.length < 8 || c.commandId.length > 80 ||
      !Number.isFinite(c.issuedAt) || !Number.isFinite(c.expiresAt) ||
      c.expiresAt <= c.issuedAt || c.expiresAt - c.issuedAt > 10000) return false;
  if (c.type === "stop") return true;
  if (c.type !== "control" || !Array.isArray(c.keys) || c.keys.length > 7 ||
      !c.keys.every(k => ["forward","back","left","right","jump","sneak","sprint"].includes(k)) ||
      new Set(c.keys).size !== c.keys.length ||
      !Number.isInteger(c.durationTicks) || c.durationTicks < 1 || c.durationTicks > 20) return false;
  const yaw = c.yawDelta === undefined ? 0 : c.yawDelta;
  const pitch = c.pitchDelta === undefined ? 0 : c.pitchDelta;
  return Number.isFinite(yaw) && Number.isFinite(pitch) && Math.abs(yaw) <= 45 && Math.abs(pitch) <= 45;
}

async function sha256(value) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, "0")).join("");
}
function constantTimeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}
function randomToken() {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  return btoa(String.fromCharCode(...bytes)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/health" && request.method === "GET") {
      return Response.json({ service: "m1-control-bridge", status: "online", control: "relay-pending" }, {
        headers: { "Cache-Control": "no-store" }
      });
    }
    if (url.pathname === "/pair" && request.method === "GET") {
      return new Response(PAIR_PAGE, { headers: {
        "Content-Type": "text/html; charset=utf-8",
        "Cache-Control": "no-store",
        "X-Content-Type-Options": "nosniff"
      }});
    }
    const id = env.M1_RELAY.idFromName(DEVICE_ID);
    const stub = env.M1_RELAY.get(id);
    if (url.pathname === "/ws" || url.pathname === "/pair" || url.pathname === "/status") return stub.fetch(request);
    return new Response("Not found", { status: 404 });
  },
  async queue(batch, env) {
    const id = env.M1_RELAY.idFromName(DEVICE_ID);
    const stub = env.M1_RELAY.get(id);
    for (const message of batch.messages) {
      const response = await stub.fetch("https://relay/command", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(message.body)
      });
      if (!response.ok) message.retry({ delaySeconds: 2 });
      else message.ack();
    }
  }
};
