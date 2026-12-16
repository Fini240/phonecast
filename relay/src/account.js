import { preferences } from "./preferences.js";
// PhoneCast account (protocol v1): Google sign-in for the apps, plus a small encrypted mailbox so a
// computer can send its pairing QR to a phone signed in to the same Google account.
//
// Integration (index.js): `if (url.pathname.startsWith("/account/")) return account(req, env);`
// and `export { Account } from "./account.js";`. wrangler.toml needs a Durable Object binding
// ACCOUNTS -> class Account (a new_sqlite_classes migration) and the plain variable GOOGLE_CLIENT_ID.
//
// Routes (all POST application/json, errors are non-2xx {"error": string}):
//   GET  /account/login?l=<id>   browser page (Google button, code comparison, explicit confirm)
//   POST /account/start          {secret,name,kind,pub} -> {url,code}
//   POST /account/poll           {secret} -> {pending:true} | {token,id,email}   (the result is given out once)
//   POST /account/list           {} -> {devices:[{id,name,kind,pub,seen}], messages:[{from,box}]}
//   POST /account/send           {to,box} -> {}
//   POST /account/dismiss        {from} -> {}
//   POST /account/logout         {} -> {}   (removes only this device's registration)
//   POST /account/web/{verify,confirm,cancel}   used by the login page only (same-origin check)
// The relay never sees the box contents (AES-GCM between the two devices) and stores no Google data
// beyond the 10 minutes of a pending login. Long-lived tokens are only stored as SHA-256 hashes.
// Nothing here logs.
import { DurableObject } from "cloudflare:workers";

const LOGIN_TTL = 6 * 60_000;          // app polls for at most 5 minutes
const MSG_TTL = 10 * 60_000;
const IDLE_TTL = 90 * 86_400_000;      // a device nobody used for 90 days is dropped
const DAY = 86_400_000;
const MAX_DEVICES = 16;
const MAX_MSGS = 64;
const MAX_BODY = 8192;
const MAX_BOX = 4096;
const MAX_ATTEMPTS = 6;                // Google sign-in attempts per pending login
const SEEN_STEP = 15_000;
const SKEW = 60_000;
const MAX_TOKEN_AGE = 10 * 60_000;     // the Google ID token must have been issued just now
const KINDS = new Set(["android", "mac", "windows", "linux"]);
const ISSUERS = new Set(["https://accounts.google.com", "accounts.google.com"]);
const JWKS_URL = "https://www.googleapis.com/oauth2/v3/certs";
const CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";   // 32 symbols, no 0/O/1/I

// ---------- small helpers ----------
const enc = new TextEncoder();
const hex = (u8) => [...u8].map((b) => b.toString(16).padStart(2, "0")).join("");
const randHex = (n) => hex(crypto.getRandomValues(new Uint8Array(n)));
async function sha256hex(s) { return hex(new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(s)))); }
function ctEq(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return d === 0;
}
function b64dec(s) { const bin = atob(s); return Uint8Array.from(bin, (c) => c.charCodeAt(0)); }
function b64enc(u8) { let s = ""; for (const b of u8) s += String.fromCharCode(b); return btoa(s); }
function b64urlDec(s) {
  if (!/^[A-Za-z0-9_-]+$/.test(s)) throw new Error("b64");
  return b64dec(s.replace(/-/g, "+").replace(/_/g, "/") + "=".repeat((4 - (s.length % 4)) % 4));
}
const HEX64 = /^[0-9a-f]{64}$/;
const HEX32 = /^[0-9a-f]{32}$/;

const BASE_HEADERS = { "cache-control": "no-store", "x-content-type-options": "nosniff" };
const json = (obj, status = 200) =>
  new Response(JSON.stringify(obj), { status, headers: { ...BASE_HEADERS, "content-type": "application/json" } });
const err = (status, msg) => json({ error: msg }, status);

