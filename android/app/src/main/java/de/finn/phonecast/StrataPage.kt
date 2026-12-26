package de.finn.phonecast

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.max

/** The Strata tab: chats with the models on the PC. Folded: list → chat. Unfolded: side by side. */
class StrataPage(private val a: Activity, private val u: Ui) {
    private fun dp(v: Int) = u.dp(v)
    private val prefs = a.getSharedPreferences("strata", Activity.MODE_PRIVATE)
    private val md = Markdown(a, u)
    private val voice = Voice(a)

    val view = FrameLayout(a).apply { setBackgroundColor(u.bg) }
    private val listPane = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val chatPane = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private var open: String? = prefs.getString("open", null)
    private var onScreen = false
    private var query = ""

    private val listener: (String, String?) -> Unit = { what, id ->
        when (what) {
            "list" -> { refreshList(); refreshHead() }
            "chat" -> { if (id == open) renderMessages(); refreshList(); refreshHead() }
            "live" -> { if (id == open) renderLive(); refreshList() }
        }
    }

    fun destroy() { Strata.unlisten(listener); voice.stop() }

    fun visible(on: Boolean) {
        if (on && !onScreen) { Strata.sync(); open?.let { Strata.refresh(it) } }
        onScreen = on
        Strata.foreground = if (on) open else null
        if (on) open?.let { Strata.clearNotification(it) }
    }

    fun back(): Boolean { if (!u.wide && open != null) { openChat(null); return true }; return false }

    fun openChat(chat: String?) {
        // unfolded there is always a chat beside the list
        val id = chat ?: if (u.wide) Strata.newId() else null
        if (id != open) { attached.clear(); renderThumbs(); editing = null }
        open = id
        prefs.edit().putString("open", id).apply()
        Strata.foreground = if (onScreen) id else null
        id?.let { Strata.clearNotification(it); Strata.refresh(it) }
        restoring = true; input.setText(id?.let { prefs.getString("draft.$it", "") } ?: ""); restoring = false
        showPane(); refreshHead(); renderMessages(toEnd = true); refreshList()
    }

    fun newChat() { openChat(Strata.newId()); input.requestFocus() }

    private fun showPane() {
        if (u.wide) return
        listPane.visibility = if (open == null) View.VISIBLE else View.GONE
        chatPane.visibility = if (open == null) View.GONE else View.VISIBLE
    }

    // ================================================================= what the PC is doing

    private class State(val color: Int, val text: String, val action: String? = null, val run: () -> Unit = {})

    private fun state(): State {
        val s = Dashboard.stats
        val e = s?.optJSONObject("engine")
        val active = e?.optString("active")
        return when {
            Dashboard.base.isEmpty() -> State(u.grey, tr("No dashboard address is set. Saved chats stay readable."))
            Dashboard.error != null && Strata.tailscaleOff -> State(u.orange, tr("Tailscale is off on this phone. Saved chats stay readable."), tr("Open Tailscale")) { openTailscale() }
            Dashboard.error != null -> State(u.grey, tr("The dashboard doesn't answer. Saved chats stay readable."))
            s == null -> State(u.grey, tr("Asking the dashboard…"))
            !Dashboard.online -> State(u.grey, tr("The PC is asleep or off. A message wakes it."), tr("Wake")) { act("wake", JSONObject()) }
            Dashboard.os != "linux" -> State(u.orange, tr("The PC is running Windows. Strata needs Linux."), tr("Start Linux")) {
                confirm(tr("Restart into Linux?"), tr("Anything unsaved on the PC may be lost.")) { act("boot", JSONObject().put("os", "linux")) } }
            active == "h3" -> State(u.orange, tr("The GPU is making a video."))
            active == "strata" && e.optString("state") in listOf("loading", "activating") ->
                State(u.orange, tr("{0} is loading", Strata.label(e.optString("model"))) + (e.optJSONObject("load")?.optDouble("pct", -1.0)?.takeIf { it >= 0 }?.let { " · ${it.toInt()} %" } ?: ""))
            active == "strata" -> State(u.green, tr("{0} is ready", Strata.label(e.optString("model"))), tr("Unload")) {
                confirm(tr("Unload Strata?"), tr("Frees the GPU, and the PC can go to sleep again.")) { act("engine", JSONObject().put("engine", "off")) } }
            else -> State(u.grey, tr("The PC is on, no model is loaded."), tr("Load")) { confirmLoad { act("engine", JSONObject().put("engine", "strata").put("model", Strata.model)) } }
        }
    }

    private fun confirmLoad(yes: () -> Unit) = confirm(tr("Load the model now?"), tr("Strata takes the whole GPU. A game, a render or a training running there would suffer."), yes)

