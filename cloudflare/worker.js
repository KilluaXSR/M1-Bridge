const DEVICE_ID = "m1-phone";

const PAIR_PAGE = `<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="theme-color" content="#101114"><title>M1 Bridge Control</title>
<style>
:root{color-scheme:dark}*{box-sizing:border-box}body{font:16px system-ui;margin:0;min-height:100vh;background:radial-gradient(ellipse at top,#292b32,#101114 65%);color:#f4f4f5;display:grid;place-items:center;padding:20px}
main{width:min(100%,460px);border:1px solid #45464b;border-radius:20px;padding:24px;background:#17181d;box-shadow:0 20px 70px #0008}
h1{font-size:24px;margin:0 0 8px}p{color:#b8bac2;line-height:1.5}.muted{font-size:13px}
input,button{font:inherit;border-radius:10px;padding:13px;border:1px solid #555;width:100%;margin-top:10px}
input{background:#101114;color:white}button{background:#e8e8eb;color:#111;font-weight:700;cursor:pointer;border:0}
button:disabled{opacity:.4}.status{min-height:24px;color:#b9d5ff;font-size:14px}
#dashboard{display:none}.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:9px;margin-top:18px}.grid button{min-height:58px;margin:0;background:#292b32;color:#fff;border:1px solid #555}.grid button:active{background:#666}.grid .stop{background:#713a3a}.grid .empty{visibility:hidden}
.row{display:flex;gap:10px}.row button{flex:1}
</style></head><body><main>
<section id="pair">
<h1>M1 Bridge</h1><p>Pair this browser with the Minecraft bridge using the 8-digit code shown in Minecraft chat.</p>
<form id="form"><input id="code" inputmode="numeric" autocomplete="one-time-code" maxlength="8" pattern="[0-9]{8}" required placeholder="8-digit pairing code"><button>Pair device</button></form>
<p class="status" id="pairStatus" role="status"></p>
</section>
<section id="dashboard">
<h1>M1 Control</h1><p id="connection">Checking phone connection…</p>
<div class="grid">
<button class="empty" tabindex="-1" aria-hidden="true"> </button><button data-key="forward">Forward</button><button class="empty" tabindex="-1" aria-hidden="true"> </button>
<button data-key="left">Left</button><button data-key="back">Back</button><button data-key="right">Right</button>
<button data-key="jump">Jump</button><button data-key="sprint">Sprint</button><button data-key="sneak">Sneak</button>
</div>
<h3>Camera</h3><div class="lookpad"><button class="empty" tabindex="-1" aria-hidden="true"> </button><button data-look="up">Look up</button><button class="empty" tabindex="-1" aria-hidden="true"> </button><button data-look="left">Look left</button><button data-look="down">Look down</button><button data-look="right">Look right</button></div>\n<div class="row"><button id="stop" class="stop">STOP</button><button id="revoke">Disconnect browser</button></div>
<p class="muted">Hold a movement button to move. Commands are short and automatically expire. No attack or world-edit commands are exposed.</p>
</section>
</main>
<script>
const pairSection=document.getElementById("pair"),dash=document.getElementById("dashboard"),pairStatus=document.getElementById("pairStatus"),connection=document.getElementById("connection");
let token=localStorage.getItem("m1_dashboard_token")||"",activeKeys=new Set(),pointerTimer=null,pendingCommand=null,sending=false,pendingYaw=0,pendingPitch=0;
function showDashboard(){pairSection.style.display="none";dash.style.display="block";refreshStatus();}
function showPair(){dash.style.display="none";pairSection.style.display="block";}
async function api(path,body){const r=await fetch(path,{method:body?"POST":"GET",cache:"no-store",headers:{"Content-Type":"application/json",...(token?{"Authorization":"Bearer "+token}:{})},...(body?{body:JSON.stringify(body)}:{})});let d={};try{d=await r.json()}catch{}if(!r.ok)throw Error(d.error||"Request failed ("+r.status+")");return d;}
async function refreshStatus(){try{const d=await api("/status");connection.textContent=d.connected?"Phone connected • paired":"Phone is not connected. Open Minecraft and load your world.";if(!d.authorized){token="";localStorage.removeItem("m1_dashboard_token");showPair();}}catch(e){connection.textContent=e.message;}}
document.getElementById("form").addEventListener("submit",async e=>{e.preventDefault();pairStatus.textContent="Pairing…";try{const d=await api("/pair",{code:document.getElementById("code").value});token=d.token;localStorage.setItem("m1_dashboard_token",token);pairStatus.textContent="Paired successfully.";showDashboard();}catch(err){pairStatus.textContent=err.message;}});
function send(keys,yawDelta=0,pitchDelta=0){
 if(!token)return;
 pendingCommand={keys:[...keys],yawDelta:(pendingCommand?.yawDelta||0)+yawDelta,pitchDelta:(pendingCommand?.pitchDelta||0)+pitchDelta};
 pumpCommands();
}
async function pumpCommands(){
 if(sending||!pendingCommand||!token)return;
 sending=true;
 try{
  while(pendingCommand&&token){
   const next=pendingCommand;pendingCommand=null;
   const control=next.keys.length>0||next.yawDelta!==0||next.pitchDelta!==0;
   const command={type:control?"control":"stop",commandId:crypto.randomUUID(),...(control?{keys:next.keys,durationTicks:20,yawDelta:Math.max(-45,Math.min(45,next.yawDelta)),pitchDelta:Math.max(-45,Math.min(45,next.pitchDelta))}:{})};
   try{await api("/command",command);}
   catch(e){connection.textContent=e.message;if(e.message.includes("not paired")){token="";localStorage.removeItem("m1_dashboard_token");showPair();break;}}
  }
 }finally{sending=false;if(pendingCommand&&token)pumpCommands();}
}
function releaseKey(key){activeKeys.delete(key);if(activeKeys.size){send([...activeKeys]);}else{if(pointerTimer){clearInterval(pointerTimer);pointerTimer=null;}send([]);}}
function releaseAll(){if(pointerTimer){clearInterval(pointerTimer);pointerTimer=null;}if(activeKeys.size){activeKeys.clear();send([]);}}
document.querySelectorAll("[data-key]").forEach(btn=>{
 const key=btn.dataset.key;
 const start=e=>{e.preventDefault();if(activeKeys.has(key))return;activeKeys.add(key);send([...activeKeys]);if(!pointerTimer)pointerTimer=setInterval(()=>{if(activeKeys.size)send([...activeKeys]);},650);};
 const end=e=>{e.preventDefault();releaseKey(key);};
 btn.addEventListener("pointerdown",start);
 btn.addEventListener("pointerup",end);btn.addEventListener("pointercancel",end);btn.addEventListener("pointerleave",e=>{if(e.buttons===0)releaseKey(key);});
});
document.querySelectorAll("[data-look]").forEach(btn=>btn.addEventListener("click",()=>{const look=btn.dataset.look;const yaw=look==="left"?10:look==="right"?-10:0;const pitch=look==="up"?-10:look==="down"?10:0;send([...activeKeys],yaw,pitch);}));\ndocument.getElementById("stop").addEventListener("click",releaseAll);
document.getElementById("revoke").addEventListener("click",()=>{releaseAll();token="";localStorage.removeItem("m1_dashboard_token");showPair();pairStatus.textContent="Browser token cleared. Pair again to reconnect.";});
if(token)showDashboard();else showPair();
window.addEventListener("pagehide",releaseAll);window.addEventListener("blur",releaseAll);
</script></body></html>`;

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
      const client = pair[0], server = pair[1];
      server.accept();
      this.socket = server;
      this.authenticated = false;
      server.addEventListener("message", event => this.onSocketMessage(server, event.data));
      server.addEventListener("close", () => this.clearSocket(server));
      server.addEventListener("error", () => this.clearSocket(server));
      return new Response(null, { status: 101, webSocket: client });
    }
    if (url.pathname === "/pair" && request.method === "GET") return new Response(PAIR_PAGE, { headers: pageHeaders() });
    if (url.pathname === "/pair" && request.method === "POST") return this.pair(request);
    if (url.pathname === "/command" && request.method === "POST") return this.forwardCommand(request, false);
    if (url.pathname === "/queue-command" && request.method === "POST") return this.forwardCommand(request, true);
    if (url.pathname === "/status" && request.method === "GET") return this.status(request);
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
    try { msg = JSON.parse(raw); } catch { socket.close(1008, "Invalid JSON"); return; }
    if (msg.type === "hello" && typeof msg.pairingCode === "string" && typeof msg.token !== "string") {
      if (!/^[0-9]{8}$/.test(msg.pairingCode)) { socket.close(1008, "Invalid pairing code"); return; }
      await this.state.storage.put("pendingPairHash", await sha256(msg.pairingCode));
      await this.state.storage.put("pendingPairExpires", Date.now() + 5 * 60 * 1000);
      this.authenticated = false;
      socket.send(JSON.stringify({ type: "pair_pending" }));
      return;
    }
    if (msg.type === "hello" && typeof msg.token === "string") {
      if (await this.validToken(msg.token)) {
        if (msg.pairingCode !== undefined) {
          if (typeof msg.pairingCode !== "string" || !/^[0-9]{8}$/.test(msg.pairingCode)) {
            socket.close(1008, "Invalid pairing code");
            return;
          }
          await this.state.storage.put("pendingPairHash", await sha256(msg.pairingCode));
          await this.state.storage.put("pendingPairExpires", Date.now() + 5 * 60 * 1000);
        }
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

  async validToken(token) {
    const expected = await this.state.storage.get("tokenHash");
    const expires = await this.state.storage.get("tokenExpires");
    return !!expected && Number(expires) > Date.now() && constantTimeEqual(await sha256(token), expected);
  }

  async status(request) {
    const auth = request.headers.get("Authorization") || "";
    const token = auth.startsWith("Bearer ") ? auth.slice(7) : "";
    const authorized = token ? await this.validToken(token) : false;
    return Response.json({ connected: !!this.socket && this.socket.readyState === WebSocket.OPEN && this.authenticated, authorized }, { headers: { "Cache-Control": "no-store" } });
  }

  async pair(request) {
    const now = Date.now();
    let windowStart = await this.state.storage.get("pairWindowStart") || 0;
    let attempts = await this.state.storage.get("pairAttempts") || 0;
    if (now - windowStart >= 60000) { windowStart = now; attempts = 0; await this.state.storage.put("pairWindowStart", windowStart); }
    attempts++;
    await this.state.storage.put("pairAttempts", attempts);
    if (attempts > 5) return Response.json({ error: "Too many attempts; wait one minute." }, { status: 429 });
    let body;
    try { body = await request.json(); } catch { return Response.json({ error: "Invalid JSON" }, { status: 400 }); }
    if (typeof body.code !== "string" || !/^[0-9]{8}$/.test(body.code)) return Response.json({ error: "Invalid pairing code" }, { status: 400 });
    const expected = await this.state.storage.get("pendingPairHash");
    const expires = await this.state.storage.get("pendingPairExpires");
    if (!expected || !expires || expires < now || !constantTimeEqual(await sha256(body.code), expected)) return Response.json({ error: "Pairing code is incorrect or expired" }, { status: 401 });
    if (!this.socket || this.socket.readyState !== WebSocket.OPEN) return Response.json({ error: "Phone is not connected" }, { status: 503 });
    const token = randomToken();
    await this.state.storage.put("tokenHash", await sha256(token));
    await this.state.storage.put("tokenExpires", now + 30 * 24 * 60 * 60 * 1000);
    await this.state.storage.delete("pendingPairHash");
    await this.state.storage.delete("pendingPairExpires");
    this.authenticated = true;
    this.socket.send(JSON.stringify({ type: "paired", token }));
    return Response.json({ paired: true, token }, { headers: { "Cache-Control": "no-store" } });
  }

  async forwardCommand(request, internal = false) {
    if (!internal) {
      const auth = request.headers.get("Authorization") || "";
      const token = auth.startsWith("Bearer ") ? auth.slice(7) : "";
      if (!token || !(await this.validToken(token))) return Response.json({ error: "Browser is not paired. Pair again." }, { status: 401 });
    }
    if (!this.authenticated || !this.socket || this.socket.readyState !== WebSocket.OPEN) return Response.json({ error: "Phone is not connected and paired" }, { status: 503 });
    let command;
    try { command = await request.json(); } catch { return Response.json({ error: "Invalid JSON" }, { status: 400 }); }
    if (!validCommand(command)) return Response.json({ error: "Invalid command payload" }, { status: 400 });
    if (this.seen.has(command.commandId)) return Response.json({ duplicate: true });
    this.seen.add(command.commandId);
    if (this.seen.size > 256) this.seen.delete(this.seen.values().next().value);
    this.socket.send(JSON.stringify(command));
    return Response.json({ accepted: true, commandId: command.commandId }, { headers: { "Cache-Control": "no-store" } });
  }
}

function pageHeaders() {
  return { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff", "Referrer-Policy": "no-referrer" };
}
function validCommand(c) {
  if (!c || typeof c !== "object" || typeof c.commandId !== "string" || c.commandId.length < 8 || c.commandId.length > 80) return false;
  if (c.type === "stop") return true;
  if (c.type !== "control" || !Array.isArray(c.keys) || c.keys.length > 7 ||
      !c.keys.every(k => ["forward","back","left","right","jump","sneak","sprint"].includes(k)) ||
      new Set(c.keys).size !== c.keys.length || !Number.isInteger(c.durationTicks) || c.durationTicks < 1 || c.durationTicks > 20) return false;
  const yaw = c.yawDelta === undefined ? 0 : c.yawDelta, pitch = c.pitchDelta === undefined ? 0 : c.pitchDelta;
  return Number.isFinite(yaw) && Number.isFinite(pitch) && Math.abs(yaw) <= 45 && Math.abs(pitch) <= 45;
}
async function sha256(value) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, "0")).join("");
}
function constantTimeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0; for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}
function randomToken() {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  return btoa(String.fromCharCode(...bytes)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/health" && request.method === "GET") return Response.json({ service: "m1-control-bridge", status: "online", control: "dashboard" }, { headers: { "Cache-Control": "no-store" } });
    if (url.pathname === "/pair" && request.method === "GET") return new Response(PAIR_PAGE, { headers: pageHeaders() });
    const id = env.M1_RELAY.idFromName(DEVICE_ID);
    const stub = env.M1_RELAY.get(id);
    if (["/ws", "/pair", "/status", "/command"].includes(url.pathname)) return stub.fetch(request);
    return new Response("Not found", { status: 404 });
  },
  async queue(batch, env) {
    const id = env.M1_RELAY.idFromName(DEVICE_ID), stub = env.M1_RELAY.get(id);
    for (const message of batch.messages) {
      const response = await stub.fetch("https://relay/queue-command", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(message.body) });
      if (!response.ok) message.retry({ delaySeconds: 2 }); else message.ack();
    }
  }
};