async function readJson(req) {
  if (!(req.headers.get("content-type") || "").toLowerCase().startsWith("application/json")) return null;
  const len = Number(req.headers.get("content-length") || 0);
  if (len > MAX_BODY) return null;
  if (!req.body) return null;
  const reader = req.body.getReader(), data = new Uint8Array(MAX_BODY);
  let size = 0;
  while (true) {
    const {value, done} = await reader.read();
    if (done) break;
    if (size + value.length > MAX_BODY) { await reader.cancel(); return null; }
    data.set(value, size);
    size += value.length;
  }
  const text = new TextDecoder().decode(data.subarray(0, size));
  try {
    const v = JSON.parse(text);
    return v && typeof v === "object" && !Array.isArray(v) ? v : null;
  } catch { return null; }
}

function validName(n) {
  return typeof n === "string" && [...n].length >= 1 && [...n].length <= 64 && !/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(n) && n.trim() === n;
}
function validBox(s) {
  return typeof s === "string" && s.length >= 40 && s.length <= MAX_BOX && s.length % 4 === 0 && /^[A-Za-z0-9+/]+={0,2}$/.test(s);
}
async function validPub(s) {
  if (typeof s !== "string" || !/^[A-Za-z0-9+/]{87}=$/.test(s)) return false;
  try {
    const raw = b64dec(s);
    if (raw.length !== 65 || raw[0] !== 4 || b64enc(raw) !== s) return false;
    await crypto.subtle.importKey("raw", raw, { name: "ECDH", namedCurve: "P-256" }, false, []);
    return true;
  } catch { return false; }
}

// ---------- Durable Object calls ----------
async function callDO(env, name, body) {
  const stub = env.ACCOUNTS.get(env.ACCOUNTS.idFromName(name));
  const r = await stub.fetch("https://account.internal/", { method: "POST", body: JSON.stringify(body) });
  let data = {};
  try { data = await r.json(); } catch { /* empty */ }
  return { ok: r.ok, status: r.status, data };
}
const relayErr = (r) => err(r.status >= 400 && r.status < 600 ? r.status : 500, typeof r.data?.error === "string" ? r.data.error : "error");

// ---------- Google ID token ----------
let jwks = { keys: new Map(), until: 0, last: 0, inflight: null };

async function refreshJwks() {
  if (jwks.inflight) return jwks.inflight;
  jwks.inflight = (async () => {
    try {
      jwks.last = Date.now();
      const r = await fetch(JWKS_URL, { signal: AbortSignal.timeout(5000) });
      if (!r.ok) throw new Error("jwks");
      const text = await r.text();
      if (text.length > 65536) throw new Error("jwks");
      const keys = new Map();
      for (const k of JSON.parse(text).keys || []) {
        if (k.kty !== "RSA" || typeof k.kid !== "string" || typeof k.n !== "string" || typeof k.e !== "string") continue;
        if (k.alg && k.alg !== "RS256") continue;
        if (k.use && k.use !== "sig") continue;
        keys.set(k.kid, await crypto.subtle.importKey("jwk", { kty: "RSA", n: k.n, e: k.e, alg: "RS256", ext: true },
          { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["verify"]));
      }
      if (!keys.size) throw new Error("jwks");
      const age = Number(/max-age=(\d+)/.exec(r.headers.get("cache-control") || "")?.[1]) || 3600;
      jwks.keys = keys;
      jwks.until = Date.now() + Math.min(Math.max(age, 300), 86400) * 1000;
    } finally { jwks.inflight = null; }
  })();
  return jwks.inflight;
}
async function googleKey(kid) {
  const now = Date.now();
  if (now >= jwks.until) await refreshJwks();
  else if (!jwks.keys.has(kid) && now - jwks.last > 60_000) await refreshJwks();   // key rotation, at most once a minute
  return jwks.keys.get(kid) || null;
}

class Reject extends Error {}
// Returns {sub,email}. Throws Reject for a bad token, anything else means Google was unreachable.
async function verifyIdToken(jwt, clientId, nonce) {
  if (typeof jwt !== "string" || jwt.length > 8192) throw new Reject();
  const parts = jwt.split(".");
  if (parts.length !== 3) throw new Reject();
  let header, claims, sig;
  try {
    header = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(b64urlDec(parts[0])));
    claims = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(b64urlDec(parts[1])));
    sig = b64urlDec(parts[2]);
  } catch { throw new Reject(); }
  if (!header || header.alg !== "RS256" || typeof header.kid !== "string" || !claims || typeof claims !== "object") throw new Reject();
  const key = await googleKey(header.kid);
  if (!key) throw new Reject();
  if (!(await crypto.subtle.verify("RSASSA-PKCS1-v1_5", key, sig, enc.encode(parts[0] + "." + parts[1])))) throw new Reject();
  const now = Date.now();
  const sec = (v) => (typeof v === "number" && Number.isFinite(v) ? v * 1000 : NaN);
  const exp = sec(claims.exp), iat = sec(claims.iat), nbf = claims.nbf === undefined ? 0 : sec(claims.nbf);
  if (!ISSUERS.has(claims.iss)) throw new Reject();
  if (typeof clientId !== "string" || !clientId || claims.aud !== clientId) throw new Reject();   // aud as a string only
  if (!(exp + SKEW > now) || !(iat - SKEW <= now) || !(iat + MAX_TOKEN_AGE + SKEW > now) || !(nbf - SKEW <= now)) throw new Reject();
  if (typeof claims.nonce !== "string" || !ctEq(claims.nonce, nonce)) throw new Reject();
  if (typeof claims.sub !== "string" || !claims.sub || claims.sub.length > 255) throw new Reject();
  if (typeof claims.email !== "string" || !claims.email || claims.email.length > 320) throw new Reject();
  if (claims.email_verified !== true && claims.email_verified !== "true") throw new Reject();
  return { sub: claims.sub, email: claims.email };
}

