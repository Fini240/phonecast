// Opt-in settings backup: one tiny latest copy per account, selected quality and agent preferences.
// Integration: in the Account DO route for POST /account/preferences (after auth) call
//   const [status, data] = await preferences(this.ctx.storage, me, await req.json().catch(() => null));
const num = (v, ok) => (Number.isInteger(v) && ok(v) ? v : undefined);
const FIELDS = {
  maxSize: (v) => num(v, (n) => n === 0 || (n >= 320 && n <= 7680)), // longest side px, 0 = native
  bitrateMbps: (v) => num(v, (n) => n >= 1 && n <= 100),
  agentFilter: (v) => (["all", "you", "active", "claude", "codex"].includes(v) ? v : undefined),
  agentLive: (v) => (typeof v === "boolean" ? v : undefined), // ongoing agent notification
  agentSpeakDone: (v) => (typeof v === "boolean" ? v : undefined),
};

export async function preferences(st, me, b) {
  if (!me || !b || typeof b !== "object" || Array.isArray(b)) return [400, { error: "bad request" }];
  if (b.settings === undefined) {
    const rec = await st.get("prefs");
    return [200, rec ? { settings: rec.settings, changedAt: rec.changedAt } : { settings: null }];
  }
  const s = b.settings;
  if (!s || typeof s !== "object" || Array.isArray(s)) return [400, { error: "bad settings" }];
  const clean = {};
  for (const k of Object.keys(FIELDS)) {
    if (s[k] === undefined) continue;
    const v = FIELDS[k](s[k]);
    if (v === undefined) return [400, { error: "bad " + k }];
    clean[k] = v;
  }
  if (!Object.keys(clean).length) return [400, { error: "nothing to save" }];
  const rec = { settings: clean, changedAt: Date.now() };
  await st.put("prefs", rec);
  return [200, { ok: true, changedAt: rec.changedAt }];
}