    private fun act(path: String, body: JSONObject) = Dashboard.action(path, body) { m -> view.post { toast(m); Dashboard.poll() } }

    private fun openTailscale() {
        val i = a.packageManager.getLaunchIntentForPackage("com.tailscale.ipn") ?: Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.tailscale.ipn"))
        try { a.startActivity(i) } catch (_: Exception) { toast("Couldn't open Tailscale") }
    }

    private val stateDot = View(a)
    private val stateText = u.label("", 13.5f, secondary = true)
    private val stateBtn = TextView(a).apply {
        textSize = 13.5f; setTextColor(u.accent); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER; minHeight = dp(44); setPadding(dp(14), 0, dp(14), 0)
        background = RippleDrawable(ColorStateList.valueOf(0x22000000), null, pill(Color.WHITE, 22))
    }

    /** Once a second while the tab is open. */
    fun tick() {
        Dashboard.poll()
        val s = state()
        stateDot.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(s.color) }
        stateText.text = s.text
        u.gone(stateBtn, s.action == null)
        stateBtn.text = s.action ?: ""
        stateBtn.setOnClickListener { s.run() }
        Strata.sync()
        refreshHead()
        if (open?.let { Strata.live[it] }?.active == true) renderLive()   // the waiting time counts on
        if (++ticks % 30 == 0) refreshList()
    }
    private var ticks = 0

    // ================================================================= list

    private val rows = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(24)) }
    private lateinit var search: EditText
    private var listSig = ""

    private fun buildList() {
        listPane.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(20), dp(16), dp(4))
            addView(u.label("Strata", 30f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(iconButton(R.drawable.ic_add, tr("New chat"), filled = true) { newChat() })
        })
        listPane.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(44)
            setPadding(dp(20), 0, dp(8), 0)
            addView(stateDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(10) })
            addView(stateText, LinearLayout.LayoutParams(0, -2, 1f))
            addView(stateBtn)
        })
        search = EditText(a).apply {
            hint = tr("Search in all chats"); textSize = 15f; setSingleLine(); imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextColor(u.text); setHintTextColor(u.text2); background = pill(u.surface, 22)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setCompoundDrawablesRelativeWithIntrinsicBounds(a.getDrawable(R.drawable.ic_search)!!.mutate().apply { setTint(u.text2) }, null, null, null)
            compoundDrawablePadding = dp(10)
            onChange { query = text.toString().trim().lowercase(); refreshList() }
        }
        listPane.addView(search, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), dp(4), dp(16), dp(4)) })
        listPane.addView(ScrollView(a).apply { addView(rows) }, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun refreshList() {
        val list = Strata.chats.filter { query.isEmpty() || Strata.matches(it, query) }
        val sig = list.joinToString("|") { it.optString("id") + it.optString("title") + it.optDouble("updated") + ago(it) + (Strata.live[it.optString("id")]?.let { l -> l.phase + l.active + l.lost + l.pct.toInt() } ?: "") } + open + query
        if (sig == listSig) return
        listSig = sig
        rows.removeAllViews()
        u.gone(search, Strata.chats.isEmpty())
        if (list.isEmpty()) {
            rows.addView(u.label(if (query.isEmpty()) "No chats yet. Start one with +." else "No chat matches.", 14f, secondary = true).apply {
                gravity = Gravity.CENTER; setPadding(dp(24), dp(48), dp(24), dp(24)) })
            return
        }
        var last = ""
        for (c in list) {
            val g = group(c)
            if (g != last) { rows.addView(u.label(g, 13f, bold = true, secondary = true).apply { setPadding(dp(22), dp(16), dp(20), dp(4)) }); last = g }
            rows.addView(row(c))
        }
    }

    private fun row(c: JSONObject): View {
        val id = c.optString("id")
        val l = Strata.live[id]
        val r = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(56)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = RippleDrawable(ColorStateList.valueOf(if (u.dark) 0x22FFFFFF else 0x14000000), if (id == open && u.wide) pill(u.tonalBg, 18) else null, pill(Color.WHITE, 18))
            setOnClickListener { openChat(id) }
            setOnLongClickListener { chatMenu(it, id); true }
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(u.label("", 15.5f).apply { text = c.optString("title"); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(u.label("", 12f, secondary = true).apply { text = ago(c); setPadding(dp(8), 0, 0, 0) })
            })
            if (l != null && (l.active || l.need != null)) addView(u.label("", 13f).apply { text = if (l.active) phaseText(l, time = false) else tr("Needs you"); setTextColor(if (l.active) u.accent else u.orange) })
        }
        return FrameLayout(a).apply { setPadding(dp(8), 0, dp(8), 0); addView(r) }
    }

    private fun group(c: JSONObject): String {
        val t = (c.optDouble("updated", 0.0) * 1000).toLong()
        val days = java.time.temporal.ChronoUnit.DAYS.between(day(t), java.time.LocalDate.now())
        return when { days <= 0 -> tr("Today"); days == 1L -> tr("Yesterday"); days < 7 -> tr("Last 7 days"); days < 30 -> tr("Last 30 days")
            else -> java.text.SimpleDateFormat("LLLL yyyy", java.util.Locale.getDefault()).format(java.util.Date(t)) }
    }
    private fun day(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalDate()

    private fun ago(c: JSONObject): String {
        val ms = (c.optDouble("updated", 0.0) * 1000).toLong()
        val s = (System.currentTimeMillis() - ms) / 1000
        return when {
            s < 60 -> tr("now"); s < 3600 -> tr("{0} min", s / 60)
            day(ms) == java.time.LocalDate.now() -> android.text.format.DateFormat.getTimeFormat(a).format(java.util.Date(ms))
            else -> java.text.SimpleDateFormat("d MMM", java.util.Locale.getDefault()).format(java.util.Date(ms))
        }
    }

    // ================================================================= chat

    private val chatTitle = u.label("", 17f, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val chatSub = u.label("", 12.5f, secondary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val scroll = ScrollView(a).apply { isFillViewport = true }
    private val msgs = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(20)) }
    private val rendered = ArrayList<String>()
    private val liveBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val modelChip = chip { pickModel() }
    private val thinkChip = chip { pickThinking() }
    private val webChip = chip { Strata.web = !Strata.web; refreshChips() }
    private val thumbs = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
    /** Pictures ({name,url}) and text files ({name,text}) for the next question. */
    private val attached = ArrayList<JSONObject>()
    private lateinit var input: EditText
    private lateinit var sendBtn: ImageView
    private val editBar = u.label("", 13f, secondary = true).apply { setPadding(dp(22), dp(6), dp(22), 0); setOnClickListener { editing = null; input.setText(""); refreshSend() } }
    /** Rewriting an earlier question: how many messages stay before it. */
    private var editing: Int? = null
    private var restoring = false

    private fun chip(run: () -> Unit) = TextView(a).apply {
        textSize = 13f; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); gravity = Gravity.CENTER
        minHeight = dp(40); setPadding(dp(14), 0, dp(14), 0); maxLines = 1
        setOnClickListener { run() }
    }

    private fun buildChat() {
        chatPane.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(8), dp(4), dp(8))
            if (!u.wide) addView(iconButton(R.drawable.ic_back, tr("Back")) { openChat(null) })
            addView(LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(if (u.wide) 16 else 4), 0, dp(4), 0); addView(chatTitle); addView(chatSub) }, LinearLayout.LayoutParams(0, -2, 1f))
            if (!u.wide) addView(iconButton(R.drawable.ic_add, tr("New chat")) { newChat() })
            addView(iconButton(R.drawable.ic_more, tr("More")) { v -> open?.let { chatMenu(v, it) } })
        })
        scroll.addView(msgs)
        chatPane.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        chatPane.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(thumbs.apply { setPadding(dp(14), 0, dp(14), 0) }) })
        chatPane.addView(editBar)
        chatPane.addView(HorizontalScrollView(a).apply {
            isHorizontalScrollBarEnabled = false
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), dp(6), dp(12), 0)
                listOf(modelChip, thinkChip, webChip).forEach { addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }) }
            })
        })
        input = EditText(a).apply {
            hint = tr("Message"); textSize = 16f; minLines = 1; maxLines = 7
            setTextColor(u.text); setHintTextColor(u.text2); background = pill(u.surface, 22)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE or EditorInfo.TYPE_TEXT_FLAG_CAP_SENTENCES or EditorInfo.TYPE_TEXT_FLAG_AUTO_CORRECT
            onChange { if (!restoring) open?.let { prefs.edit().putString("draft.$it", text.toString()).apply() }; refreshSend() }
        }
        sendBtn = ImageView(a).apply {
            imageTintList = ColorStateList.valueOf(u.onAccent)
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(u.accent) }, null)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { when { answering() -> open?.let { Strata.stop(it) }; input.text.isBlank() && attached.isEmpty() -> dictate(); else -> send() } }
        }
        chatPane.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(dp(8), dp(6), dp(10), dp(10))
            addView(iconButton(R.drawable.ic_photo, tr("Attach")) { v ->
                PopupMenu(a, v).apply {
                    menu.add(0, 1, 0, tr("Photos")); menu.add(0, 2, 0, tr("Text file"))
                    setOnMenuItemClickListener { pick(it.itemId == 1); true }; show()
                }
            })
            addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(8), 0) })
            addView(sendBtn, LinearLayout.LayoutParams(dp(46), dp(46)))
        })
        refreshChips(); refreshSend()
    }

    private fun answering() = open?.let { Strata.live[it] }?.active == true

    private fun refreshSend() {
        val empty = input.text.isBlank() && attached.isEmpty()
        val (icon, what) = when { answering() -> R.drawable.ic_stop to "Stop"; empty && !voice.listening -> R.drawable.ic_mic to "Dictate"; empty -> R.drawable.ic_stop to "Stop"; else -> R.drawable.ic_send to "Send" }
        sendBtn.setImageResource(icon); sendBtn.contentDescription = tr(what)
        editBar.text = tr("Rewriting your question. What came after it is replaced.") + "  ✕"
        u.gone(editBar, editing == null)
    }

    private val levels = listOf("none" to "Off", "low" to "Short", "medium" to "Medium", "high" to "Long")

    private fun refreshChips() {
        fun paint(c: TextView, s: String, on: Boolean) {
            c.text = s; c.isSelected = on
            c.setTextColor(if (on) u.onTonal else u.text2)
            c.background = RippleDrawable(ColorStateList.valueOf(0x22000000), pill(if (on) u.tonalBg else Color.TRANSPARENT, 20, if (on) 0 else u.divider), pill(Color.WHITE, 20))
        }
        paint(modelChip, (if (Strata.model.isEmpty()) tr("Loaded model") else Strata.label(Strata.model)) + "  ▾", true)
        paint(thinkChip, tr("Thinking: {0}", tr(levels.first { it.first == Strata.thinking }.second)) + "  ▾", Strata.thinking != "none")
        paint(webChip, tr(if (Strata.web) "Web search on" else "Web search off"), Strata.web)
    }

    private fun pickModel() {
        val list = listOf(Strata.Model("", tr("Whichever is loaded"))) + Strata.models
        themed().setTitle(tr("Model")).setSingleChoiceItems(list.map { it.label }.toTypedArray(), list.indexOfFirst { it.id == Strata.model }) { d, i -> Strata.model = list[i].id; refreshChips(); d.dismiss() }.show()
    }

    private fun pickThinking() {
        themed().setTitle(tr("How long it thinks before answering")).setSingleChoiceItems(levels.map { tr(it.second) }.toTypedArray(), levels.indexOfFirst { it.first == Strata.thinking }) { d, i -> Strata.thinking = levels[i].first; refreshChips(); d.dismiss() }.show()
    }

    private fun refreshHead() {
        val id = open
        chatTitle.text = Strata.chats.firstOrNull { it.optString("id") == id }?.optString("title") ?: tr("New chat")
        chatSub.text = state().text
        refreshSend()
    }

    // ---- messages ----

    private fun key(m: JSONObject) = listOf("role", "time", "mid", "error", "unsent", "stopped", "partial").joinToString("|") { m.optString(it) } + m.optString("text").hashCode()

    private fun renderMessages(toEnd: Boolean = false) {
        val id = open
        if (id == null) { msgs.removeAllViews(); rendered.clear(); if (u.wide) msgs.addView(hello()); return }
        val list = Strata.messages(Strata.chat(id))
        val live = Strata.live[id]
        // while an answer is written, its half-stored copy stays out: the live view shows more
        val shown = if (live?.active == true && list.lastOrNull()?.optString("role") == "assistant") list.dropLast(1) else list
        val keys = shown.mapIndexed { i, m -> key(m) + (i == shown.size - 1 && live == null) }
        val atEnd = toEnd || !scroll.canScrollVertically(1)
        msgs.removeView(liveBox)
        var same = 0
        while (same < keys.size && same < rendered.size && keys[same] == rendered[same]) same++
        if (same == 0) msgs.removeAllViews() else while (msgs.childCount > same) msgs.removeViewAt(msgs.childCount - 1)
        while (rendered.size > same) rendered.removeAt(rendered.size - 1)
        for (i in same until shown.size) { msgs.addView(bubble(id, shown[i], i, i == shown.size - 1 && live == null)); rendered += keys[i] }
        if (shown.isEmpty() && live == null) msgs.addView(hello())
        msgs.addView(liveBox)
        liveBody = null
        liveBox.removeAllViews()
        renderLive(atEnd)
        if (atEnd) toBottom()
    }

    private fun toBottom() = scroll.post { scroll.scrollTo(0, max(0, msgs.height - scroll.height)) }

    private fun hello() = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        setPadding(dp(24), dp(72), dp(24), dp(24))
        addView(u.label("Ask your own model", 20f, bold = true).apply { gravity = Gravity.CENTER })
        addView(u.label("If the PC sleeps, your message wakes it. That can take a few minutes; you can lock the phone meanwhile.", 14f, secondary = true).apply { gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0) })
    }

    private fun bubble(id: String, m: JSONObject, i: Int, last: Boolean): View = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(12), 0, 0)
        if (m.optString("role") == "user") {
            gravity = Gravity.END
            m.optJSONArray("images")?.let { p -> for (k in 0 until p.length()) picture(p.optJSONObject(k))?.let { addView(it) } }
            m.optJSONArray("files")?.let { f -> for (k in 0 until f.length()) addView(u.label("📄 " + f.optJSONObject(k)?.optString("name"), 13f, secondary = true)) }
            if (m.optString("text").isNotEmpty()) addView(u.label("", 15f).apply {
                text = m.optString("text"); setTextColor(u.onTonal); background = pill(u.tonalBg, 20)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnLongClickListener { v ->
                    PopupMenu(a, v).apply {
                        menu.add(0, 1, 0, tr("Copy")); menu.add(0, 2, 0, tr("Rewrite and ask again"))
                        setOnMenuItemClickListener { if (it.itemId == 1) copy(m.optString("text")) else rewrite(m, i); true }; show()
                    }; true
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(48) })
            val why = m.optString("unsent")
            if (why.isNotEmpty()) {
                addView(u.label("", 13f).apply { text = tr("Not sent: {0}", why); setTextColor(u.red); gravity = Gravity.END; setPadding(dp(48), dp(6), 0, 0) })
                addView(actions("Send again" to { Strata.resend(id, m) }, "Discard" to { Strata.dropUnsent(id, m.optString("mid")) }))
            } else if (last) addView(actions("Get an answer" to { Strata.send(id, null) }))
            return@apply
        }
        if (m.optString("reasoning").isNotBlank()) addView(thoughts(m.optString("reasoning"), m.optDouble("thinkSecs", 0.0)))
        m.optJSONArray("tools")?.let { addView(tools(it)) }
        if (m.optString("text").isNotBlank()) addView(md.view(m.optString("text")))
        val err = m.optString("error")
        val note = when { err.isNotEmpty() -> tr("No answer: {0}", err); m.optBoolean("partial") -> tr("This answer was interrupted."); m.optBoolean("stopped") -> tr("Stopped"); else -> null }
        if (note != null) addView(u.label("", 13.5f).apply { text = note; setTextColor(if (err.isNotEmpty()) u.red else u.text2); setPadding(0, dp(4), 0, 0) })
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (m.optString("text").isNotBlank()) items += "Copy" to { copy(m.optString("text")); toast("Copied") }
        if (last) items += "Try again" to { Strata.send(id, null, keep = i) }
        addView(actions(*items.toTypedArray()).apply {
            val model = m.optString("model").takeIf { it.isNotEmpty() }?.let { Strata.label(it) }
            addView(u.label("", 12f, secondary = true).apply { text = listOfNotNull(model, m.optString("meta").takeIf { it.isNotEmpty() }).joinToString(" · "); maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(6), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        })
    }

    private fun actions(vararg items: Pair<String, () -> Unit>) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        for ((name, run) in items) addView(TextView(a).apply {
            text = tr(name); textSize = 13f; setTextColor(u.accent); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER; minHeight = dp(44); setPadding(dp(8), 0, dp(10), 0)
            background = RippleDrawable(ColorStateList.valueOf(0x22000000), null, pill(Color.WHITE, 16))
            setOnClickListener { run() }
        })
    }

    private fun thoughts(text: String, secs: Double) = fold(if (secs >= 1) tr("Thought for {0} s", secs.toInt()) else tr("Thoughts")) { it.text = text }

    private fun fold(head: String, fill: (TextView) -> Unit): View = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        val body = u.label("", 13.5f, secondary = true).apply { visibility = View.GONE; setTextIsSelectable(true); setPadding(dp(12), 0, 0, dp(6)) }
        addView(u.label("", 13.5f, secondary = true).apply {
            text = "$head  ▸"; gravity = Gravity.CENTER_VERTICAL; minHeight = dp(40)
            setOnClickListener {
                val show = body.visibility != View.VISIBLE
                if (show && body.text.isEmpty()) fill(body)
                body.visibility = if (show) View.VISIBLE else View.GONE
                text = head + if (show) "  ▾" else "  ▸"
            }
        })
        addView(body)
    }

    private fun toolLine(t: JSONObject): String {
        val args = t.optJSONObject("arguments")
        val what = args?.keys()?.asSequence()?.map { args.optString(it) }?.firstOrNull { it.isNotBlank() }?.replace(Regex("^https?://(www\\.)?"), "")?.take(80) ?: ""
        val name = t.optString("tool").ifEmpty { t.optString("name") }
        return when { "search" in name -> tr("Searched: {0}", what); "fetch" in name -> tr("Read: {0}", what); else -> "$name $what" }
    }

    private fun tools(list: JSONArray): View {
        val lines = (0 until list.length()).mapNotNull { list.optJSONObject(it) }.map { toolLine(it) + if (it.optString("state") == "error") " ✕" else "" }
        return if (lines.isEmpty()) View(a) else fold(if (lines.size == 1) lines[0] else tr("{0} web steps", lines.size)) { it.text = lines.joinToString("\n") }
    }

    private fun picture(p: JSONObject?): View? {
        val b = bitmap(p?.optString("url") ?: "", 900) ?: return p?.optString("name")?.let { u.label("🖼 $it", 13f, secondary = true) }
        return ImageView(a).apply {
            setImageBitmap(b); adjustViewBounds = true; maxWidth = dp(220); maxHeight = dp(260); clipToOutline = true; background = pill(u.surface, 16)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(6) }
        }
    }

    private fun bitmap(url: String, target: Int): Bitmap? = try {
        val raw = Base64.decode(url.substringAfter("base64,", ""), Base64.DEFAULT)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, o)
        BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = max(1, max(o.outWidth, o.outHeight) / target) })
    } catch (_: Exception) { null }

    // ---- the answer being written ----

    private var liveBody: LinearLayout? = null
    private val livePhase = u.label("", 13.5f, secondary = true)
    private val liveBar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progressTintList = ColorStateList.valueOf(u.accent); indeterminateTintList = ColorStateList.valueOf(u.accent) }

    private fun phaseText(l: Strata.Live, time: Boolean = true): String {
        val secs = (System.currentTimeMillis() - l.since) / 1000
        val t = when (l.phase) {
            "waking" -> tr("Waking the PC…"); "booting" -> tr("Starting Linux…")
            "loading" -> tr("Loading the model…") + if (l.pct > 0) " ${l.pct.toInt()} %" else ""
            "reading" -> tr("Reading…"); "thinking" -> tr("Thinking…"); "answering" -> tr("Writing…")
            else -> tr("Sending…")
        }
        return if (l.lost) tr("No connection. The answer goes on without this phone.") else if (!time || l.phase == "answering" || secs < 5) t else "$t · " + if (secs < 60) "$secs s" else "${secs / 60}:${"%02d".format(secs % 60)}"
    }

    private fun renderLive(follow: Boolean = !scroll.canScrollVertically(1)) {
        val l = open?.let { Strata.live[it] }
        refreshSend()
        if (l == null) { liveBox.removeAllViews(); liveBody = null; return }
        val id = open!!
        if (l.need != null && !l.active) {
            liveBox.removeAllViews(); liveBody = null
            val windows = l.need == "windows"
            liveBox.addView(u.card(u.label("", 15f, bold = true).apply { text = if (l.detail.endsWith(" is loaded.")) tr("{0} is loaded.", l.detail.removeSuffix(" is loaded.")) else tr(l.detail) },
                u.label(if (windows) "To answer, the PC restarts into Linux. Anything unsaved in Windows may be lost." else "To answer, Strata takes the whole GPU. A game, a render or a training running there would suffer.", 14f, secondary = true),
                u.primary(if (windows) "Restart into Linux" else "Load the model") { Strata.send(id, null, allow = if (windows) listOf("windows", "engine") else listOf("engine")) },
                u.quiet("Not now") { Strata.live.remove(id); renderMessages(); refreshList() }))
            if (follow) toBottom()
            return
        }
        if (!l.active) {
            liveBox.removeAllViews(); liveBody = null
            if (l.text.isNotBlank()) liveBox.addView(md.view(l.text))
            if (l.phase == "error") {
                liveBox.addView(u.label("", 13.5f).apply { text = tr("No answer: {0}", l.detail); setTextColor(u.red) })
                liveBox.addView(actions("Try again" to { Strata.send(id, null) }))
            }
            return
        }
        val body = liveBody ?: LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }.also {
            liveBody = it
            liveBox.removeAllViews()
            liveBox.setPadding(0, dp(12), 0, 0)
            (livePhase.parent as? ViewGroup)?.removeView(livePhase); (liveBar.parent as? ViewGroup)?.removeView(liveBar)
            liveBox.addView(it); liveBox.addView(livePhase); liveBox.addView(liveBar, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(8) })
        }
        if (l.text.isNotEmpty()) md.update(body, l.text) else if (body.childCount > 0) body.removeAllViews()
        val tool = l.tools.optJSONObject(l.tools.length() - 1)?.takeIf { it.optString("state") == "running" }
        // while it thinks, the last thought runs along in one line
        val thought = l.reasoning.trimEnd().substringAfterLast('\n').takeLast(120)
        livePhase.text = if (tool != null) toolLine(tool) + "…" else phaseText(l) + if (l.phase == "thinking" && thought.isNotBlank()) "\n$thought" else ""
        val waits = l.phase in listOf("starting", "waking", "booting", "loading")
        u.gone(liveBar, !waits)
        liveBar.isIndeterminate = l.pct <= 0
        if (l.pct > 0) liveBar.progress = l.pct.toInt()
        if (follow) toBottom()
    }

    // ---- asking ----

    private fun send() {
        val id = open ?: return
        val text = input.text.toString().trim()
        voice.stop()
        val (imgs, files) = attached.partition { it.has("url") }
        val keep = editing
        editing = null
        attached.clear(); renderThumbs()
        input.setText("")
        prefs.edit().remove("draft.$id").apply()
        Strata.send(id, text, imgs, files, keep)
        renderMessages(toEnd = true)
    }

    private fun rewrite(m: JSONObject, i: Int) {
        if (answering()) return toast("Stop the answer first.")
        editing = i
        attached.clear()
        for (k in listOf("images", "files")) m.optJSONArray(k)?.let { l -> for (n in 0 until l.length()) l.optJSONObject(n)?.takeIf { it.has("url") || it.has("text") }?.let { attached += it } }
        renderThumbs()
        input.setText(m.optString("text")); input.setSelection(input.text.length); input.requestFocus()
        refreshSend()
    }

    private fun dictate() {
        if (voice.listening) { voice.stop(); refreshSend(); return }
        val before = input.text.toString()
        voice.start({ t, _ -> input.setText(before + t); input.setSelection(input.text.length) }) { e -> e?.let(::toast); refreshSend() }
        refreshSend()
    }

    fun onPermission(granted: Boolean) { if (granted) dictate() }

    private fun pick(photos: Boolean) {
        @Suppress("DEPRECATION")
        try {
            if (photos) a.startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 4), REQ_PHOTOS)
            else a.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), REQ_FILES)
        } catch (_: Exception) {
            a.startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType(if (photos) "image/*" else "*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), if (photos) REQ_PHOTOS else REQ_FILES)
        }
    }

    fun onResult(req: Int, res: Int, data: Intent?): Boolean {
        if (req != REQ_PHOTOS && req != REQ_FILES) return false
        if (res != Activity.RESULT_OK || data == null) return true
        val uris = ArrayList<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris += c.getItemAt(i).uri }
        if (uris.isEmpty()) data.data?.let { uris += it }
        Thread {
            val got = uris.take(4).mapNotNull { if (req == REQ_PHOTOS) photo(it) else textFile(it) }
            view.post { attached += got; renderThumbs(); refreshSend() }
        }.start()
        return true
    }

    private fun name(uri: Uri) = try { a.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } } catch (_: Exception) { null } ?: "file"

    /** Longest side ≤ 1280 px: the picture is kept in the chat, on the dashboard and here. */
    private fun photo(uri: Uri): JSONObject? = try {
        val b = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(a.contentResolver, uri)) { d, info, _ ->
            d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            val s = minOf(1f, 1280f / max(info.size.width, info.size.height))
            d.setTargetSize(max(1, (info.size.width * s).toInt()), max(1, (info.size.height * s).toInt()))
        }
        val out = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()
        JSONObject().put("name", name(uri)).put("url", "data:image/jpeg;base64," + Base64.encodeToString(out, Base64.NO_WRAP))
    } catch (_: Exception) { view.post { toast("That picture can't be read.") }; null }

    private fun textFile(uri: Uri): JSONObject? {
        val n = name(uri)
        val raw = try { a.contentResolver.openInputStream(uri)?.use { it.readNBytes(MAX_FILE + 1) } } catch (_: Exception) { null }
        val why = when { raw == null -> "{0} can't be read."; raw.size > MAX_FILE -> "{0} is over 512 KB."; raw.any { it == 0.toByte() } -> "{0} is not a text file."; else -> null }
        if (why != null) { view.post { toast(tr(why, n)) }; return null }
        return JSONObject().put("name", n).put("text", raw!!.toString(Charsets.UTF_8))
    }

    private fun renderThumbs() {
        thumbs.removeAllViews()
        attached.toList().forEach { f ->
            val drop = { attached.remove(f); renderThumbs(); refreshSend() }
            val b = if (f.has("url")) bitmap(f.optString("url"), 200) else null
            if (b != null) thumbs.addView(ImageView(a).apply {
                setImageBitmap(b); scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true; background = pill(u.surface, 12)
                contentDescription = tr("Remove {0}", f.optString("name")); setOnClickListener { drop() }
            }, LinearLayout.LayoutParams(dp(64), dp(64)).apply { setMargins(0, dp(6), dp(8), dp(2)) })
            else thumbs.addView(TextView(a).apply {
                text = "📄 " + f.optString("name") + "  ✕"; textSize = 13f; setTextColor(u.onTonal); maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
                gravity = Gravity.CENTER_VERTICAL; minHeight = dp(44); maxWidth = dp(220); background = pill(u.tonalBg, 14); setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { drop() }
            }, LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, dp(6), dp(8), dp(2)) })
        }
    }

    // ---- a chat's menu ----

    private fun chatMenu(anchor: View, id: String) {
        val c = Strata.chats.firstOrNull { it.optString("id") == id } ?: return
        PopupMenu(a, anchor).apply {
            menu.add(0, 1, 0, tr("Rename…")); menu.add(0, 2, 0, tr("Share chat…")); menu.add(0, 3, 0, tr("Delete chat"))
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> {
                        val f = EditText(a).apply { setText(c.optString("title")); setSingleLine() }
                        themed().setTitle(tr("Rename chat")).setView(f).setNegativeButton(tr("Cancel"), null)
                            .setPositiveButton(tr("Save")) { _, _ -> f.text.toString().trim().takeIf { t -> t.isNotEmpty() }?.let { t -> Strata.rename(id, t) { e -> e?.let(::toast) } } }.show()
                    }
                    2 -> {
                        val t = Strata.messages(Strata.chat(id)).joinToString("\n\n") { m -> (if (m.optString("role") == "user") tr("You") else "Strata") + ":\n" + m.optString("text") }
                        a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, c.optString("title")).putExtra(Intent.EXTRA_TEXT, t), tr("Share chat")))
                    }
                    3 -> confirm(tr("Delete this chat?"), tr("It disappears here and on the dashboard.")) { Strata.delete(id) { e -> if (e != null) toast(e) else if (open == id) openChat(null) } }
                }
                true
            }
            show()
        }
    }

    // ---- small helpers ----

    private fun themed() = AlertDialog.Builder(a, if (u.dark) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
    private fun confirm(title: String, text: String, yes: () -> Unit) { themed().setTitle(title).setMessage(text).setNegativeButton(tr("Cancel"), null).setPositiveButton(tr("OK")) { _, _ -> yes() }.show() }
    private fun pill(color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply { cornerRadius = dp(r).toFloat(); setColor(color); if (stroke != 0) setStroke(dp(1), stroke) }
    private fun copy(s: String) = a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Pockdoor", s))
    private fun toast(s: String) = android.widget.Toast.makeText(a, tr(s), android.widget.Toast.LENGTH_LONG).show()
    private fun EditText.onChange(f: EditText.() -> Unit) = addTextChangedListener(object : TextWatcher {
        override fun afterTextChanged(s: Editable?) = f()
        override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, af: Int) {}
        override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
    })

    private fun iconButton(res: Int, desc: String, filled: Boolean = false, onClick: (View) -> Unit) = ImageView(a).apply {
        setImageResource(res); contentDescription = desc; imageTintList = ColorStateList.valueOf(if (filled) u.onTonal else u.text2)
        background = RippleDrawable(ColorStateList.valueOf(if (u.dark) 0x33FFFFFF else 0x22000000), if (filled) pill(u.tonalBg, 23) else null, pill(Color.WHITE, 23))
        setPadding(dp(11), dp(11), dp(11), dp(11)); layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        setOnClickListener { onClick(it) }
    }

    init {
        buildList(); buildChat()
        view.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            if (u.wide) {
                addView(listPane, LinearLayout.LayoutParams(0, -1, 0.4f))
                addView(View(a).apply { setBackgroundColor(u.divider) }, LinearLayout.LayoutParams(dp(1), -1))
                addView(chatPane, LinearLayout.LayoutParams(0, -1, 0.6f))
            } else { addView(listPane, LinearLayout.LayoutParams(-1, -1)); addView(chatPane, LinearLayout.LayoutParams(-1, -1)) }
        }, FrameLayout.LayoutParams(-1, -1))
        Strata.listen(listener)
        openChat(open)
    }

    companion object { const val REQ_PHOTOS = 21; const val REQ_FILES = 22; const val MAX_FILE = 512 * 1024 }
}