// ---------- worker entry ----------
function sameOrigin(req) {
  if (req.headers.get("origin") !== new URL(req.url).origin) return false;
  const sf = req.headers.get("sec-fetch-site");
  return !sf || sf === "same-origin";
}

export async function account(req, env) {
  try {
    const u = new URL(req.url);
    if (!u.pathname.startsWith("/account/")) return err(404, "not found");
    const route = u.pathname.slice("/account/".length);
    if (route === "login") {
      if (req.method !== "GET") return err(405, "method not allowed");
      return await loginPage(req, env, u);
    }
    const known = ["start", "poll", "preferences", "list", "manage", "send", "dismiss", "logout", "web/verify", "web/confirm", "web/cancel"];
    if (!known.includes(route)) return err(404, "not found");
    if (req.method !== "POST") return err(405, "method not allowed");
    if (!env.GOOGLE_CLIENT_ID) return err(503, "not configured");
    if (route.startsWith("web/") && !sameOrigin(req)) return err(403, "forbidden");
    if (route === "start" && env.LOGIN_LIMIT) {
      const rate = await env.LOGIN_LIMIT.limit({key:req.headers.get("cf-connecting-ip") || "unknown"});
      if (!rate.success) return err(429, "Too many sign-in attempts. Try again in a minute.");
    }
    const body = await readJson(req);
    if (!body) return err(400, "bad request");
    switch (route) {
      case "start": return await start(body, env, u);
      case "poll": return await poll(body, env);
      case "web/verify": return await webVerify(body, env);
      case "web/confirm": return await webSimple(body, env, "confirm");
      case "web/cancel": return await webSimple(body, env, "cancel");
      default: return await api(route, body, req, env);
    }
  } catch {
    return err(500, "server error");
  }
}

const loginIdOf = (secret) => sha256hex("phonecast-login-v1:" + secret);

async function start(b, env, u) {
  if (typeof b.secret !== "string" || !HEX64.test(b.secret) || !validName(b.name) || !KINDS.has(b.kind) || !(await validPub(b.pub))) return err(400, "bad request");
  const id = await loginIdOf(b.secret);
  const raw = [...crypto.getRandomValues(new Uint8Array(6))].map((x) => CODE_CHARS[x % 32]).join("");
  const code = raw.slice(0, 3) + "-" + raw.slice(3);
  const r = await callDO(env, "L:" + id, { op: "start", name: b.name, kind: b.kind, pub: b.pub, code, nonce: randHex(16) });
  if (!r.ok) return relayErr(r);
  return json({ url: `${u.origin}/account/login?l=${id}`, code });
}

