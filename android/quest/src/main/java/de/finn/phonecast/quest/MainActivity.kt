package de.finn.phonecast.quest

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The main PhoneCast window on the headset: a rail with the sections, like the Mac's sidebar.
 * Every section can pop out into its own panel (⧉), and the Overview opens the phone's and the
 * computers' screens as panels of their own.
 */
open class MainActivity : Activity() {
    protected lateinit var u: Ui
    private lateinit var content: FrameLayout
    private lateinit var headTitle: TextView
    private lateinit var status: TextView
    private lateinit var note: TextView
    private val rail = HashMap<Sec, TextView>()
    protected lateinit var sections: Sections
    private var current = Sec.OVERVIEW
    private val main = Handler(Looper.getMainLooper())
    private var picked: ((List<Uri>) -> Unit)? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        LinkService.start(this)
        u = Ui(this)
        window.decorView.setBackgroundColor(u.bg)
        sections = Sections(this, u) { cb -> picked = cb; startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 7) }
        setContentView(layout())
        show(Sec.of(intent.getStringExtra("section") ?: b?.getString("section")))
        if (b == null) openFrom(intent)
        Updates.check(this, manual = false)
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); i.getStringExtra("section")?.let { show(Sec.of(it)) }; openFrom(i) }

    /** Extra "open" = phone | mac | windows | workspace | cast: opens that panel right away (shortcuts, adb). */
    private fun openFrom(i: Intent) {
        when (i.getStringExtra("open")) {
            "phone" -> openMirror()
            "mac", "windows" -> openScreen(i.getStringExtra("open")!!)
            "workspace" -> sections.workspace()
            "cast" -> startCast()
        }
        i.removeExtra("open")
    }
    /** Show the headset on the Mac: Horizon asks every time (the token can't be kept). */
    fun startCast() {
        if (CastService.running) return
        if (!Phone.connected) { Phone.note("Not connected to the phone."); return }
        if ("view" !in Phone.relays) { Phone.note("Update PhoneCast on the phone first (0.14 or newer passes the headset's view on)."); return }
        try { startActivityForResult(getSystemService(android.media.projection.MediaProjectionManager::class.java).createScreenCaptureIntent(), 8) }
        catch (e: Exception) { Phone.note("This headset can't share its view: ${e.message}") }
    }

    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putString("section", current.key) }

    protected open fun layout(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(u.bg) }
        val railBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(u.dp(12), u.dp(16), u.dp(12), u.dp(12)); setBackgroundColor(u.surface) }
        railBox.addView(u.label("PhoneCast", 20f, bold = true).apply { setPadding(u.dp(12), 0, 0, u.dp(14)) })
        for (s in Sec.entries) {
            val t = u.label("${s.glyph}   ${s.label}", 16f).apply {
                minHeight = u.dp(50); gravity = Gravity.CENTER_VERTICAL; setPadding(u.dp(14), 0, u.dp(14), 0)
                isClickable = true; setOnClickListener { show(s) }
            }
            rail[s] = t
            railBox.addView(t, LinearLayout.LayoutParams(-1, -2).apply { topMargin = u.dp(2) })
        }
        railBox.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        status = u.label("", 13f, secondary = true).apply { setPadding(u.dp(12), 0, u.dp(8), 0) }
        railBox.addView(status)
        root.addView(u.scroll(railBox).apply { setBackgroundColor(u.surface) }, LinearLayout.LayoutParams(u.dp(230), -1))

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(u.dp(24), u.dp(16), u.dp(24), u.dp(8)) }
        headTitle = u.h1("")
        right.addView(u.hbox(u.weighted(headTitle), u.tool("⧉", "Open this in its own panel") { openSection(current) }))
        note = u.label("", 14f).apply { setTextColor(u.accent); setPadding(0, u.dp(4), 0, 0) }
        right.addView(note)
        content = FrameLayout(this)
        right.addView(content, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = u.dp(10) })
        root.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        return root
    }

    open fun show(s: Sec) {
        current = s
        headTitle.text = s.label
        for ((k, v) in rail) {
            v.background = if (k == s) u.rounded(u.surface2, 14) else null
            v.setTextColor(if (k == s) u.text else u.text2)
        }
        content.removeAllViews()
        content.addView(sections.build(s), FrameLayout.LayoutParams(-1, -1))
    }

    private val tick: () -> Unit = { refresh() }
    private val noteTick = object : Runnable { override fun run() { refresh(); main.postDelayed(this, 1000) } }

    override fun onStart() { super.onStart(); Phone.listen(tick); main.post(noteTick) }
    override fun onStop() { Phone.unlisten(tick); main.removeCallbacks(noteTick); super.onStop() }

    private fun refresh() {
        if (::status.isInitialized) status.text = when (Phone.state) {
            Phone.State.CONNECTED -> "● ${Phone.phoneName}" + (if (Phone.rtt >= 0) " · ${Phone.rtt} ms" else "")
            Phone.State.CONNECTING, Phone.State.SEARCHING -> "○ Looking for the phone…"
            Phone.State.BAD_PIN -> "○ Not connected (PIN)"
            Phone.State.OFF -> if (Store.paired(this)) "○ Disconnected" else "○ Not paired"
        }
        if (::status.isInitialized) status.setTextColor(if (Phone.connected) u.green else u.text2)
        val n = Phone.lastNote?.takeIf { System.currentTimeMillis() - it.first < 5000 }?.second
        if (::note.isInitialized) { note.text = n ?: ""; u.gone(note, n == null) }
    }

    /** Copy in the headset, come back to PhoneCast: the copied text goes to the phone. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !Store.bool(this, "autoClip", true) || !Phone.connected) return
        val clip = getSystemService(ClipboardManager::class.java).primaryClip ?: return
        if (clip.description?.label == "From the phone") return
        val t = clip.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
        val last = Store.str(this, "lastAutoClip")
        if (t.isNotEmpty() && t != last && t != Phone.lastClip) { Store.set(this, "lastAutoClip", t); Phone.sendClip(t) }
    }

    @Deprecated("files picked for the phone")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 8) { if (res == RESULT_OK && data != null) CastService.start(this, res, data); return }
        if (req != 7 || res != RESULT_OK || data == null) { picked = null; return }
        val uris = ArrayList<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris += c.getItemAt(i).uri } ?: data.data?.let { uris += it }
        picked?.invoke(uris); picked = null
    }
}

/** One section on its own (a popped-out panel, e.g. Messages next to the phone's screen). */
class SectionActivity : MainActivity() {
    private lateinit var holder: FrameLayout
    private var sec = Sec.NOTIFS
    override fun layout(): View {
        sec = Sec.of(intent.getStringExtra("section"))
        title = sec.label
        holder = FrameLayout(this).apply { setPadding(u.dp(18), u.dp(14), u.dp(18), u.dp(8)); setBackgroundColor(u.bg) }
        return holder
    }
    /** Always this panel's own section (notification taps open the main window instead). */
    override fun show(s: Sec) {
        holder.removeAllViews()
        val body = sections.build(sec)
        holder.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(u.h1(sec.label))
            addView(body, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = u.dp(10) })
        }, FrameLayout.LayoutParams(-1, -1))
    }
}
