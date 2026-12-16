package de.finn.phonecast

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.widget.Toast
import org.json.JSONObject

/**
 * Opt-in manual backup of harmless preferences to the signed-in account. Never automatic.
 * Whitelist only: video quality and the agent list's filter / notification / read-aloud choices.
 * Restore shows what would change and applies only the ticked differences. Old (video-only) backups still restore.
 */
object SettingsSync {
    private fun toast(a: Activity, m: String) = a.runOnUiThread { Toast.makeText(a, m, Toast.LENGTH_LONG).show() }
    private fun t(en: String, de: String) = Account.t(en, de)
    private fun agents(c: Context) = c.getSharedPreferences("agents", Context.MODE_PRIVATE)
    private val FILTERS = listOf("all", "you", "active", "claude", "codex")

    private fun sizeTxt(v: Int) = if (v == 0) t("native", "nativ") else "$v px"
    private fun onOff(v: Boolean) = if (v) t("on", "an") else t("off", "aus")

    /** One restorable item: current vs. backed-up value as text, plus how to apply it. */
    private class Item(val label: String, val now: String, val then: String, val apply: () -> Unit, val video: Boolean = false)

    private fun current(a: Activity) = JSONObject()
        .put("maxSize", Prefs.maxSize(a)).put("bitrateMbps", Prefs.bitrateMbps(a))
        .put("agentFilter", agents(a).getString("filter", "all")).put("agentLive", AgentsLive.enabled(a))
        .put("agentSpeakDone", agents(a).getBoolean("speakDone", false))

    fun push(a: Activity) {
        val labels = arrayOf(t("Video resolution and bitrate", "Videoauflösung und Bitrate"),
            t("Agent list: filter, notification, read aloud", "Agentenliste: Filter, Benachrichtigung, Vorlesen"))
        val on = booleanArrayOf(true, true)
        AlertDialog.Builder(a).setTitle(t("Back up settings?", "Einstellungen sichern?"))
            .setMultiChoiceItems(labels, on) { _, i, v -> on[i] = v }
            .setNegativeButton(t("Cancel", "Abbrechen"), null)
            .setPositiveButton(t("Back up", "Sichern")) { _, _ ->
                val c = current(a); val s = JSONObject()
                if (on[0]) listOf("maxSize", "bitrateMbps").forEach { s.put(it, c.get(it)) }
                if (on[1]) listOf("agentFilter", "agentLive", "agentSpeakDone").forEach { s.put(it, c.get(it)) }
                if (s.length() == 0) return@setPositiveButton
                Account.preferences(a, JSONObject().put("settings", s)) { _, err ->
                    toast(a, if (err == null) t("Settings backed up (replaces the previous backup)", "Einstellungen gesichert (ersetzt die vorherige Sicherung)")
                        else t("Backup failed: $err", "Sicherung fehlgeschlagen: $err"))
                }
            }.show()
    }

    fun pull(a: Activity) {
        Account.preferences(a, JSONObject()) { r, err ->
            val s = r?.optJSONObject("settings")
            a.runOnUiThread {
                if (err != null || r == null) { toast(a, t("Restore failed: ${err ?: "no answer"}", "Wiederherstellung fehlgeschlagen: ${err ?: "keine Antwort"}")); return@runOnUiThread }
                if (s == null) { toast(a, t("No backup on this account yet", "Noch keine Sicherung in diesem Konto")); return@runOnUiThread }
                val items = ArrayList<Item>()
                val size = s.optInt("maxSize", -1)
                if (s.has("maxSize") && (size == 0 || size in 320..7680) && size != Prefs.maxSize(a))
                    items += Item(t("Resolution", "Auflösung"), sizeTxt(Prefs.maxSize(a)), sizeTxt(size), { Prefs.setMaxSize(a, size) }, true)
                val mbps = s.optInt("bitrateMbps", -1)
                if (s.has("bitrateMbps") && mbps in 1..100 && mbps != Prefs.bitrateMbps(a))
                    items += Item(t("Bitrate", "Bitrate"), "${Prefs.bitrateMbps(a)} Mbps", "$mbps Mbps", { Prefs.setBitrateMbps(a, mbps) }, true)
                val f = s.optString("agentFilter")
                val nowF = agents(a).getString("filter", "all")
                if (f in FILTERS && f != nowF)
                    items += Item(t("Agent filter", "Agentenfilter"), nowF ?: "all", f, { agents(a).edit().putString("filter", f).apply() })
                if (s.has("agentLive")) { val v = s.optBoolean("agentLive"); if (v != AgentsLive.enabled(a))
                    items += Item(t("Agent notification", "Agent-Benachrichtigung"), onOff(AgentsLive.enabled(a)), onOff(v), {
                        agents(a).edit().putBoolean("live", v).apply(); AgentsLive.cancel(a); AgentsLive.update(a) }) }
                if (s.has("agentSpeakDone")) { val v = s.optBoolean("agentSpeakDone"); val now = agents(a).getBoolean("speakDone", false); if (v != now)
                    items += Item(t("Read answers aloud", "Antworten vorlesen"), onOff(now), onOff(v), { agents(a).edit().putBoolean("speakDone", v).apply() }) }
                if (items.isEmpty()) { toast(a, t("Backup matches this phone, nothing to restore", "Sicherung stimmt mit diesem Telefon überein")); return@runOnUiThread }
                val whenTxt = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(r.optLong("changedAt")))
                val on = BooleanArray(items.size) { true }
                AlertDialog.Builder(a).setTitle(t("Restore settings?", "Einstellungen wiederherstellen?"))
                    .setMultiChoiceItems(items.map { "${it.label}: ${it.now} → ${it.then}" }.toTypedArray(), on) { _, i, v -> on[i] = v }
                    .setNegativeButton(t("Cancel", "Abbrechen"), null)
                    .setPositiveButton(t("Restore", "Wiederherstellen")) { _, _ ->
                        val picked = items.filterIndexed { i, _ -> on[i] }
                        picked.forEach { it.apply() }
                        if (picked.any { it.video }) CaptureService.instance?.restartVideo()
                        toast(a, t("Restored ${picked.size} setting(s) from $whenTxt", "${picked.size} Einstellung(en) von $whenTxt wiederhergestellt"))
                    }.show()
            }
        }
    }
}