async function poll(b, env) {
  if (typeof b.secret !== "string" || !HEX64.test(b.secret)) return err(400, "bad request");
  const r = await callDO(env, "L:" + (await loginIdOf(b.secret)), { op: "poll" });
  if (!r.ok) return relayErr(r);
  if (r.data.pending) return json({ pending: true });
  const { sub, email, name, kind, pub } = r.data;
  const ukey = await sha256hex("phonecast-account-v1:" + sub);
  const secret = randHex(32);
  const reg = await callDO(env, "U:" + ukey, { op: "register", name, kind, pub, th: await sha256hex(secret) });
  if (!reg.ok) return relayErr(reg);
  return json({ token: `${ukey}.${secret}`, id: reg.data.id, email });
}

async function webVerify(b, env) {
  if (typeof b.l !== "string" || !HEX64.test(b.l) || typeof b.credential !== "string") return err(400, "bad request");
  const begin = await callDO(env, "L:" + b.l, { op: "begin" });
  if (!begin.ok) return relayErr(begin);
  let who;
  try {
    who = await verifyIdToken(b.credential, env.GOOGLE_CLIENT_ID, begin.data.nonce);
  } catch (e) {
    return e instanceof Reject ? err(401, "Google sign-in was rejected") : err(502, "could not reach Google");
  }
  const csrf = randHex(16);
  const r = await callDO(env, "L:" + b.l, { op: "verified", sub: who.sub, email: who.email, csrfHash: await sha256hex(csrf) });
  if (!r.ok) return relayErr(r);
  return json({ email: who.email, csrf });
}

async function webSimple(b, env, op) {
  if (typeof b.l !== "string" || !HEX64.test(b.l)) return err(400, "bad request");
  let csrfHash;
  if (op === "confirm") {
    if (typeof b.csrf !== "string" || !HEX32.test(b.csrf)) return err(400, "bad request");
    csrfHash = await sha256hex(b.csrf);
  }
  const r = await callDO(env, "L:" + b.l, { op, csrfHash });
  return r.ok ? json({}) : relayErr(r);
}

async function api(route, b, req, env) {
  const m = /^Bearer ([0-9a-f]{64})\.([0-9a-f]{64})$/.exec(req.headers.get("authorization") || "");
  if (!m) return err(401, "unauthorized");
  const msg = { op: route, th: await sha256hex(m[2]) };
  if (route === "manage") {
    if (typeof b.id !== "string" || !HEX32.test(b.id) ||
        (b.name !== undefined && !validName(b.name)) ||
        (b.group !== undefined && b.group !== "" && (!validName(b.group) || [...b.group].length > 24)) ||
        (b.revoke !== undefined && typeof b.revoke !== "boolean")) return err(400, "bad request");
    msg.id = b.id; msg.name = b.name; msg.group = b.group; msg.revoke = b.revoke;
  }
  if (route === "list" && ("battery" in b || "network" in b || "charging" in b)) {
    if (b.battery === null && b.network === null && b.charging === null) msg.status = null;
    else if (Number.isInteger(b.battery) && b.battery >= 0 && b.battery <= 100 &&
             typeof b.charging === "boolean" && ["wifi","cellular","ethernet","other"].includes(b.network))
      msg.status = { battery: b.battery, charging: b.charging, network: b.network };
    else return err(400, "bad status");
  }
  if (route === "preferences") msg.settings = b.settings;
  if (route === "send") {
    if (typeof b.to !== "string" || !HEX32.test(b.to) || !validBox(b.box)) return err(400, "bad request");
    msg.to = b.to; msg.box = b.box;
  } else if (route === "dismiss") {
    if (typeof b.from !== "string" || !HEX32.test(b.from)) return err(400, "bad request");
    msg.from = b.from;
  }
  const r = await callDO(env, "U:" + m[1], msg);
  return r.ok ? json(r.data) : relayErr(r);
}

