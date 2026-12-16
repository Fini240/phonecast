package de.finn.phonecast

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject

/**
 * Small local history of files you really sent or received (Share sheet, Home, queued shares, files dropped
 * on the phone). Off until opted in; stored only in this app's private prefs (name, direction, result, time,
 * computer name; never a path or content), at most [MAX] entries, clearable; turning it off deletes it.
 * Not recorded: screenshots, photo/file browsing, clipboard.
 */
object TransferHistory {
    const val MAX = 50
    private const val FILE = "transfer_history"

    private fun p(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun enabled(c: Context) = p(c).getBoolean("on", false)

    fun setEnabled(c: Context, on: Boolean) {
        if (on) p(c).edit().putBoolean("on", true).apply() else p(c).edit().clear().apply()
    }

    fun clear(c: Context) { p(c).edit().remove("log").apply() }

    /** [incoming] = from a computer to this phone; [ok] false = failed or didn't finish. No-op unless enabled. */
    @Synchronized fun record(c: Context, incoming: Boolean, name: String, ok: Boolean, device: String) {
        val sp = p(c)
        if (!sp.getBoolean("on", false)) return
        val old = try { JSONArray(sp.getString("log", "[]")) } catch (_: Exception) { JSONArray() }
        val out = JSONArray()
        out.put(JSONObject().put("in", incoming).put("n", name.take(80)).put("ok", ok).put("t", System.currentTimeMillis()).put("d", device.take(40)))
        for (i in 0 until minOf(old.length(), MAX - 1)) out.put(old.get(i))
        sp.edit().putString("log", out.toString()).apply()
    }

    private fun entries(c: Context): List<JSONObject> = try {
        val a = JSONArray(p(c).getString("log", "[]"))
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    } catch (_: Exception) { emptyList() }

    /** Settings card: opt-in checkbox, the list (newest first), Clear. */
    fun view(a: Activity, u: Ui): View {
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val df = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        fun build() {
            box.removeAllViews()
            box.addView(u.title(tr("Transfer history")))
            val on = enabled(a)
            box.addView(android.widget.CheckBox(a).apply {
                text = tr("Keep a list of sent and received files"); isChecked = on; setTextColor(u.text)
                setOnCheckedChangeListener { _, v -> setEnabled(a, v); build() }
            })
            box.addView(u.hint(tr("Stays on this phone: file name, time and computer. Screenshots, photo browsing and the clipboard aren't listed.")))
            if (!on) return
            val list = entries(a)
            if (list.isEmpty()) { box.addView(u.hint(tr("Nothing yet"))); return }
            list.forEach { e ->
                val ok = e.optBoolean("ok")
                val dir = if (e.optBoolean("in")) tr("From") else tr("To")
                box.addView(u.label(e.optString("n"), 15f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE; setPadding(0, u.dp(8), 0, 0) })
                box.addView(u.label("$dir ${e.optString("d")} · ${df.format(java.util.Date(e.optLong("t")))} · " + (if (ok) tr("Done") else tr("Didn't finish")), 13f, secondary = true))
            }
            box.addView(u.quiet(tr("Clear history")) { clear(a); build() })
        }
        build()
        return u.card(box)
    }
}
