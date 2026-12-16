// Run: node --test relay/test/account.test.mjs   (Node 22+, no dependencies)
import { register } from "node:module";
import test from "node:test";
import assert from "node:assert/strict";
import { webcrypto } from "node:crypto";

// `cloudflare:workers` only exists in the Workers runtime: resolve it to a tiny stand-in.
register("data:text/javascript," + encodeURIComponent(`
export async function resolve(s, c, n) {
  if (s === "cloudflare:workers") return { url: "data:text/javascript,export class DurableObject { constructor(ctx, env) { this.ctx = ctx; this.env = env; } }", shortCircuit: true };
  return n(s, c);
}`));
const { account, Account } = await import("../src/account.js");

const ORIGIN = "https://phonecast-relay.fini240.workers.dev";
const CLIENT_ID = "test-client.apps.googleusercontent.com";
const hex = (n) => [...webcrypto.getRandomValues(new Uint8Array(n))].map((b) => b.toString(16).padStart(2, "0")).join("");
const b64u = (u8) => Buffer.from(u8).toString("base64url");

// ---- stub Durable Objects ----
class Storage {
  m = new Map(); alarm = null;
  async get(k) { return this.m.has(k) ? structuredClone(this.m.get(k)) : undefined; }
  async put(k, v) { this.m.set(k, structuredClone(v)); }
  async delete(k) { return this.m.delete(k); }
  async deleteAll() { this.m.clear(); }
  async list({ prefix = "", limit = Infinity } = {}) {
    const out = new Map();
    for (const k of [...this.m.keys()].sort()) if (k.startsWith(prefix) && out.size < limit) out.set(k, structuredClone(this.m.get(k)));
    return out;
  }
  async setAlarm(t) { this.alarm = t; }
  async getAlarm() { return this.alarm; }
  async deleteAlarm() { this.alarm = null; }
}
function makeEnv() {
  const objs = new Map();
  const get = (n) => { if (!objs.has(n)) objs.set(n, new Account({ storage: new Storage() }, {})); return objs.get(n); };
  return {
    GOOGLE_CLIENT_ID: CLIENT_ID, objs,
    ACCOUNTS: { idFromName: (n) => n, get: (n) => ({ fetch: (url, init) => get(n).fetch(new Request(url, init)) }) },
  };
}