// ---------- browser page ----------
const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const KIND_LABEL = { android: "Android phone", mac: "Mac", windows: "Windows PC", linux: "Linux PC" };

function pageResponse(html, nonce, status = 200) {
  const csp = [
    "default-src 'none'", "base-uri 'none'", "form-action 'none'", "frame-ancestors 'none'",
    `script-src 'nonce-${nonce}' https://accounts.google.com/gsi/client`,
    `style-src 'nonce-${nonce}' https://accounts.google.com/gsi/style`,
    "frame-src https://accounts.google.com/gsi/", "connect-src 'self' https://accounts.google.com/gsi/", "img-src 'self' data:",
  ].join("; ");
  return new Response(html, { status, headers: {
    ...BASE_HEADERS, "content-type": "text/html; charset=utf-8", "content-security-policy": csp,
    "referrer-policy": "strict-origin", "cross-origin-opener-policy": "same-origin-allow-popups", "x-frame-options": "DENY",
  } });
}

const CSS = `
:root{color-scheme:light dark;--bg:#f4f5f8;--card:#fff;--fg:#14161c;--mute:#5d6472;--line:#dde0e8;--acc:#2f6bff;--ok:#12805c}
@media(prefers-color-scheme:dark){:root{--bg:#0f1115;--card:#181b22;--fg:#eef0f5;--mute:#98a0b0;--line:#2a2f3a;--acc:#6b95ff;--ok:#43c59a}}
*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;padding:20px;background:var(--bg);color:var(--fg);font:16px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
main{width:100%;max-width:420px;background:var(--card);border:1px solid var(--line);border-radius:18px;padding:28px 24px;box-shadow:0 10px 30px rgba(0,0,0,.08)}
h1{font-size:1.3rem;margin:0 0 6px}p{margin:8px 0;color:var(--mute)}[hidden]{display:none!important}
.code{font:600 clamp(1.4rem,8vw,2.2rem)/1.2 ui-monospace,SFMono-Regular,Menlo,monospace;letter-spacing:.12em;text-align:center;margin:18px 0;padding:14px 8px;border-radius:12px;background:var(--bg);border:1px dashed var(--line);color:var(--fg)}
.dev{color:var(--fg);font-weight:600;overflow-wrap:anywhere}#gbtn{display:flex;justify-content:center;margin:18px 0 6px;min-height:44px}
.row{display:flex;gap:10px;margin-top:18px;flex-wrap:wrap}button{flex:1;min-width:130px;font:inherit;font-weight:600;padding:12px 14px;border-radius:12px;border:1px solid var(--line);background:transparent;color:var(--fg);cursor:pointer}
button.pri{background:var(--acc);border-color:var(--acc);color:#fff}button:focus-visible{outline:3px solid var(--acc);outline-offset:2px}
.ok{color:var(--ok)}.bad{color:#d33}small{display:block;margin-top:16px;color:var(--mute)}`;

const JS = `
(()=>{
const app=document.getElementById('app'),L=app.dataset.l,CID=app.dataset.cid,NONCE=app.dataset.nonce;
const $=i=>document.getElementById(i);
function show(s,msg){for(const e of document.querySelectorAll('[data-step]'))e.hidden=e.dataset.step!==s;if(msg)$(s+'-msg').textContent=msg}
async function post(p,b){
  const r=await fetch('/account/web/'+p,{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(b)});
  let d={};try{d=await r.json()}catch(e){}
  if(!r.ok)throw new Error(d.error||'Something went wrong');
  return d;
}
let csrf='';
async function onCred(res){
  show('wait');
  try{const d=await post('verify',{l:L,credential:res.credential});csrf=d.csrf;$('who').textContent=d.email;show('confirm')}
  catch(e){show('signin',e.message)}
}
$('yes').onclick=async()=>{show('wait');try{await post('confirm',{l:L,csrf});show('done')}catch(e){show('error',e.message)}};
$('no').onclick=async()=>{try{await post('cancel',{l:L})}catch(e){}show('cancelled')};
let tries=0;const t=setInterval(()=>{
  if(window.google&&google.accounts&&google.accounts.id){
    clearInterval(t);
    google.accounts.id.initialize({client_id:CID,nonce:NONCE,callback:onCred,auto_select:false,ux_mode:'popup'});
    google.accounts.id.renderButton($('gbtn'),{theme:'outline',size:'large',text:'continue_with',shape:'pill',width:Math.min(280, $("gbtn").clientWidth)});
  }else if(++tries>100){clearInterval(t);show('error','Could not load Google sign-in.')}
},100);
})();`;

