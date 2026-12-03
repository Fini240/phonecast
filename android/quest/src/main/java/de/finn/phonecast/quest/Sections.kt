package de.finn.phonecast.quest

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

/** The sections of the main window; each can also be popped out into its own panel ([SectionActivity]). */
enum class Sec(val key: String, val glyph: String, val label: String) {
    OVERVIEW("overview", "◎", "Overview"),
    NOTIFS("notifications", "🔔", "Notifications"),
    MESSAGES("messages", "💬", "Messages"),
    CALLS("calls", "📞", "Calls"),
    CONTACTS("contacts", "👤", "Contacts"),
    PHOTOS("photos", "🖼", "Photos"),
    FILES("files", "📁", "Files"),
    APPS("apps", "▦", "Apps"),
    TRANSFERS("transfers", "⇅", "Transfers"),
    SETTINGS("settings", "⚙", "Settings");
    companion object { fun of(k: String?) = entries.firstOrNull { it.key == k } ?: OVERVIEW }
}

/** Opens [i] as its own panel next to this one (Horizon OS: launch adjacent, new task). */
/** One panel per thing ([key]): opening it again brings the existing panel forward instead of a duplicate. */
fun Activity.openPanel(i: Intent, key: String) = startActivity(i.setData(Uri.parse("phonecast-panel://$key"))
    .addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or Intent.FLAG_ACTIVITY_NEW_DOCUMENT))

fun Activity.openMirror() = openPanel(Intent(this, MirrorActivity::class.java), "phone")
fun Activity.openScreen(os: String) = openPanel(Intent(this, ScreenActivity::class.java).putExtra(ScreenActivity.EXTRA_OS, os), "screen/$os")
fun Activity.openSection(s: Sec) = openPanel(Intent(this, SectionActivity::class.java).putExtra("section", s.key), "section/${s.key}")

/** Builds the section views. [pick] asks the activity for files (ACTION_OPEN_DOCUMENT) and hands back the uris. */
class Sections(private val a: Activity, private val u: Ui, private val pick: ((List<Uri>) -> Unit) -> Unit) {

    fun build(s: Sec): View = when (s) {
        Sec.OVERVIEW -> overview()
        Sec.NOTIFS -> notifications()
        Sec.MESSAGES -> messages()
        Sec.CALLS -> calls()
        Sec.CONTACTS -> contacts()
        Sec.PHOTOS -> photos()
        Sec.FILES -> files()
        Sec.APPS -> apps()
        Sec.TRANSFERS -> transfers()
        Sec.SETTINGS -> settings()
    }