// ---- fake Google ----
const rsa = await webcrypto.subtle.generateKey({ name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" }, true, ["sign", "verify"]);
const other = await webcrypto.subtle.generateKey({ name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" }, true, ["sign", "verify"]);
const jwk = { ...(await webcrypto.subtle.exportKey("jwk", rsa.publicKey)), kid: "k1", alg: "RS256", use: "sig" };
let jwksFetches = 0;
globalThis.fetch = async (url) => {
  assert.equal(String(url), "https://www.googleapis.com/oauth2/v3/certs");
  jwksFetches++;
  return new Response(JSON.stringify({ keys: [jwk] }), { headers: { "cache-control": "public, max-age=3600" } });
};
async function idToken(nonce, over = {}, { key = rsa.privateKey, header = {} } = {}) {
  const now = Math.floor(Date.now() / 1000);
  const claims = { iss: "https://accounts.google.com", aud: CLIENT_ID, sub: "1234567890", email: "user@example.com", email_verified: true, nonce, iat: now, exp: now + 3600, ...over };
  const h = b64u(Buffer.from(JSON.stringify({ alg: "RS256", kid: "k1", typ: "JWT", ...header })));
  const p = b64u(Buffer.from(JSON.stringify(claims)));
  const sig = await webcrypto.subtle.sign("RSASSA-PKCS1-v1_5", key, Buffer.from(h + "." + p));
  return `${h}.${p}.${b64u(new Uint8Array(sig))}`;
}

// ---- request helpers ----
async function pubKey() {
  const k = await webcrypto.subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, true, ["deriveBits"]);
  return Buffer.from(await webcrypto.subtle.exportKey("raw", k.publicKey)).toString("base64");
}
const call = (env, path, body, { token, headers = {}, method = "POST", raw } = {}) =>
  account(new Request(ORIGIN + path, {
    method, body: method === "GET" ? undefined : raw ?? JSON.stringify(body),
    headers: { ...(method === "GET" ? {} : { "content-type": "application/json" }), ...(token ? { authorization: "Bearer " + token } : {}), ...headers },
  }), env);
const web = (env, p, body, h = {}) => call(env, "/account/web/" + p, body, { headers: { origin: ORIGIN, ...h } });
const nonceOf = (html) => /data-nonce="([0-9a-f]+)"/.exec(html)[1];

// full sign-in: returns {token,id,email}
async function signIn(env, { name = "My Phone", kind = "android", sub, email } = {}) {
  const secret = hex(32);
  const r = await call(env, "/account/start", { secret, name, kind, pub: await pubKey() });
  assert.equal(r.status, 200);
  const { url, code } = await r.json();
  assert.ok(url.startsWith(ORIGIN + "/account/login?l="));
  assert.match(code, /^[A-Z2-9]{3}-[A-Z2-9]{3}$/);
  assert.deepEqual(await (await call(env, "/account/poll", { secret })).json(), { pending: true });
  const page = await account(new Request(url), env);
  assert.equal(page.status, 200);
  const l = new URL(url).searchParams.get("l");
  const nonce = nonceOf(await page.text());
  const over = {}; if (sub) over.sub = sub; if (email) over.email = email;
  const v = await web(env, "verify", { l, credential: await idToken(nonce, over) });
  assert.equal(v.status, 200);
  const { csrf } = await v.json();
  assert.deepEqual(await (await call(env, "/account/poll", { secret })).json(), { pending: true });   // not yet confirmed
  assert.equal((await web(env, "confirm", { l, csrf })).status, 200);
  const p = await call(env, "/account/poll", { secret });
  assert.equal(p.status, 200);
  const out = await p.json();
  assert.match(out.id, /^[0-9a-f]{32}$/);
  assert.match(out.token, /^[0-9a-f]{64}\.[0-9a-f]{64}$/);
  assert.equal((await call(env, "/account/poll", { secret })).status, 401);   // given out once
  return { ...out, secret };
}
const box = () => Buffer.from(webcrypto.getRandomValues(new Uint8Array(60))).toString("base64");

test("sign in, list, send, dismiss, logout", async () => {
  const env = makeEnv();
  const a = await signIn(env, { name: "Pixel" });
  const b = await signIn(env, { name: "Mac", kind: "mac" });
  assert.equal(a.email, "user@example.com");
  assert.equal(a.token.split(".")[0], b.token.split(".")[0]);   // same account
  let l = await (await call(env, "/account/list", {}, { token: a.token })).json();
  assert.deepEqual(l.devices.map((d) => d.name).sort(), ["Mac", "Pixel"]);
  assert.ok(l.devices.every((d) => /^[0-9a-f]{32}$/.test(d.id) && typeof d.seen === "number" && d.pub.length === 88));
  assert.deepEqual(l.messages, []);

  const x = box(), y = box();
  assert.deepEqual(await (await call(env, "/account/send", { to: a.id, box: x }, { token: b.token })).json(), {});
  await call(env, "/account/send", { to: a.id, box: y }, { token: b.token });   // latest per sender wins
  l = await (await call(env, "/account/list", {}, { token: a.token })).json();
  assert.deepEqual(l.messages, [{ from: b.id, box: y }]);
  assert.deepEqual((await (await call(env, "/account/list", {}, { token: b.token })).json()).messages, []);
  assert.equal((await call(env, "/account/send", { to: hex(16), box: x }, { token: b.token })).status, 404);
  await call(env, "/account/dismiss", { from: b.id }, { token: a.token });
  assert.deepEqual((await (await call(env, "/account/list", {}, { token: a.token })).json()).messages, []);

  assert.deepEqual(await (await call(env, "/account/logout", {}, { token: b.token })).json(), {});
  assert.equal((await call(env, "/account/list", {}, { token: b.token })).status, 401);
  l = await (await call(env, "/account/list", {}, { token: a.token })).json();
  assert.deepEqual(l.devices.map((d) => d.name), ["Pixel"]);
  await call(env, "/account/logout", {}, { token: a.token });
  for (const o of env.objs.values()) if (o.ctx.storage.m.size) assert.fail("storage should be empty after the last logout");
});

test("accounts are isolated and stored tokens are hashed", async () => {
  const env = makeEnv();
  const a = await signIn(env, { sub: "111", email: "a@example.com" });
  const b = await signIn(env, { sub: "222", email: "b@example.com" });
  assert.equal((await call(env, "/account/send", { to: a.id, box: box() }, { token: b.token })).status, 404);
  const [ukey, secret] = a.token.split(".");
  // right account, wrong secret / right secret, wrong account
  assert.equal((await call(env, "/account/list", {}, { token: ukey + "." + hex(32) })).status, 401);
  assert.equal((await call(env, "/account/list", {}, { token: b.token.split(".")[0] + "." + secret })).status, 401);
  assert.equal((await call(env, "/account/list", {})).status, 401);
  assert.equal((await call(env, "/account/list", {}, { headers: { authorization: "Bearer nope" } })).status, 401);
  const dump = JSON.stringify([...env.objs.values()].map((o) => [...o.ctx.storage.m]));
  assert.ok(!dump.includes(secret));
  assert.ok(!dump.includes("a@example.com"));   // no email at rest once polled
});

test("google token checks", async () => {
  const env = makeEnv();
  const bad = async (over, opts, label, expected = 401) => {
    const secret = hex(32);
    const { url } = await (await call(env, "/account/start", { secret, name: "P", kind: "android", pub: await pubKey() })).json();
    const l = new URL(url).searchParams.get("l");
    const nonce = nonceOf(await (await account(new Request(url), env)).text());
    const n = over.nonce === undefined ? nonce : over.nonce;
    const tok = typeof over === "string" ? over : await idToken(n, over, opts);
    const r = await web(env, "verify", { l, credential: tok });
    assert.equal(r.status, expected, label);
    assert.deepEqual(await (await call(env, "/account/poll", { secret })).json(), { pending: true }, label);
  };
  const now = Math.floor(Date.now() / 1000);
  await bad({ nonce: "0".repeat(32) }, {}, "nonce");
  await bad({ aud: "other" }, {}, "aud");
  await bad({ aud: [CLIENT_ID] }, {}, "aud array");
  await bad({ iss: "https://evil.example" }, {}, "iss");
  await bad({ exp: now - 600, iat: now - 4200 }, {}, "expired");
  await bad({ iat: now + 3600, exp: now + 7200 }, {}, "from the future");
  await bad({ iat: now - 3000, exp: now + 600 }, {}, "too old");
  await bad({ email_verified: false }, {}, "unverified");
  await bad({}, { key: other.privateKey }, "wrong signature");
  await bad({}, { header: { kid: "unknown" } }, "unknown kid");
  await bad({}, { header: { alg: "none" } }, "alg");
  await bad("a.b.c", {}, "garbage");
  await bad("x".repeat(9000), {}, "huge", 400);
  // jwks is cached; an unknown kid refetches at most once a minute
  assert.ok(jwksFetches <= 2, "jwks fetches: " + jwksFetches);
});

test("login page escapes and is locked down; web calls need same origin", async () => {
  const env = makeEnv();
  const secret = hex(32);
  const evil = `<img src=x onerror=alert(1)>"'`;
  const { url } = await (await call(env, "/account/start", { secret, name: evil, kind: "linux", pub: await pubKey() })).json();
  const page = await account(new Request(url), env);
  const html = await page.text();
  assert.ok(!html.includes("<img src=x"));
  assert.ok(html.includes("&lt;img src=x"));
  assert.match(page.headers.get("content-security-policy"), /default-src 'none'.*script-src 'nonce-[0-9a-f]+' https:\/\/accounts\.google\.com\/gsi\/client/);
  assert.equal(page.headers.get("referrer-policy"), "strict-origin");
  assert.equal((await account(new Request(ORIGIN + "/account/login?l=" + "0".repeat(64)), env)).status, 404);
  assert.equal((await account(new Request(ORIGIN + "/account/login?l=zz"), env)).status, 404);

  const l = new URL(url).searchParams.get("l");
  const tok = await idToken(nonceOf(html));
  assert.equal((await call(env, "/account/web/verify", { l, credential: tok })).status, 403);   // no Origin
  assert.equal((await web(env, "verify", { l, credential: tok }, { origin: "https://evil.example" })).status, 403);
  assert.equal((await web(env, "verify", { l, credential: tok }, { "sec-fetch-site": "cross-site" })).status, 403);
  const v = await (await web(env, "verify", { l, credential: tok })).json();
  assert.equal((await web(env, "confirm", { l, csrf: hex(16) })).status, 403);   // wrong csrf
  assert.equal((await web(env, "confirm", { l, csrf: v.csrf })).status, 200);
  assert.equal((await web(env, "cancel", { l })).status, 409);   // already approved
});

test("cancel, replayed token, attempts and expiry", async () => {
  const env = makeEnv();
  const secret = hex(32);
  const start = { secret, name: "P", kind: "windows", pub: await pubKey() };
  const { url } = await (await call(env, "/account/start", start)).json();
  assert.equal((await call(env, "/account/start", start)).status, 409);   // can't overwrite a pending login
  const l = new URL(url).searchParams.get("l");
  const nonce = nonceOf(await (await account(new Request(url), env)).text());
  const tok = await idToken(nonce);
  assert.equal((await web(env, "verify", { l, credential: tok })).status, 200);
  await web(env, "verify", { l, credential: tok });   // retry is fine while unconfirmed
  assert.equal((await web(env, "cancel", { l })).status, 200);
  assert.equal((await web(env, "verify", { l, credential: tok })).status, 409);   // no replay after the login ended
  const p = await call(env, "/account/poll", { secret });
  assert.equal(p.status, 401);
  assert.equal((await p.json()).error, "login cancelled");
  assert.equal((await call(env, "/account/poll", { secret })).status, 401);

  // attempt cap
  const s2 = hex(32);
  const u2 = (await (await call(env, "/account/start", { ...start, secret: s2 })).json()).url;
  const l2 = new URL(u2).searchParams.get("l");
  const results = [];
  for (let i = 0; i < 8; i++) results.push((await web(env, "verify", { l: l2, credential: "a.b.c" })).status);
  assert.deepEqual(results, [401, 401, 401, 401, 401, 401, 429, 429]);

  // expiry, and the alarm cleans up
  const real = Date.now;
  try {
    Date.now = () => real() + 7 * 60_000;
    assert.equal((await call(env, "/account/poll", { secret: s2 })).status, 401);
    assert.equal((await account(new Request(u2), env)).status, 404);
  } finally { Date.now = real; }
  const s3 = hex(32);
  await call(env, "/account/start", { ...start, secret: s3 });
  const obj = env.objs.get([...env.objs.keys()].filter((k) => k.startsWith("L:")).pop());
  try {
    Date.now = () => real() + 7 * 60_000;
    await obj.alarm();
  } finally { Date.now = real; }
  assert.equal(obj.ctx.storage.m.size, 0);
});

test("input validation and caps", async () => {
  const env = makeEnv();
  const pub = await pubKey();
  const s = hex(32);
  for (const bad of [
    { secret: "abc", name: "P", kind: "android", pub },
    { secret: s.toUpperCase(), name: "P", kind: "android", pub },
    { secret: s, name: "", kind: "android", pub },
    { secret: s, name: "x".repeat(65), kind: "android", pub },
    { secret: s, name: "P\u0000", kind: "android", pub },
    { secret: s, name: "P", kind: "ios", pub },
    { secret: s, name: "P", kind: "android", pub: pub.slice(4) },
    { secret: s, name: "P", kind: "android", pub: Buffer.alloc(65, 7).toString("base64") },   // not a point
    { secret: s, name: 5, kind: "android", pub },
  ]) assert.equal((await call(env, "/account/start", bad)).status, 400, JSON.stringify(bad).slice(0, 80));
  assert.equal((await call(env, "/account/start", null, { raw: "[]" })).status, 400);
  assert.equal((await call(env, "/account/start", null, { raw: "{" })).status, 400);
  assert.equal((await call(env, "/account/start", null, { raw: JSON.stringify({ pad: "x".repeat(9000) }) })).status, 400);
  assert.equal((await account(new Request(ORIGIN + "/account/start", { method: "POST", body: "{}" }), env)).status, 400);   // no JSON content type
  assert.equal((await call(env, "/account/start", null, { method: "GET" })).status, 405);
  assert.equal((await call(env, "/account/nope", {})).status, 404);
  const e = await call(env, "/account/poll", { secret: "x" });
  assert.equal(e.status, 400);
  assert.equal(typeof (await e.json()).error, "string");
  assert.equal((await account(new Request(ORIGIN + "/account/start", { method: "POST", headers: { "content-type": "application/json" }, body: "{}" }), { ACCOUNTS: env.ACCOUNTS })).status, 503);

  const a = await signIn(env);
  const b = await signIn(env, { name: "Mac", kind: "mac" });
  assert.equal((await call(env, "/account/send", { to: a.id, box: "A".repeat(4100) }, { token: b.token })).status, 400);
  assert.equal((await call(env, "/account/send", { to: a.id, box: "short" }, { token: b.token })).status, 400);
  assert.equal((await call(env, "/account/send", { to: "x", box: box() }, { token: b.token })).status, 400);
  assert.equal((await call(env, "/account/dismiss", { from: "x" }, { token: b.token })).status, 400);

  // device cap: the 17th sign-in evicts the least recently seen device
  for (let i = 0; i < 15; i++) await signIn(env, { name: "D" + i });
  const l = await (await call(env, "/account/list", {}, { token: b.token })).json();
  assert.equal(l.devices.length, 16);
});

test("messages expire after 10 minutes and the alarm purges them", async () => {
  const env = makeEnv();
  const a = await signIn(env), b = await signIn(env, { name: "Mac", kind: "mac" });
  await call(env, "/account/send", { to: a.id, box: box() }, { token: b.token });
  const obj = env.objs.get("U:" + a.token.split(".")[0]);
  assert.ok(obj.ctx.storage.alarm);
  const real = Date.now;
  try {
    Date.now = () => real() + 9 * 60_000;
    assert.equal((await (await call(env, "/account/list", {}, { token: a.token })).json()).messages.length, 1);
    Date.now = () => real() + 10 * 60_000 + 1;
    assert.equal((await (await call(env, "/account/list", {}, { token: a.token })).json()).messages.length, 0);
    await obj.alarm();
    assert.equal([...obj.ctx.storage.m.keys()].filter((k) => k.startsWith("m:")).length, 0);
    assert.ok(obj.ctx.storage.alarm > Date.now());   // devices remain, so it re-arms
    Date.now = () => real() + 91 * 86_400_000;
    await obj.alarm();   // idle devices are dropped
    assert.equal(obj.ctx.storage.m.size, 0);
  } finally { Date.now = real; }
});

test("mailbox is capped", async () => {
  const env = makeEnv();
  const me = await signIn(env);
  const ids = [];
  for (let i = 0; i < 15; i++) ids.push((await signIn(env, { name: "D" + i })));
  // 16 devices: 16 senders x up to 16 recipients, cap is 64 queued messages
  const all = [me, ...ids];
  let full = 0;
  for (const s of all) for (const r of all) {
    const res = await call(env, "/account/send", { to: r.id, box: box() }, { token: s.token });
    if (res.status === 429) full++; else assert.equal(res.status, 200);
  }
  assert.equal(full, 256 - 64);
});


test("quality backup requires authentication and stays with the signed-in account", async () => {
  const env = makeEnv(), path = "/account/preferences";
  const a = await signIn(env, {sub:"100"}), b = await signIn(env, {sub:"200"});
  const other = await signIn(env, {sub:"100",name:"Second phone"});
  const settings = {maxSize:1920, bitrateMbps:16};
  assert.equal((await call(env,path,{settings})).status,401);
  assert.equal((await call(env,path,{settings},{token:a.token})).status,200);
  assert.deepEqual((await (await call(env,path,{},{token:other.token})).json()).settings,settings);
  assert.equal((await (await call(env,path,{},{token:b.token})).json()).settings,null);
});

test("manage devices, opt-in telemetry, activity and revocation", async () => {
  const env = makeEnv(), a = await signIn(env), b = await signIn(env, { name: "Mac", kind: "mac" });
  const post = (who, route, body = {}) => call(env, "/account/" + route, body, {token:who.token});
  const phone = async () => (await (await post(b, "list")).json()).devices.find(x => x.id === a.id);
  assert.equal((await phone()).battery, undefined);
  assert.equal((await post(a,"list",{battery:104, charging:false, network:"wifi"})).status,400);
  await post(a,"list",{battery:37,charging:true,network:"wifi"});
  assert.equal((await post(b,"manage",{id:a.id,name:"Fold",group:"Home"})).status,200);
  assert.equal((await phone()).group,"Home");
  assert.equal((await phone()).battery,37);
  await post(a,"list",{battery:null,charging:null,network:null});
  assert.equal((await phone()).battery,undefined);
  assert.equal((await post(b,"manage",{id:a.id,group:"a".repeat(25)})).status,400);
  assert.equal((await post(b,"manage",{id:b.id,revoke:true})).status,400);
  await post(b,"manage",{id:a.id,revoke:true});
  assert.equal((await post(a,"list")).status,401);
  const {events} = await (await post(b,"list")).json();
  assert.equal(events[0].kind,"revoked");
  assert.equal(events[0].name,"Fold");
  assert.equal(events[1].kind,"joined");
});