async function loginPage(req, env, u) {
  const nonce = randHex(16);
  const l = u.searchParams.get("l") || "";
  const gone = (t, m) => pageResponse(`<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><title>PhoneCast</title><style nonce="${nonce}">${CSS}</style><body><main><h1>${esc(t)}</h1><p>${esc(m)}</p></main>`, nonce, 404);
  if (!env.GOOGLE_CLIENT_ID) return gone("Not available", "Sign-in is not set up on this relay.");
  if (!HEX64.test(l)) return gone("Link expired", "Start the sign-in again from the PhoneCast app.");
  const r = await callDO(env, "L:" + l, { op: "info" });
  if (!r.ok) return gone("Link expired", "Start the sign-in again from the PhoneCast app.");
  const { name, kind, code, nonce: gnonce, state } = r.data;
  if (state !== "pending" && state !== "verified") return gone("Link already used", "Start the sign-in again from the PhoneCast app.");
  const html = `<!doctype html><html lang=en><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><meta name=robots content=noindex>
<title>PhoneCast sign-in</title><style nonce="${nonce}">${CSS}</style>
<body><main id=app data-l="${esc(l)}" data-cid="${esc(env.GOOGLE_CLIENT_ID)}" data-nonce="${esc(gnonce)}">
<div data-step=signin><h1>Sign in to PhoneCast</h1>
<p>Signing in <span class=dev>${esc(name)}</span> (${esc(KIND_LABEL[kind] || "device")}).</p>
<p>Make sure this code is shown in the PhoneCast app:</p><div class=code>${esc(code)}</div>
<div id=gbtn></div><p id=signin-msg class=bad></p>
<small>If you didn't just start this in PhoneCast, close this page.</small></div>
<div data-step=wait hidden><h1>One moment…</h1></div>
<div data-step=confirm hidden><h1>Is this your device?</h1>
<p>Google account: <span class=dev id=who></span></p>
<p>Device: <span class=dev>${esc(name)}</span></p><p>Does the PhoneCast app show this code?</p><div class=code>${esc(code)}</div>
<div class=row><button id=no type=button>No, cancel</button><button id=yes type=button class=pri>Yes, sign in</button></div></div>
<div data-step=done hidden><h1 class=ok>You're signed in</h1><p>Go back to the PhoneCast app. You can close this page.</p></div>
<div data-step=cancelled hidden><h1>Cancelled</h1><p>Nothing was signed in. You can close this page.</p></div>
<div data-step=error hidden><h1 class=bad>That didn't work</h1><p id=error-msg></p><p>Start the sign-in again from the PhoneCast app.</p></div>
</main>
<script nonce="${nonce}" src="https://accounts.google.com/gsi/client" async></script>
<script nonce="${nonce}">${JS}</script>`;
  return pageResponse(html, nonce);
}

// ---------- Durable Object ----------
// One class, two kinds of instance: "L:<loginId>" (one pending sign-in, gone after at most 6 minutes) and
// "U:<hash of Google sub>" (one account: its registered devices and mailbox).
export class Account extends DurableObject {
  async fetch(req) {
    let b;
    try { b = await req.json(); } catch { return Response.json({ error: "bad request" }, { status: 400 }); }
    const isLogin = typeof b.op === "string" && ["start", "info", "begin", "verified", "confirm", "cancel", "poll"].includes(b.op);
    const [status, data] = await (isLogin ? this.login(b) : this.user(b));
    return Response.json(data, { status });
  }