    /** Runs [f] now and whenever the phone's state changes, while [v] is on screen. */
    private fun live(v: View, f: () -> Unit): View {
        val l: () -> Unit = { f() }
        v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(x: View) { Phone.listen(l); f() }
            override fun onViewDetachedFromWindow(x: View) { Phone.unlisten(l) }
        })
        return v
    }

    private fun notConnected(box: LinearLayout): Boolean {
        if (Phone.connected) {
            if (box.tag == "offline") { box.removeAllViews(); box.tag = null }   // the section builds itself again
            return false
        }
        box.removeAllViews(); box.tag = "offline"
        box.addView(u.card(u.title(if (Store.paired(a)) "Not connected to the phone" else "Pair with your phone first"),
            u.hint(if (Store.paired(a)) "Looking for ${Store.str(a, "phoneName") ?: "the phone"}… ${Phone.detail}" else "Settings → enter the PIN from the phone app."),
            *(if (!Store.paired(a)) arrayOf(u.button("Open Settings", filled = true) { if (a is SectionActivity || a !is MainActivity) a.openSection(Sec.SETTINGS) else a.show(Sec.SETTINGS) }) else emptyArray())))
        return true
    }

    private fun page(vararg v: View) = u.scroll(u.vbox(*v, gap = 14).apply { setPadding(u.dp(4), u.dp(4), u.dp(4), u.dp(24)) })

    private fun err(box: ViewGroup, msg: String) { box.removeAllViews(); box.addView(u.card(u.label(msg, secondary = true))) }

    private fun pct(o: JSONObject?, k: String) = o?.optInt(k, -1)?.takeIf { it >= 0 }

    // ---- Overview ----

    private fun overview(): View {
        val phone = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val nowPlaying = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val cast = u.button("") { if (CastService.running) CastService.stop(a) else if (a is MainActivity) a.startCast() else a.startActivity(android.content.Intent(a, MainActivity::class.java).putExtra("open", "cast")) }
        val panels = u.card(u.title("Open in VR"),
            u.hint("Each one opens as its own panel: put them around you and resize them."),
            grid(2,
                u.button("📱  Phone screen", filled = true) { a.openMirror() },
                u.button("🖥  Workspace (phone + Mac + chats)") { workspace() },
                u.button("💻  Mac screen") { a.openScreen("mac") },
                u.button("🪟  PC screen") { a.openScreen("windows") },
                u.button("🔔  Notifications panel") { a.openSection(Sec.NOTIFS) },
                u.button("💬  Messages panel") { a.openSection(Sec.MESSAGES) },
                cast,
            ))
        val tools = u.card(u.title("Phone"), grid(3,
            u.button("Ring phone") { Phone.req("phone.ring", JSONObject().put("on", !Phone.ringing)) },
            u.button("Where is it?") { locate() },
            u.button("Send clipboard") { sendClipboard() },
            u.button("Send files") { pick { Phone.sendFiles(it) } },
            u.button("Do Not Disturb") { Phone.req("dnd.set", JSONObject().put("on", Phone.status?.optBoolean("dnd") != true)) { ok, _, m -> if (!ok) Phone.note(m) } },
            u.button("Phone's website here") { openPhoneWebPage() },
        ))
        val computers = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val content = page(box)
        return live(content) {
            if (notConnected(box)) return@live
            if (box.childCount == 0) { box.addView(phone); box.addView(nowPlaying, lp(14)); box.addView(panels, lp(14)); box.addView(tools, lp(14)); box.addView(computers, lp(14)) }
            cast.text = if (CastService.running) "⏹  Stop showing my view on the Mac" else "🥽  Show my view on the Mac"
            val s = Phone.status
            phone.removeAllViews()
            val bat = pct(s, "battery")
            phone.addView(u.card(
                u.hbox(u.dot(u.green), u.h1(Phone.phoneName)),
                u.label(listOfNotNull(
                    bat?.let { "Battery $it %" + if (s?.optBoolean("charging") == true) " ⚡" else "" },
                    s?.optDouble("batteryTemp")?.takeIf { !it.isNaN() && it > 0 }?.let { "%.0f °C".format(it) },
                    s?.optString("net")?.takeIf { it.isNotEmpty() },
                    s?.optDouble("freeGB")?.takeIf { !it.isNaN() }?.let { "%.0f GB free".format(it) },
                    Phone.rtt.takeIf { it >= 0 }?.let { "link $it ms" },
                ).joinToString("  ·  "), secondary = true),
                u.label(listOfNotNull(
                    if (s?.optBoolean("casting") == true) "Sharing its screen" else null,
                    if (s?.optBoolean("dnd") == true) "Do Not Disturb on" else null,
                    if (Phone.ringing) "Ringing…" else null,
                    if (s?.optBoolean("control") == false) "Mouse & keyboard off on the phone" else null,
                    s?.optString("transfer")?.takeIf { it.isNotEmpty() },
                ).joinToString("  ·  "), 14f, secondary = true).also { u.gone(it, it.text.isEmpty()) },
            ))
            nowPlaying.removeAllViews()
            Phone.media?.let { m ->
                val art = Phone.b64Bitmap(m.optString("art"))
                nowPlaying.addView(u.card(u.title("Now playing"),
                    u.row(m.optString("title"), listOf(m.optString("artist"), m.optString("app")).filter { it.isNotEmpty() }.joinToString(" · "), art, "♪"),
                    u.hbox(u.button("⏮") { Phone.req("media.cmd", JSONObject().put("a", "prev")) },
                        u.button(if (m.optBoolean("playing")) "⏸" else "▶", filled = true) { Phone.req("media.cmd", JSONObject().put("a", "toggle")) },
                        u.button("⏭") { Phone.req("media.cmd", JSONObject().put("a", "next")) })))
            }
            computers.removeAllViews()
            val comps = s?.optJSONArray("computers")
            val list = (0 until (comps?.length() ?: 0)).mapNotNull { comps!!.optJSONObject(it) }.filter { it.optString("os") != "quest" }
            computers.addView(u.card(u.title("Linked computers"),
                *(if (list.isEmpty()) arrayOf(u.hint("None right now. Open PhoneCast on the Mac or PC and they show up here."))
                else list.map { c ->
                    val os = c.optString("os")
                    u.row(c.optString("name"), if (os == "windows") "Windows PC" else "Mac", glyph = if (os == "windows") "🪟" else "💻",
                        trailing = listOf(u.button("Show screen") { a.openScreen(os) }))
                }.toTypedArray())))
        }
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = u.dp(top) }

    /** Equal-width buttons in rows of [cols] (plain LinearLayouts: GridLayout with weights relayouts forever). */
    private fun grid(cols: Int, vararg v: View) = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        v.toList().chunked(cols).forEachIndexed { r, chunk ->
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                chunk.forEachIndexed { i, x -> addView(x, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = u.dp(8) }) }
                repeat(cols - chunk.size) { addView(View(a), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = u.dp(8) }) }
            }, LinearLayout.LayoutParams(-1, -2).apply { if (r > 0) topMargin = u.dp(8) })
        }
    }

    /** VR: the phone, the Mac and the chats side by side, opened in one go. */
    fun workspace() {
        a.openMirror()
        if (Phone.hasComputer("mac")) a.openScreen("mac") else if (Phone.hasComputer("windows")) a.openScreen("windows")
        a.openSection(Sec.MESSAGES)
    }

    private fun locate() {
        Phone.note("Asking the phone where it is…")
        Phone.req("phone.locate") { ok, d, m ->
            if (!ok || d !is JSONObject) { Phone.note(m.ifEmpty { "The phone didn't say" }); return@req }
            val url = "https://www.openstreetmap.org/?mlat=${d.optDouble("lat")}&mlon=${d.optDouble("lon")}#map=17/${d.optDouble("lat")}/${d.optDouble("lon")}"
            try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) { Phone.note("${d.optDouble("lat")}, ${d.optDouble("lon")} (±${d.optInt("acc")} m)") }
        }
    }

    fun sendClipboard() {
        val t = a.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(a)?.toString()
        if (t.isNullOrEmpty()) Phone.note("The headset's clipboard is empty") else Phone.sendClip(t)
    }

    /** "Continue the phone's website": the page the phone's browser has open, here in the headset's browser. */
    private fun openPhoneWebPage() {
        val st = Phone.status?.optJSONObject("web")
        Phone.req("web.url") { ok, d, _ ->
            val url = (d as? String)?.takeIf { ok && it.startsWith("http") } ?: st?.optString("url")?.takeIf { it.startsWith("http") }
            if (url == null) Phone.note("The phone's browser isn't showing a page right now")
            else try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) { Phone.note(url) }
        }
    }

    // ---- Notifications ----

    private fun notifications(): View {
        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val head = u.hbox(u.space(), u.button("Clear all") {
            synchronized(Phone.notifs) { Phone.notifs.keys.toList() }.forEach { Phone.notifAction(it, "dismiss") }
        })
        var sig = "-"
        return live(page(box)) {
            if (notConnected(box)) { sig = "-"; return@live }
            if (box.childCount == 0) { box.addView(head); box.addView(list, lp(10)) }
            val items = synchronized(Phone.notifs) { Phone.notifs.values.toList() }.reversed()
            val nsig = items.joinToString { it.optString("key") + it.optLong("when") }
            if (nsig == sig) return@live
            sig = nsig
            list.removeAllViews()
            if (items.isEmpty()) list.addView(u.card(u.label("No notifications on the phone.", secondary = true)))
            for (o in items) list.addView(notifCard(o), lp(10))
        }
    }

    private fun notifCard(o: JSONObject): View {
        val key = o.optString("key")
        val reply = u.field("Reply…")
        val replyRow = u.hbox(u.weighted(reply), u.button("Send", filled = true) {
            val t = reply.text.toString().trim(); if (t.isEmpty()) return@button
            Phone.notifAction(key, "reply", t); reply.setText(""); Phone.note("Reply sent")
        })
        u.gone(replyRow, true)
        val actions = u.hbox(
            *(if (o.optBoolean("reply")) arrayOf(u.button("Reply") { u.gone(replyRow, false); reply.requestFocus() }) else emptyArray()),
            u.button("Open on phone") { Phone.notifAction(key, "open") },
            u.button("Clear") { Phone.notifAction(key, "dismiss") })
        return u.card(u.row(o.optString("title").ifEmpty { o.optString("app") }, o.optString("text"), Phone.icons[o.optString("pkg")], "🔔"),
            u.label("${o.optString("app")} · ${u.time(o.optLong("when"))}", 13f, secondary = true), actions, replyRow)
    }

    // ---- Messages ----

    private fun messages(): View {
        val root = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        val threads = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val chat = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val chatScroll = u.scroll(chat)
        val input = u.field("Text message", multi = true)
        var current: JSONObject? = null
        val to = u.field("To (number)")
        val sendRow = u.hbox(u.weighted(input), u.button("Send", filled = true) {
            val t = input.text.toString().trim(); if (t.isEmpty()) return@button
            val addr = current?.optString("address") ?: to.text.toString().trim()
            if (addr.isEmpty()) { Phone.note("Who to? Enter a number"); return@button }
            Phone.req("sms.send", JSONObject().put("to", addr).put("text", t)) { ok, _, m ->
                if (ok) { input.setText(""); current?.let { openThread(it, chat, chatScroll) } } else Phone.note(m)
            }
        })
        val right = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(to); addView(chatScroll, LinearLayout.LayoutParams(-1, 0, 1f)); addView(sendRow, lp(8))
        }
        u.gone(to, true)
        val left = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(u.hbox(u.button("New message") { current = null; chat.removeAllViews(); u.gone(to, false); to.requestFocus() },
                u.button("↻") { loadThreads(threads) { t -> current = t; u.gone(to, true); openThread(t, chat, chatScroll) } }))
            addView(u.scroll(threads), LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = u.dp(10) })
        }
        root.addView(left, LinearLayout.LayoutParams(0, -1, 1f))
        root.addView(right, LinearLayout.LayoutParams(0, -1, 1.5f).apply { leftMargin = u.dp(16) })
        var loaded = false
        val outer = FrameLayout(a).apply { addView(root) }
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        outer.addView(box)
        return live(outer) {
            if (notConnected(box)) { u.gone(root, true); loaded = false; return@live }
            box.removeAllViews(); u.gone(root, false)
            if (!loaded) { loaded = true; loadThreads(threads) { t -> current = t; u.gone(to, true); openThread(t, chat, chatScroll) } }
        }
    }

    private fun loadThreads(box: LinearLayout, open: (JSONObject) -> Unit) {
        box.removeAllViews(); box.addView(u.hint("Loading…"))
        Phone.req("sms.threads", JSONObject().put("limit", 80)) { ok, d, m ->
            box.removeAllViews()
            if (!ok || d !is JSONArray) { err(box, m); return@req }
            if (d.length() == 0) box.addView(u.hint("No text messages."))
            for (i in 0 until d.length()) {
                val t = d.getJSONObject(i)
                box.addView(u.row(t.optString("name").ifEmpty { t.optString("address") },
                    (if (t.optBoolean("mine")) "You: " else "") + t.optString("snippet") + "  ·  " + u.time(t.optLong("date")), glyph = "💬") { open(t) }, lp(6))
            }
        }
    }

    private fun openThread(t: JSONObject, chat: LinearLayout, scroll: View) {
        chat.removeAllViews()
        chat.addView(u.title(t.optString("name").ifEmpty { t.optString("address") }))
        Phone.req("sms.thread", JSONObject().put("thread", t.optLong("thread")).put("limit", 200)) { ok, d, m ->
            if (!ok || d !is JSONArray) { chat.addView(u.hint(m)); return@req }
            val msgs = (0 until d.length()).map { d.getJSONObject(it) }.sortedBy { it.optLong("date") }
            for (o in msgs) {
                val mine = o.optBoolean("mine")
                val bubble = u.vbox(gap = 4).apply {
                    setPadding(u.dp(14), u.dp(10), u.dp(14), u.dp(10))
                    background = u.rounded(if (mine) u.accent else u.surface2, 18)
                    Phone.b64Bitmap(o.optString("thumb"))?.let { addView(ImageView(a).apply { setImageBitmap(it); adjustViewBounds = true; maxHeight = u.dp(220) }) }
                    if (o.optString("text").isNotEmpty()) addView(u.label(o.optString("text")).apply { setTextColor(if (mine) u.onAccent else u.text) })
                    addView(u.label(u.time(o.optLong("date")), 12f).apply { setTextColor(if (mine) 0x990B2350.toInt() else u.text2) })
                }
                chat.addView(bubble, LinearLayout.LayoutParams(-2, -2).apply { topMargin = u.dp(8); gravity = if (mine) Gravity.END else Gravity.START; if (mine) leftMargin = u.dp(60) else rightMargin = u.dp(60) })
            }
            (scroll as? android.widget.ScrollView)?.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    // ---- Calls ----

    private fun calls(): View {
        val active = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val number = u.field("Number to call")
        val dial = u.card(u.title("Call from the phone"), u.hbox(u.weighted(number), u.button("Call", filled = true) {
            val n = number.text.toString().trim(); if (n.isNotEmpty()) Phone.req("call.dial", JSONObject().put("number", n)) { ok, _, m -> if (!ok) Phone.note(m) }
        }), u.hint("The call itself happens on the phone (take the headset off or use earbuds paired with the phone)."))
        val log = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        var loaded = false
        return live(page(box)) {
            if (notConnected(box)) { loaded = false; return@live }
            if (box.childCount == 0) { box.addView(active); box.addView(dial, lp(10)); box.addView(log, lp(10)) }
            active.removeAllViews()
            Phone.call?.let { c ->
                val ringing = c.optString("state") == "ringing"
                active.addView(u.card(u.title(if (ringing) "Incoming call" else "On a call"),
                    u.label(c.optString("name").ifEmpty { c.optString("number") }, 22f, bold = true),
                    u.hbox(*(if (ringing) arrayOf(u.button("Answer", filled = true) { Phone.req("call.answer") }) else emptyArray()),
                        u.button(if (ringing) "Decline" else "Hang up") { Phone.req("call.end") })))
            }
            if (!loaded) {
                loaded = true
                log.removeAllViews(); log.addView(u.hint("Loading…"))
                Phone.req("calls.log", JSONObject().put("limit", 150)) { ok, d, m ->
                    log.removeAllViews()
                    if (!ok || d !is JSONArray) { err(log, m); return@req }
                    for (i in 0 until d.length()) {
                        val c = d.getJSONObject(i)
                        val type = c.optString("type")
                        val g = when (type) { "in" -> "↙"; "out" -> "↗"; "missed", "rejected" -> "✕"; else -> "📞" }
                        val dur = c.optLong("duration")
                        log.addView(u.row(c.optString("name").ifEmpty { c.optString("number") },
                            listOf(type, u.time(c.optLong("date")), if (dur > 0) "${dur / 60}:${"%02d".format(dur % 60)}" else "").filter { it.isNotEmpty() }.joinToString(" · "),
                            glyph = g, trailing = listOf(u.button("Call") { Phone.req("call.dial", JSONObject().put("number", c.optString("number"))) })), lp(6))
                    }
                }
            }
        }
    }

    // ---- Contacts ----

    private fun contacts(): View {
        val search = u.field("Search contacts")
        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        var all: List<JSONObject> = emptyList()
        fun render() {
            list.removeAllViews()
            val q = search.text.toString().trim().lowercase()
            val shown = all.filter { q.isEmpty() || it.optString("name").lowercase().contains(q) || it.optJSONArray("numbers").toString().contains(q) }.take(200)
            for (c in shown) {
                val nums = c.optJSONArray("numbers") ?: JSONArray()
                val first = nums.optJSONObject(0)?.optString("n") ?: ""
                list.addView(u.row(c.optString("name"), (0 until nums.length()).joinToString("  ·  ") { nums.getJSONObject(it).let { n -> n.optString("n") + (n.optString("label").takeIf { l -> l.isNotEmpty() }?.let { l -> " ($l)" } ?: "") } }, glyph = "👤",
                    trailing = if (first.isEmpty()) emptyList() else listOf(
                        u.button("Call") { Phone.req("call.dial", JSONObject().put("number", first)) },
                        u.button("Text") { textTo(first) })), lp(6))
            }
            if (shown.isEmpty()) list.addView(u.hint(if (all.isEmpty()) "No contacts." else "Nothing matches."))
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) = render()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        var loaded = false
        return live(page(box)) {
            if (notConnected(box)) { loaded = false; return@live }
            if (box.childCount == 0) { box.addView(search); box.addView(list, lp(10)) }
            if (!loaded) {
                loaded = true
                Phone.req("contacts") { ok, d, m ->
                    if (!ok || d !is JSONArray) { err(list, m); return@req }
                    all = (0 until d.length()).map { d.getJSONObject(it) }.sortedBy { it.optString("name").lowercase() }
                    render()
                }
            }
        }
    }

    private fun textTo(number: String) {
        val input = u.field("Text to $number", multi = true)
        val dlg = android.app.AlertDialog.Builder(a).setTitle("Text message").setView(FrameLayout(a).apply { setPadding(u.dp(20), u.dp(8), u.dp(20), 0); addView(input) })
            .setPositiveButton("Send") { _, _ -> val t = input.text.toString().trim(); if (t.isNotEmpty()) Phone.req("sms.send", JSONObject().put("to", number).put("text", t)) { ok, _, m -> Phone.note(if (ok) "Sent" else m) } }
            .setNegativeButton("Cancel", null).create()
        dlg.show()
    }

    // ---- Photos ----

    private fun photos(): View {
        val gridBox = Cells(5, u.dp(150))
        var offset = 0
        val more = u.button("Load more") { }
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        fun load() {
            more.isEnabled = false
            Phone.req("photos", JSONObject().put("offset", offset).put("limit", 40)) { ok, d, m ->
                more.isEnabled = true
                if (!ok || d !is JSONArray) { Phone.note(m); return@req }
                offset += d.length()
                u.gone(more, d.length() < 40)
                for (i in 0 until d.length()) {
                    val p = d.getJSONObject(i)
                    val cell = FrameLayout(a).apply { background = u.rounded(u.surface2, 10); isClickable = true; setOnClickListener { viewPhoto(p) } }
                    cell.addView(ImageView(a).apply { setImageBitmap(Phone.b64Bitmap(p.optString("thumb"))); scaleType = ImageView.ScaleType.CENTER_CROP }, FrameLayout.LayoutParams(-1, -1))
                    if (p.optBoolean("video")) cell.addView(u.label("▶", 18f).apply { setPadding(u.dp(8), u.dp(4), 0, 0) })
                    gridBox.cell(cell)
                }
            }
        }
        more.setOnClickListener { load() }
        var loaded = false
        return live(page(box)) {
            if (notConnected(box)) { loaded = false; return@live }
            if (box.childCount == 0) { box.addView(gridBox); box.addView(more, lp(10)) }
            if (!loaded) { loaded = true; offset = 0; gridBox.removeAllViews(); load() }
        }
    }

    private fun viewPhoto(p: JSONObject) {
        val img = ImageView(a).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER; setImageBitmap(Phone.b64Bitmap(p.optString("thumb"))) }
        val wrap = FrameLayout(a).apply { setBackgroundColor(0xFF000000.toInt()); addView(img, FrameLayout.LayoutParams(-1, -1)) }
        val dlg = android.app.AlertDialog.Builder(a).setTitle(p.optString("name")).setView(wrap)
            .setPositiveButton("Save to headset") { _, _ -> Phone.download("photo.get", JSONObject().put("uri", p.optString("uri"))) }
            .setNegativeButton("Close", null).create()
        dlg.show()
        if (!p.optBoolean("video")) Phone.fetch("photo.get", JSONObject().put("uri", p.optString("uri"))) { bytes ->
            bytes?.let { b -> decodeSampled(b, 2400)?.let { img.setImageBitmap(it) } }
        }
    }

    private fun decodeSampled(b: ByteArray, max: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        var s = 1; while (o.outWidth / s > max || o.outHeight / s > max) s *= 2
        return BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s })
    }

    // ---- Files ----

    private fun files(): View {
        var path = ""
        val crumbs = u.label("", 15f, secondary = true)
        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        lateinit var load: (String) -> Unit
        load = { p ->
            list.removeAllViews(); list.addView(u.hint("Loading…"))
            Phone.req("files", JSONObject().put("path", p)) { ok, d, m ->
                list.removeAllViews()
                if (!ok || d !is JSONObject) { err(list, m.ifEmpty { "Allow “All files access” for PhoneCast on the phone." }); return@req }
                path = d.optString("path")
                crumbs.text = "Phone storage" + if (path.isNotEmpty()) " / " + path.replace("/", " / ") else ""
                if (path.isNotEmpty()) list.addView(u.row("..", "Up one folder", glyph = "↰") { load(path.substringBeforeLast('/', "")) }, lp(6))
                val items = d.optJSONArray("items") ?: JSONArray()
                val sorted = (0 until items.length()).map { items.getJSONObject(it) }.sortedWith(compareBy({ !it.optBoolean("dir") }, { it.optString("name").lowercase() }))
                for (f in sorted) {
                    val rel = if (path.isEmpty()) f.optString("name") else "$path/${f.optString("name")}"
                    if (f.optBoolean("dir")) list.addView(u.row(f.optString("name"), "${f.optLong("size")} items", glyph = "📁") { load(rel) }, lp(6))
                    else list.addView(u.row(f.optString("name"), "${Phone.human(f.optLong("size"))} · ${u.time(f.optLong("date"))}", glyph = "📄",
                        trailing = listOf(
                            u.button("Download") { Phone.download("file.get", JSONObject().put("path", rel)) },
                            u.button("Delete") { confirm("Delete ${f.optString("name")} on the phone?") { Phone.req("file.delete", JSONObject().put("path", rel)) { ok2, _, m2 -> if (ok2) load(path) else Phone.note(m2) } } })), lp(6))
                }
                if (sorted.isEmpty()) list.addView(u.hint("This folder is empty."))
            }
        }
        val head = u.hbox(u.weighted(crumbs), u.button("Upload here") { pick { Phone.sendFiles(it, path) } }, u.button("↻") { load(path) })
        var loaded = false
        return live(page(box)) {
            if (notConnected(box)) { loaded = false; return@live }
            if (box.childCount == 0) { box.addView(head); box.addView(list, lp(10)) }
            if (!loaded) { loaded = true; load(path) }
        }
    }

    private fun confirm(q: String, yes: () -> Unit) {
        android.app.AlertDialog.Builder(a).setMessage(q).setPositiveButton("Yes") { _, _ -> yes() }.setNegativeButton("Cancel", null).show()
    }

    // ---- Apps ----

    private fun apps(): View {
        val gridBox = Cells(6)
        val search = u.field("Search apps")
        var all: List<JSONObject> = emptyList()
        fun render() {
            gridBox.removeAllViews()
            val q = search.text.toString().trim().lowercase()
            for (o in all.filter { q.isEmpty() || it.optString("name").lowercase().contains(q) }) {
                val cell = u.vbox(gap = 6).apply {
                    gravity = Gravity.CENTER_HORIZONTAL; setPadding(u.dp(6), u.dp(10), u.dp(6), u.dp(10))
                    background = u.rounded(u.surface, 16); isClickable = true
                    setOnClickListener {
                        Phone.req("app.open", JSONObject().put("pkg", o.optString("pkg"))) { ok, _, m -> if (!ok) Phone.note(m) }
                        a.openMirror()
                    }
                }
                cell.addView(ImageView(a).apply { setImageBitmap(Phone.b64Bitmap(o.optString("icon"))) }, LinearLayout.LayoutParams(u.dp(56), u.dp(56)).apply { gravity = Gravity.CENTER_HORIZONTAL })
                cell.addView(u.label(o.optString("name"), 13f).apply { gravity = Gravity.CENTER; maxLines = 2 })
                gridBox.cell(cell)
            }
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) = render()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        var loaded = false
        return live(page(box)) {
            if (notConnected(box)) { loaded = false; return@live }
            if (box.childCount == 0) { box.addView(u.hint("Opens the app on the phone and shows it in the phone-screen panel.")); box.addView(search, lp(8)); box.addView(gridBox, lp(10)) }
            if (!loaded) {
                loaded = true
                Phone.req("apps") { ok, d, m ->
                    if (!ok || d !is JSONArray) { err(gridBox, m); return@req }
                    all = (0 until d.length()).map { d.getJSONObject(it) }.sortedBy { it.optString("name").lowercase() }
                    render()
                }
            }
        }
    }

    // ---- Transfers ----

    private fun transfers(): View {
        val now = u.label("", 15f)
        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val head = u.card(u.title("Send to the phone"),
            u.hint("Files land in the phone's Downloads/PhoneCast. Files from the phone land in the headset's Downloads/PhoneCast; mirror screenshots in Pictures/PhoneCast, recordings in Movies/PhoneCast."),
            u.hbox(u.button("Choose files…", filled = true) { pick { Phone.sendFiles(it) } }, u.button("Send clipboard") { sendClipboard() }))
        return live(page(box)) {
            if (notConnected(box)) return@live
            if (box.childCount == 0) { box.addView(head); box.addView(now, lp(10)); box.addView(list, lp(10)) }
            now.text = Phone.transferNow ?: ""
            u.gone(now, Phone.transferNow == null)
            list.removeAllViews()
            val items = synchronized(Phone.transfers) { Phone.transfers.toList() }
            if (items.isEmpty()) list.addView(u.hint("Nothing sent or received yet."))
            items.take(100).forEach { list.addView(u.row(it.substringBefore(" · "), it.substringAfter(" · ", ""), glyph = if (it.startsWith("↓")) "↓" else "↑"), lp(6)) }
        }
    }

    // ---- Settings ----

    private fun settings(): View {
        val state = u.label("", 16f, bold = true)
        val detail = u.hint("")
        val pin = u.field("PIN from the phone app", Store.str(a, "pin") ?: "", number = true)
        val host = u.field("Phone's address (optional: found on the Wi-Fi by itself)", Store.str(a, "host") ?: "")
        val pairCard = u.card(u.title("Pair with your phone"),
            u.hint("On the phone: open PhoneCast → Settings and read the 6-digit PIN. Both need to be on the same Wi-Fi the first time (or type the phone's Tailscale address)."),
            pin, host,
            u.hbox(u.button("Connect", filled = true) {
                val p = pin.text.toString().trim()
                if (p.length < 4) { Phone.note("Enter the PIN from the phone app"); return@button }
                Phone.pair(p, host.text.toString().trim().ifEmpty { null })
            }, u.button("Forget this phone") { confirm("Forget ${Store.str(a, "phoneName") ?: "the phone"}? You'll need its PIN again.") { Phone.forget(); pin.setText(""); host.setText("") } }),
            state, detail)
        val maxSizes = listOf(0 to "Native", 2560 to "2560", 1920 to "1920", 1600 to "1600", 1280 to "1280")
        val bitrates = listOf(8, 16, 24, 40)
        fun choice(title: String, opts: List<Pair<Int, String>>, key: String, def: Int) = u.vbox(u.label(title),
            u.hbox(*opts.map { (v, l) -> u.button(l, filled = Store.int(a, key, def) == v) { Store.setInt(a, key, v); (a as? MainActivity)?.show(Sec.SETTINGS) } }.toTypedArray(), gap = 6), gap = 6)
        val quality = u.card(u.title("Picture"),
            choice("Phone screen: longest side", maxSizes, "maxSize", 1920),
            choice("Phone screen: quality (Mbit/s)", bitrates.map { it to "$it" }, "bitrate", 16),
            choice("Mac / PC screen: longest side", listOf(3840 to "4K", 2560 to "2560", 1920 to "1920"), "screenLong", 2560),
            u.switch("Phone sound in the headset", Store.bool(a, "audio", true)) { Store.setBool(a, "audio", it) })
        val vr = u.card(u.title("In the headset"),
            u.switch("Phone notifications as headset notifications", Store.bool(a, "banners", true), "With Reply, Open on phone and Clear") { Store.setBool(a, "banners", it) },
            u.switch("Read new notifications aloud", Store.bool(a, "speak", false), "Handy in a game or a film: you hear who wrote without looking") { Store.setBool(a, "speak", it) },
            u.switch("Send copied text to the phone", Store.bool(a, "autoClip", true), "When you copy something in the headset and come back to PhoneCast") { Store.setBool(a, "autoClip", it) })
        val about = u.card(u.title("PhoneCast for Quest " + try { a.packageManager.getPackageInfo(a.packageName, 0).versionName } catch (_: Exception) { "" }),
            u.hint("The phone needs PhoneCast 0.13 or newer to show the Mac and PC screens here."),
            u.button("Check for updates") { Updates.check(a, manual = true) })
        val box = u.vbox(pairCard, quality, vr, about, gap = 14)
        return live(page(box)) {
            state.text = when (Phone.state) {
                Phone.State.CONNECTED -> "Connected to ${Phone.phoneName}" + (Phone.host?.let { " ($it)" } ?: "")
                Phone.State.CONNECTING -> "Connecting…"
                Phone.State.SEARCHING -> "Looking for the phone…"
                Phone.State.BAD_PIN -> "Not connected"
                Phone.State.OFF -> if (Store.paired(a)) "Disconnected" else "Not paired yet"
            }
            state.setTextColor(if (Phone.connected) u.green else if (Phone.state == Phone.State.BAD_PIN) u.red else u.text)
            detail.text = Phone.detail
        }
    }

    /** A grid filled cell by cell: equal-width rows of [cols]; [h] fixed cell height or wrap. */
    private inner class Cells(val cols: Int, val h: Int = -2) : LinearLayout(a) {
        private var row: LinearLayout? = null
        private var inRow = 0
        init { orientation = VERTICAL }
        fun cell(v: View) {
            if (row == null || inRow == cols) {
                row = LinearLayout(a).apply { orientation = HORIZONTAL; weightSum = cols.toFloat() }
                addView(row, LayoutParams(-1, -2)); inRow = 0
            }
            row!!.addView(v, LayoutParams(0, h, 1f).apply { setMargins(u.dp(3), u.dp(3), u.dp(3), u.dp(3)) })
            inRow++
        }
        override fun removeAllViews() { super.removeAllViews(); row = null; inRow = 0 }
    }
}
