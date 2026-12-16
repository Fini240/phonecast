package de.finn.phonecast

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The first-open walkthrough (the phone half of the Mac's Tour.swift / the PC's Tour.cs): the screen dims, one tab
 * at a time is left clear with a white frame, and a card in the app's own Material colours with an arrow says what
 * it does (Next / Back / Skip). Each step opens its tab. Shown once per tour version; Settings replays it.
 */
class Tour(
    private val a: Activity,
    private val u: Ui,
    private val tabs: Map<String, View>,
    private val show: (String) -> Unit,
    private val onDone: () -> Unit = {},
) {
    private data class Step(val tab: String?, val title: String, val text: String)

    private val steps = listOf(
        Step(null, "Welcome to PhoneCast", "Your phone on your Mac and PC: its screen, notifications, messages, calls, photos and files, plus your computers on the phone. Here's a quick look."),
        Step("home", "Home", "Send files or your clipboard to a named device. View Mac or View PC shows the computer here. Share phone screen goes the other way."),
        Step("mac", "Mac", "Control the Mac from here: its screen, media and volume, lock it, take a screenshot, or keep it awake with the lid closed."),
        Step("pc", "PC", "Control a Windows or Linux PC. If you have a dashboard, open it here for power controls and tools."),
        Step("agents", "Agents", "The AI agent sessions on your computers: follow them and answer from the phone."),
        Step("settings", "Settings", "What the computers may see and do, notification sync, quality and more."),
        Step(null, "Share and tiles", "Anywhere on the phone: Share → PhoneCast sends files and links to a computer, and the Quick Settings tiles cast the screen or the clipboard."),
        Step(null, "You're all set", "Replay this tour any time from Settings."),
    )

    private var i = -1
    private var overlay: Overlay? = null

    companion object {
        const val VERSION = 1
        fun seen(c: Context) = c.getSharedPreferences("ui", Context.MODE_PRIVATE).getInt("tourSeen", 0) >= VERSION
    }

    /** First open (and after a new tour version). */
    fun startIfNew() { if (!seen(a)) a.window.decorView.postDelayed({ start() }, 700) }

    fun start() {
        if (overlay == null) {
            overlay = Overlay(a).also { (a.window.decorView as ViewGroup).addView(it, FrameLayout.LayoutParams(-1, -1)) }
        }
        go(0)
    }

    private fun go(n: Int) {
        i = n
        steps[n].tab?.let(show)
        overlay?.fill(steps[n], n)
    }

    private fun next() { if (i + 1 < steps.size) go(i + 1) else finish() }
    private fun back() { if (i > 0) go(i - 1) }

    fun finish() {
        a.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putInt("tourSeen", VERSION).apply()
        overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
        overlay = null; i = -1
        show("home")
        onDone()
    }

    /** Gone without counting as seen (the UI is being rebuilt). */
    fun dismiss() { overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }; overlay = null; i = -1 }

    /** True while it's showing: Back closes it instead of the app. */
    val running get() = overlay != null
    fun onBack() { if (i > 0) back() else finish() }

    private inner class Overlay(c: Context) : FrameLayout(c) {
        private val dim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
        private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = u.dp(2).toFloat() }
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = u.surface }
        private var hole: RectF? = null

        private val title = TextView(c).apply { textSize = 18f; setTextColor(u.text); paint.isFakeBoldText = true }
        private val body = TextView(c).apply { textSize = 14f; setTextColor(u.text2); setLineSpacing(0f, 1.15f); setPadding(0, u.dp(6), 0, 0) }
        private val count = TextView(c).apply { textSize = 12f; setTextColor(u.text2) }
        private val buttons = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        private val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u.dp(20), u.dp(18), u.dp(20), u.dp(14))
            background = GradientDrawable().apply { cornerRadius = u.dp(24).toFloat(); setColor(u.surface) }
            elevation = u.dp(8).toFloat()
            addView(title); addView(body)
            addView(LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, u.dp(14), 0, 0)
                addView(count, LinearLayout.LayoutParams(0, -2, 1f))
                addView(buttons)
            })
        }

        init {
            setWillNotDraw(false)
            isClickable = true                       // the app underneath waits until the tour ends
            addView(card, LayoutParams(-2, -2))
        }

        fun fill(s: Step, n: Int) {
            title.text = tr(s.title)
            body.text = tr(s.text)
            count.text = "${n + 1} / ${steps.size}"
            buttons.removeAllViews()
            // the kit's buttons come with full-width, top-margin layout params: side by side here instead
            fun add(b: View) = buttons.addView(b, LinearLayout.LayoutParams(-2, -2).apply { marginStart = u.dp(4) })
            if (n < steps.size - 1) add(u.quiet(tr("Skip"), u.text2) { finish() })
            if (n > 0) add(u.quiet(tr("Back")) { back() })
            add(u.primary(tr(if (n == steps.size - 1) "Done" else if (n == 0) "Show me" else "Next")) { next() })
            // after the tab switch has laid out
            post { place(s) }
        }

        private fun place(s: Step) {
            val me = IntArray(2).also { getLocationInWindow(it) }
            hole = s.tab?.let { tabs[it] }?.let { v ->
                val p = IntArray(2).also { v.getLocationInWindow(it) }
                RectF((p[0] - me[0]).toFloat(), (p[1] - me[1]).toFloat(), (p[0] - me[0] + v.width).toFloat(), (p[1] - me[1] + v.height).toFloat())
                    .apply { inset(-u.dp(4).toFloat(), -u.dp(2).toFloat()) }
            }
            val w = minOf(width - u.dp(32), u.dp(380))
            card.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            val lp = card.layoutParams as LayoutParams
            lp.width = w
            val h = hole
            val arrow = u.dp(12)
            val (x, y) = when {
                h == null -> (width - w) / 2 to (height - card.measuredHeight) / 2
                // navigation rail (unfolded): to the right of the tab
                rail(h) -> (h.right + arrow + u.dp(6)).toInt() to (h.centerY() - card.measuredHeight / 2).toInt().coerceIn(u.dp(24), height - card.measuredHeight - u.dp(24))
                // bottom bar: above the tab
                else -> (h.centerX() - w / 2).toInt().coerceIn(u.dp(16), width - w - u.dp(16)) to (h.top - arrow - u.dp(6) - card.measuredHeight).toInt()
            }
            lp.leftMargin = x; lp.topMargin = y
            card.layoutParams = lp
            invalidate()
        }

        /** Navigation rail (unfolded Fold) or a tab in the bottom bar? */
        private fun rail(h: RectF) = h.centerY() < height * 0.75f

        override fun onDraw(cv: Canvas) {
            val h = hole
            val p = Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
                if (h != null) addRoundRect(h, u.dp(16).toFloat(), u.dp(16).toFloat(), Path.Direction.CW)
            }
            cv.drawPath(p, dim)
            if (h == null) return
            cv.drawRoundRect(h, u.dp(16).toFloat(), u.dp(16).toFloat(), frame)
            // the card's arrow, pointing at the tab
            val lp = card.layoutParams as LayoutParams
            val a = u.dp(12).toFloat()
            val t = Path()
            if (rail(h)) {
                val cx = lp.leftMargin.toFloat(); val cy = h.centerY().coerceIn(lp.topMargin + a * 2, lp.topMargin + card.height - a * 2)
                t.moveTo(cx + 1, cy - a); t.lineTo(cx - a, cy); t.lineTo(cx + 1, cy + a)
            } else {
                val cy = (lp.topMargin + card.height).toFloat(); val cx = h.centerX().coerceIn(lp.leftMargin + a * 2, lp.leftMargin + card.width - a * 2)
                t.moveTo(cx - a, cy - 1); t.lineTo(cx, cy + a); t.lineTo(cx + a, cy - 1)
            }
            t.close()
            cv.drawPath(t, arrowPaint)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            // tapping the highlighted tab moves on, like "Tap here"
            val h = hole
            if (e.action == MotionEvent.ACTION_UP && h != null && h.contains(e.x, e.y)) next()
            return true
        }
    }
}