  async alarm() {
    await this.purgeLogin();
    await this.purgeUser();
  }

  // --- pending sign-in ---
  async login(b) {
    const st = this.ctx.storage, now = Date.now();
    let rec = await st.get("login");
    if (rec && now > rec.exp) { await this.wipe(); rec = undefined; }
    if (b.op === "start") {
      if (rec) return [409, { error: "login exists" }];
      rec = { state: "pending", name: b.name, kind: b.kind, pub: b.pub, code: b.code, nonce: b.nonce, attempts: 0, exp: now + LOGIN_TTL };
      await st.put("login", rec);
      await st.setAlarm(rec.exp + 1000);
      return [200, {}];
    }
    if (!rec) return [401, { error: "login expired" }];
    const open = rec.state === "pending" || rec.state === "verified";
    switch (b.op) {
      case "info": return [200, { state: rec.state, name: rec.name, kind: rec.kind, code: rec.code, nonce: rec.nonce }];
      case "begin":
        if (!open) return [409, { error: "login already finished" }];
        if (rec.attempts >= MAX_ATTEMPTS) return [429, { error: "too many attempts" }];
        rec.attempts++;
        await st.put("login", rec);
        return [200, { nonce: rec.nonce }];
      case "verified":
        if (!open) return [409, { error: "login already finished" }];
        Object.assign(rec, { state: "verified", sub: b.sub, email: b.email, csrfHash: b.csrfHash });
        await st.put("login", rec);
        return [200, {}];
      case "confirm":
        if (rec.state !== "verified" || !ctEq(rec.csrfHash, b.csrfHash)) return [403, { error: "forbidden" }];
        rec.state = "approved";
        await st.put("login", rec);
        return [200, {}];
      case "cancel":
        if (!open) return [409, { error: "login already finished" }];
        rec.state = "denied";
        await st.put("login", rec);
        return [200, {}];
      case "poll":
        if (open) return [200, { pending: true }];
        await this.wipe();   // approved or denied: the answer is given out exactly once
        if (rec.state === "denied") return [401, { error: "login cancelled" }];
        return [200, { sub: rec.sub, email: rec.email, name: rec.name, kind: rec.kind, pub: rec.pub }];
    }
    return [400, { error: "bad request" }];
  }

  async wipe() {
    await this.ctx.storage.deleteAll();
    await this.ctx.storage.deleteAlarm();
  }

  async purgeLogin() {
    const rec = await this.ctx.storage.get("login");
    if (!rec) return;
    if (Date.now() > rec.exp) await this.wipe();
    else await this.ctx.storage.setAlarm(rec.exp + 1000);
  }

