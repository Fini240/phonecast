// Run: node --test relay/test/guest.test.mjs
import test from "node:test";
import assert from "node:assert/strict";
import vm from "node:vm";
import { guest, session } from "../src/guest.js";

const mk = () => { const m = new Map(); return { get: async (k) => m.get(k), put: async (k, v) => void m.set(k, structuredClone(v)), delete: async (k) => void m.delete(k), m }; };
const TS = "a".repeat(64), CT = "QUJD".repeat(10);

test("first offer wins; a second write cannot overwrite it", async () => {
  const st = mk();
  assert.equal((await session(st, 1000, "POST", "offer", TS, { ct: CT }))[0], 200);
  assert.equal((await session(st, 1001, "POST", "offer", "b".repeat(64), { ct: "REVWSUw=".repeat(4) }))[0], 409);
  assert.equal(st.m.get("s").off, CT);
});
test("only one answer is accepted (concurrent receivers) and only the sender can read it", async () => {
  const st = mk();
  await session(st, 0, "POST", "offer", TS, { ct: CT });
  assert.equal((await session(st, 1, "GET", "offer", "", null))[1].taken, false);
  assert.equal((await session(st, 2, "POST", "answer", "", { ct: CT }))[0], 200);
  assert.equal((await session(st, 3, "POST", "answer", "", { ct: CT }))[0], 409);
  assert.equal((await session(st, 4, "GET", "offer", "", null))[1].taken, true);
  assert.equal((await session(st, 5, "GET", "answer", "c".repeat(64), null))[0], 403);
  assert.deepEqual(await session(st, 6, "GET", "answer", TS, null), [200, { ct: CT }]);
});
test("expires after 10 minutes, delete needs the sender token, bad input rejected", async () => {
  const st = mk();
  assert.equal((await session(st, 0, "POST", "offer", "short", { ct: CT }))[0], 400);
  assert.equal((await session(st, 0, "POST", "offer", TS, { ct: "<script>" }))[0], 400);
  await session(st, 0, "POST", "offer", TS, { ct: CT });
  assert.equal((await session(st, 1, "DELETE", "offer", "c".repeat(64), null))[0], 403);
  assert.equal((await session(st, 599999, "GET", "offer", "", null))[0], 200);
  assert.equal((await session(st, 600001, "GET", "offer", "", null))[0], 404);
  assert.equal((await session(st, 600002, "POST", "answer", "", { ct: CT }))[0], 404);
  await session(st, 700000, "POST", "offer", TS, { ct: CT }); // expired slot may be reused
  assert.equal((await session(st, 700001, "DELETE", "offer", TS, null))[0], 200);
  assert.equal((await session(st, 700002, "GET", "offer", "", null))[0], 404);
});
test("page: CSP with nonce, no third-party URLs, script parses; routes guard input", async () => {
  const r = await guest(new Request("https://x.test/share"), {});
  const html = await r.text(), csp = r.headers.get("content-security-policy");
  const n = /nonce-([^']+)'/.exec(csp)[1];
  assert.ok(html.includes(`<script nonce="${n}">`) && !/<script src|https?:\/\/(?!x)/.test(html.replace(/stun:[^"]+/g, "")));
  assert.match(csp, /default-src 'none'/); assert.match(csp, /connect-src 'self'/);
  assert.equal(r.headers.get("cache-control"), "no-store");
  new vm.Script(/<script nonce="[^"]+">([\s\S]*)<\/script>/.exec(html)[1]);
  assert.equal(await guest(new Request("https://x.test/other"), {}), null);
  assert.equal((await guest(new Request("https://x.test/share", { method: "POST" }), {})).status, 405);
  assert.equal((await guest(new Request("https://x.test/share/api/zz/offer"), {})).status, 404);
  const big = new Request("https://x.test/share/api/" + "a".repeat(32) + "/offer", { method: "POST", headers: { "content-length": "99999" }, body: "{}" });
  assert.equal((await guest(big, {})).status, 413);
  let seen; const env = { GUESTS: { idFromName: (n) => n, get: (id) => ({ fetch: async () => (seen = id, new Response("{}")) }) } };
  await guest(new Request("https://x.test/share/api/" + "a".repeat(32) + "/answer"), env);
  assert.equal(seen, "a".repeat(32));
});
