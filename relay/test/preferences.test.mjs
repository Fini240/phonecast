// Run: node --test relay/test/preferences.test.mjs
import test from "node:test";
import assert from "node:assert/strict";
import { preferences } from "../src/preferences.js";
const mk = () => { const m = new Map(); return { get: async (k) => m.get(k), put: async (k, v) => void m.set(k, v), m }; };

test("empty read, write, read back", async () => {
  const st = mk();
  assert.deepEqual(await preferences(st, "u", {}), [200, { settings: null }]);
  const [s, d] = await preferences(st, "u", { settings: { maxSize: 1920, bitrateMbps: 16 } });
  assert.equal(s, 200); assert.ok(d.changedAt > 0);
  const [, r] = await preferences(st, "u", {});
  assert.deepEqual(r.settings, { maxSize: 1920, bitrateMbps: 16 });
});
test("drops unknown keys, rejects bad values and empty writes", async () => {
  const st = mk();
  await preferences(st, "u", { settings: { bitrateMbps: 8, autoClip: true, pcMac: "aa", relayUrl: "x" } });
  assert.deepEqual(st.m.get("prefs").settings, { bitrateMbps: 8 });
  assert.equal((await preferences(st, "u", { settings: { bitrateMbps: 1000 } }))[0], 400);
  assert.equal((await preferences(st, "u", { settings: { maxSize: "1920" } }))[0], 400);
  assert.equal((await preferences(st, "u", { settings: { autoClip: true } }))[0], 400);
  assert.equal((await preferences(st, null, {}))[0], 400);
  assert.equal((await preferences(st, "u", []))[0], 400);
});
test("agent UI prefs are whitelisted and validated; old video-only backups still work", async () => {
  const st = mk();
  await preferences(st, "u", { settings: { agentFilter: "codex", agentLive: false, agentSpeakDone: true, maxSize: 0 } });
  assert.deepEqual(st.m.get("prefs").settings, { maxSize: 0, agentFilter: "codex", agentLive: false, agentSpeakDone: true });
  assert.equal((await preferences(st, "u", { settings: { agentFilter: "evil" } }))[0], 400);
  assert.equal((await preferences(st, "u", { settings: { agentLive: "yes" } }))[0], 400);
  const old = mk(); await preferences(old, "u", { settings: { maxSize: 1280, bitrateMbps: 8 } });
  assert.deepEqual((await preferences(old, "u", {}))[1].settings, { maxSize: 1280, bitrateMbps: 8 });
});