  // --- account ---
  async user(b) {
    const st = this.ctx.storage, now = Date.now();
    const devs = await st.list({ prefix: "d:" });
    const event = async (kind, id, name) => {
      const prior = await st.get("events") || [];
      await st.put("events", [{ kind, id, name, at: now }, ...prior.slice(0, 19)]);
    };
    if (b.op === "register") {
      if (!validName(b.name) || !KINDS.has(b.kind) || typeof b.th !== "string" || !HEX64.test(b.th)) return [400, { error: "bad request" }];
      if (devs.size >= MAX_DEVICES) {
        const oldest = [...devs].sort((x, y) => x[1].seen - y[1].seen)[0][0];
        await this.dropDevice(oldest.slice(2));
      }
      const id = randHex(16);
      await st.put("d:" + id, { name: b.name, kind: b.kind, pub: b.pub, seen: now, joined: now, th: b.th });
      await event("joined", id, b.name);
      const al = await st.getAlarm();
      if (al === null || al === undefined) await st.setAlarm(now + DAY);
      return [200, { id }];
    }
    let me = null;
    for (const [k, v] of devs) if (ctEq(v.th, b.th)) me = { id: k.slice(2), ...v };
    if (!me) return [401, { error: "unauthorized" }];
    const mine = devs.get("d:" + me.id);
    const changed = b.status !== undefined && JSON.stringify(mine.status ?? null) !== JSON.stringify(b.status);
    const sampleDue = b.status && now - (mine.statusAt || 0) > SEEN_STEP;
    if (now - me.seen > SEEN_STEP || changed || sampleDue) {
      mine.seen = now;
      if (changed || sampleDue) {
        mine.status = b.status;
        mine.statusAt = b.status ? now : 0;
      }
      await st.put("d:" + me.id, mine);
    }
    const live = (m) => now - m.t < MSG_TTL;
    switch (b.op) {
      case "preferences": return preferences(st, me, b);
      case "manage": {
        const device = devs.get("d:" + b.id);
        if (!device) return [404, { error: "unknown device" }];
        if (b.revoke) {
          if (b.id === me.id) return [400, { error: "use sign out on this device" }];
          await this.dropDevice(b.id);
          await event("revoked", b.id, device.name);
        } else {
          if (b.name !== undefined) device.name = b.name;
          if (b.group !== undefined) device.group = b.group;
          await st.put("d:" + b.id, device);
        }
        return [200, {}];
      }
      case "list": {
        const msgs = await st.list({ prefix: "m:" + me.id + ":" });
        return [200, {
          devices: [...devs].map(([k, v]) => ({ id: k.slice(2), name: v.name, kind: v.kind, pub: v.pub, joined: v.joined, group: v.group, ...(now - v.statusAt < 60_000 ? v.status : {}), seen: k.slice(2) === me.id ? now : v.seen })),
          events: await st.get("events") || [],
          messages: [...msgs].filter(([, m]) => live(m)).map(([k, m]) => ({ from: k.split(":")[2], box: m.box })),
        }];
      }
      case "send": {
        if (!devs.has("d:" + b.to)) return [404, { error: "unknown device" }];
        const key = `m:${b.to}:${me.id}`;
        const all = await st.list({ prefix: "m:" });
        if (!all.has(key)) {
          let n = 0;
          for (const [k, m] of all) if (live(m)) n++; else await st.delete(k);
          if (n >= MAX_MSGS) return [429, { error: "mailbox full" }];
        }
        await st.put(key, { box: b.box, t: now });
        const al = await st.getAlarm();
        if (al === null || al === undefined || al > now + MSG_TTL + 1000) await st.setAlarm(now + MSG_TTL + 1000);
        return [200, {}];
      }
      case "dismiss":
        await st.delete(`m:${me.id}:${b.from}`);
        return [200, {}];
      case "logout":
        await this.dropDevice(me.id);
        await event("logout", me.id, me.name);
        if (!(await st.list({ prefix: "d:", limit: 1 })).size) await this.wipe();
        return [200, {}];
    }
    return [400, { error: "bad request" }];
  }

  async dropDevice(id) {
    const st = this.ctx.storage;
    await st.delete("d:" + id);
    for (const k of (await st.list({ prefix: "m:" })).keys()) {
      const [, to, from] = k.split(":");
      if (to === id || from === id) await st.delete(k);
    }
  }

  async purgeUser() {
    const st = this.ctx.storage, now = Date.now();
    const devs = await st.list({ prefix: "d:" }), msgs = await st.list({ prefix: "m:" });
    if (!devs.size && !msgs.size) return;
    for (const [k, v] of devs) if (now - v.seen > IDLE_TTL) await this.dropDevice(k.slice(2));
    for (const [k, m] of await st.list({ prefix: "m:" })) if (now - m.t >= MSG_TTL) await st.delete(k);
    if (!(await st.list({ prefix: "d:", limit: 1 })).size) return this.wipe();
    const hasMsgs = (await st.list({ prefix: "m:", limit: 1 })).size > 0;
    await st.setAlarm(now + (hasMsgs ? MSG_TTL + 1000 : DAY));
  }
}
