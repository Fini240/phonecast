package de.finn.phonecast.quest

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The Mac's or the PC's screen in a panel, passed through the phone (the computers only talk to the phone).
 * Pointing moves the computer's pointer (hover), the trigger / pinch clicks, holding drags, a long hold
 * right-clicks, the thumbstick scrolls; a Bluetooth keyboard types, with ⌘ / Ctrl shortcuts.
 *
 * The pointer works like Meta's own Virtual Display: over the picture the headset's pointer is hidden and
 * only the computer's is shown. The Mac leaves its pointer out of the video and sends where it is and what
 * it looks like (arrow, text beam, hand…); we draw it right where the ray points, without the video's delay.
 */
class ScreenActivity : Activity(), SurfaceHolder.Callback {
    companion object { const val EXTRA_OS = "os" }
    private val os by lazy { intent.getStringExtra(EXTRA_OS) ?: "mac" }
    private val pc get() = os == "windows"
    private val target get() = (if (pc) 1 else 0).toByte()
    private lateinit var u: Ui
    private lateinit var root: FrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var msg: TextView
    private lateinit var bar: View
    private lateinit var stats: TextView
    private lateinit var keys: KeyCatcher
    private val main = Handler(Looper.getMainLooper())
    private val decoder = Decoder { Phone.send(HubP.SCREEN_KEY, byteArrayOf(target)) }
    private var mods = 0
    private val modViews = HashMap<Int, TextView>()
    private var rightNext = false
    private var rightView: TextView? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Phone.init(this); LinkService.start(this)
        u = Ui(this)
        title = if (pc) "PC screen" else "Mac screen"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surface = SurfaceView(this).apply { holder.addCallback(this@ScreenActivity) }
        root.addView(surface, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        cursor = ImageView(this).apply { visibility = View.GONE; setImageBitmap(arrow()) }
        root.addView(cursor, FrameLayout.LayoutParams(1, 1))
        msg = u.label("", 18f).apply { gravity = Gravity.CENTER; setPadding(u.dp(40), 0, u.dp(40), 0) }
        root.addView(msg, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        keys = KeyCatcher(this)
        root.addView(keys, FrameLayout.LayoutParams(1, 1))
        stats = u.label("", 13f, secondary = true).apply { setPadding(u.dp(14), u.dp(8), 0, 0) }
        root.addView(stats, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        bar = toolbar()
        root.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = u.dp(12) })
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutSurface() }
        setContentView(root)
        surface.setOnTouchListener { _, e -> touch(e); true }
        surface.setOnGenericMotionListener { _, e -> generic(e) }
    }

    private var listener: (() -> Unit)? = null
    override fun onStart() {
        super.onStart()
        Phone.screenSink = { t, p -> packet(t, p) }
        listener = { if (!started && Phone.connected) begin() }.also { Phone.listen(it) }
        begin()
        main.post(statTick)
    }

    override fun onStop() {
        main.removeCallbacks(statTick)
        listener?.let { Phone.unlisten(it) }
        if (started) Phone.send(HubP.SCREEN_STOP, byteArrayOf(target))
        started = false
        if (Phone.screenSink != null) Phone.screenSink = null
        decoder.release()
        super.onStop()
    }

    private var started = false
    private fun begin() {
        if (!Phone.connected) { show("Connecting to the phone…"); return }
        if (!Phone.hasComputer(os)) { show(if (pc) "The PC isn't linked with the phone.\nOpen PhoneCast on the PC." else "The Mac isn't linked with the phone.\nOpen PhoneCast on the Mac."); return }
        started = true
        show("Asking the ${if (pc) "PC" else "Mac"} for its screen…")
        waitFirst = true
        sendStart()
    }

    private fun sendStart() {
        val long = Store.int(this, "screenLong", 2560)
        // last byte: we draw the pointer (computers that don't know it keep it in the video)
        // (only if the phone passes the pointer on: else it stays in the video)
        val own = if ("cursor" in Phone.relays && !noOwnCursor) HubP.START_OWN_CURSOR else 0
        askedOwn = own != 0; gotCursor = false
        if (!waitFirst) firstFrameAt = SystemClock.uptimeMillis()
        Phone.send(HubP.SCREEN_START, ByteBuffer.allocate(5).put(target).putShort(long.toShort()).put(Store.int(this, "screenMbps", 24).toByte()).put(own.toByte()).array())
    }

    private fun show(s: String?) { main.post {
        msg.text = s ?: ""; u.gone(msg, s == null)
        // a message (connecting, permission missing) needs the headset's pointer to aim at Retry and the toolbar
        if (s != null) { surface.pointerIcon = null; ownCursor = false; cursor.visibility = View.GONE }
    } }

    private fun packet(t: Int, p: ByteArray) {
        when (t) {
            -1 -> { started = false; show("Lost the link to the phone. Reconnecting…") }
            HubP.SCREEN_DENIED -> { started = false; show(String(p)) }
            HubP.SCREEN_FORMAT -> { val b = ByteBuffer.wrap(p); decoder.format(b.int, b.int); main.post { layoutSurface() } }
            HubP.SCREEN_CONFIG -> decoder.config(p)
            HubP.SCREEN_FRAME -> {
                decoder.frame(p, 1, p.size - 1, p[0].toInt() == 1)
                if (waitFirst) { waitFirst = false; firstFrameAt = SystemClock.uptimeMillis(); show(null); main.post { surface.pointerIcon = PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL) } }
            }
            HubP.SCREEN_CURSOR -> if (p.size >= 5) {
                gotCursor = true
                val b = ByteBuffer.wrap(p)
                macX = (b.short.toInt() and 0xffff) / 65535f; macY = (b.short.toInt() and 0xffff) / 65535f; macOn = b.get().toInt() and 1 != 0
                main.post { ownCursor = true; placeCursor() }
            }
            HubP.SCREEN_CURSOR_IMG -> if (p.size > 4) {
                val b = ByteBuffer.wrap(p)
                val hx = b.short.toInt() and 0xffff; val hy = b.short.toInt() and 0xffff
                BitmapFactory.decodeByteArray(p, 4, p.size - 4)?.let { bmp -> main.post { hotX = hx; hotY = hy; cursor.setImageBitmap(bmp); cursorW = bmp.width; cursorH = bmp.height; placeCursor() } }
            }
        }
    }

    // ---- the computer's pointer, drawn here ----

    private lateinit var cursor: ImageView
    @Volatile private var waitFirst = true   // the message goes when the first frame after a (re)start arrives
    @Volatile private var askedOwn = false; @Volatile private var gotCursor = false; @Volatile private var firstFrameAt = 0L
    private var noOwnCursor = false   // the computer said yes but sends no pointer: ask again with it in the video
    private var ownCursor = false          // the computer sends its pointer (else it's in the video)
    @Volatile private var macX = 0f; @Volatile private var macY = 0f; @Volatile private var macOn = false
    private var hotX = 1; private var hotY = 1; private var cursorW = 26; private var cursorH = 40
    private var localX = 0f; private var localY = 0f; private var localAt = 0L

    /** Where the ray points while it's on the picture (no waiting for the computer), else where the computer says. */
    private fun placeCursor() {
        val sw = surface.width; val vw = decoder.width
        if (!ownCursor || sw <= 1 || vw == 0) { cursor.visibility = View.GONE; return }
        val local = SystemClock.uptimeMillis() - localAt < 400
        if (!local && !macOn) { cursor.visibility = View.GONE; return }
        val x = if (local) localX else macX * sw; val y = if (local) localY else macY * surface.height
        val s = sw.toFloat() / vw   // the Mac draws it at the video's scale
        val w = (cursorW * s).toInt().coerceAtLeast(1); val h = (cursorH * s).toInt().coerceAtLeast(1)
        val lp = cursor.layoutParams
        if (lp.width != w || lp.height != h) { lp.width = w; lp.height = h; cursor.layoutParams = lp }
        cursor.translationX = surface.left + x - hotX * s; cursor.translationY = surface.top + y - hotY * s
        cursor.visibility = View.VISIBLE
    }

    private fun pointedAt(x: Float, y: Float) { localX = x; localY = y; localAt = SystemClock.uptimeMillis(); placeCursor() }

    /** Until the Mac sends its own: a plain arrow. */
    private fun arrow(): Bitmap {
        val b = Bitmap.createBitmap(cursorW, cursorH, Bitmap.Config.ARGB_8888)
        val path = Path().apply { moveTo(1f, 1f); lineTo(1f, 31f); lineTo(8f, 24f); lineTo(13f, 37f); lineTo(18f, 35f); lineTo(13f, 23f); lineTo(23f, 23f); close() }
        val c = Canvas(b)
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK })
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2f })
        return b
    }

    private fun layoutSurface() {
        val w = decoder.width; val h = decoder.height
        if (w == 0) return
        val vw = root.width; val vh = root.height - bar.height - u.dp(24)
        if (vw <= 0 || vh <= 0) return
        val s = minOf(vw.toFloat() / w, vh.toFloat() / h)
        val lp = FrameLayout.LayoutParams((w * s).toInt(), (h * s).toInt(), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = (vh - (h * s).toInt()) / 2 }
        val old = surface.layoutParams as FrameLayout.LayoutParams
        if (old.width != lp.width || old.height != lp.height || old.topMargin != lp.topMargin) surface.layoutParams = lp
    }

    override fun surfaceCreated(h: SurfaceHolder) { decoder.setSurface(h.surface) }
    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
    override fun surfaceDestroyed(h: SurfaceHolder) { decoder.setSurface(null) }

    // ---- pointer ----

    private fun pos(x: Float, y: Float): ByteArray {
        val ux = ((x / surface.width).coerceIn(0f, 1f) * 65535).toInt(); val uy = ((y / surface.height).coerceIn(0f, 1f) * 65535).toInt()
        return byteArrayOf((ux shr 8).toByte(), ux.toByte(), (uy shr 8).toByte(), uy.toByte())
    }
    private fun input(vararg parts: ByteArray) {
        val b = ByteBuffer.allocate(1 + parts.sumOf { it.size }).put(target); parts.forEach { b.put(it) }
        Phone.send(HubP.INPUT, b.array())
    }
    private var lastMove = 0L
    private fun move(x: Float, y: Float, force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastMove < 8) return   // 120 moves a second is plenty
        lastMove = now
        input(byteArrayOf(HubP.IN_MOVE.toByte()), pos(x, y))
    }
    private fun button(down: Boolean, btn: Int, x: Float, y: Float) = input(byteArrayOf((if (down) HubP.IN_DOWN else HubP.IN_UP).toByte(), btn.toByte()), pos(x, y))
    private fun click(btn: Int, x: Float, y: Float) { button(true, btn, x, y); button(false, btn, x, y) }

    private var downX = 0f; private var downY = 0f
    private var dragging = false; private var longFired = false
    private val longPress = Runnable { if (!dragging) { click(1, downX, downY); longFired = true } }

    private fun touch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointedAt(e.x, e.y)
                downX = e.x; downY = e.y; dragging = false; longFired = false
                move(e.x, e.y, true)
                if (rightNext) { click(1, e.x, e.y); setRight(false); longFired = true; return }
                surface.postDelayed(longPress, 650)
            }
            MotionEvent.ACTION_MOVE -> {
                pointedAt(e.x, e.y)
                if (longFired) return
                if (!dragging && hypot(e.x - downX, e.y - downY) > u.dp(10)) {
                    dragging = true; surface.removeCallbacks(longPress); button(true, 0, downX, downY)
                }
                if (dragging) move(e.x, e.y)
            }
            MotionEvent.ACTION_UP -> {
                surface.removeCallbacks(longPress)
                when {
                    longFired -> {}
                    dragging -> button(false, 0, e.x, e.y)
                    else -> click(0, downX, downY)
                }
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> { surface.removeCallbacks(longPress); if (dragging) button(false, 0, e.x, e.y); dragging = false }
        }
    }

    /** Hover = the computer's pointer follows the ray; thumbstick = scroll. */
    private var restX = 0f; private var restY = 0f
    private fun generic(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_ENTER -> { pointedAt(e.x, e.y); move(e.x, e.y); return true }
            MotionEvent.ACTION_HOVER_EXIT -> { localAt = 0; placeCursor(); return true }
            MotionEvent.ACTION_SCROLL -> {
                // natural scrolling, about 60 computer pixels per thumbstick notch
                restX += -e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 60f
                restY += e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 60f
                val dx = restX.toInt(); val dy = restY.toInt()
                if (abs(dx) >= 1 || abs(dy) >= 1) {
                    restX -= dx; restY -= dy
                    input(byteArrayOf(HubP.IN_SCROLL.toByte()), ByteBuffer.allocate(4).putShort(dx.coerceIn(-32000, 32000).toShort()).putShort(dy.coerceIn(-32000, 32000).toShort()).array())
                }
                return true
            }
        }
        return false
    }

    // ---- keyboard ----

    fun sendText(t: String, extra: Int = 0) {
        if (t.isEmpty()) return
        input(byteArrayOf(HubP.IN_TEXT.toByte(), (mods or extra).toByte()), t.toByteArray())
        clearMods()
    }
    fun sendKey(code: Int, extra: Int = 0) {
        input(byteArrayOf(HubP.IN_KEY.toByte(), (code shr 8).toByte(), code.toByte(), (mods or extra).toByte()))
        clearMods()
    }
    private fun clearMods() {
        if (mods == 0) return
        mods = 0
        main.post { modViews.values.forEach { it.setTextColor(u.text2) } }
    }
    private fun macAction(a: String) = Phone.send(HubP.MAC_ACTION, byteArrayOf(target) + a.toByteArray())

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN && keys.handle(e)) return true
        if (e.action == KeyEvent.ACTION_UP && keys.isOurs(e)) return true
        return super.dispatchKeyEvent(e)
    }

    private fun showKeyboard() {
        keys.requestFocus()
        getSystemService(InputMethodManager::class.java).showSoftInput(keys, 0)
    }

    private class KeyCatcher(val a: ScreenActivity) : View(a) {
        init { isFocusable = true; isFocusableInTouchMode = true }
        override fun onCheckIsTextEditor() = true
        override fun onCreateInputConnection(out: EditorInfo): InputConnection {
            out.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            out.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
            return object : BaseInputConnection(this, false) {
                override fun commitText(text: CharSequence, pos: Int): Boolean { val s = text.toString(); if (s == "\n") a.sendKey(36) else a.sendText(s); return true }
                override fun deleteSurroundingText(before: Int, after: Int): Boolean { repeat(before.coerceAtMost(50)) { a.sendKey(51) }; repeat(after.coerceAtMost(50)) { a.sendKey(117) }; return true }
                override fun sendKeyEvent(e: KeyEvent): Boolean { if (e.action == KeyEvent.ACTION_DOWN) handle(e); return true }
                override fun performEditorAction(action: Int): Boolean { a.sendKey(36); return true }
            }
        }

        /** A Bluetooth keyboard's modifiers: Ctrl = ⌘ on the Mac (copy/paste like on the PC), Ctrl on the PC. */
        private fun mods(e: KeyEvent): Int {
            var m = 0
            if (e.isCtrlPressed) m = m or HubP.MOD_CMD
            if (e.isMetaPressed) m = m or HubP.MOD_CTRL
            if (e.isAltPressed) m = m or HubP.MOD_OPT
            if (e.isShiftPressed) m = m or HubP.MOD_SHIFT
            return m
        }

        private fun special(code: Int) = when (code) {
            KeyEvent.KEYCODE_DEL -> 51; KeyEvent.KEYCODE_FORWARD_DEL -> 117
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 36
            KeyEvent.KEYCODE_TAB -> 48; KeyEvent.KEYCODE_ESCAPE -> 53; KeyEvent.KEYCODE_SPACE -> 49
            KeyEvent.KEYCODE_DPAD_LEFT -> 123; KeyEvent.KEYCODE_DPAD_RIGHT -> 124
            KeyEvent.KEYCODE_DPAD_UP -> 126; KeyEvent.KEYCODE_DPAD_DOWN -> 125
            KeyEvent.KEYCODE_MOVE_HOME -> 115; KeyEvent.KEYCODE_MOVE_END -> 119
            KeyEvent.KEYCODE_PAGE_UP -> 116; KeyEvent.KEYCODE_PAGE_DOWN -> 121
            KeyEvent.KEYCODE_F1 -> 122; KeyEvent.KEYCODE_F2 -> 120; KeyEvent.KEYCODE_F3 -> 99; KeyEvent.KEYCODE_F4 -> 118
            KeyEvent.KEYCODE_F5 -> 96; KeyEvent.KEYCODE_F6 -> 97; KeyEvent.KEYCODE_F7 -> 98; KeyEvent.KEYCODE_F8 -> 100
            KeyEvent.KEYCODE_F9 -> 101; KeyEvent.KEYCODE_F10 -> 109; KeyEvent.KEYCODE_F11 -> 103; KeyEvent.KEYCODE_F12 -> 111
            else -> -1
        }

        fun isOurs(e: KeyEvent) = e.source and InputDevice.SOURCE_KEYBOARD == InputDevice.SOURCE_KEYBOARD &&
            (special(e.keyCode) >= 0 || e.unicodeChar != 0)

        fun handle(e: KeyEvent): Boolean {
            if (e.source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD) return false
            if (e.keyCode == KeyEvent.KEYCODE_BACK) return false
            val m = mods(e)
            val sp = special(e.keyCode)
            if (sp >= 0 && !(sp == 49 && m == 0)) { a.sendKey(sp, m); return true }
            // with a shortcut modifier send the plain letter (⌘C, not ⌘ç)
            val shortcut = m and (HubP.MOD_CMD or HubP.MOD_CTRL or HubP.MOD_OPT) != 0
            val ch = if (shortcut) e.getUnicodeChar(e.metaState and KeyEvent.META_SHIFT_MASK) else e.unicodeChar
            // plain typing: Shift is already in the character
            if (ch != 0) { a.sendText(String(Character.toChars(ch)), if (shortcut) m else 0); return true }
            return false
        }
    }

    // ---- toolbar ----

    private fun setRight(on: Boolean) { rightNext = on; rightView?.setTextColor(if (on) u.accent else u.text) }

    private fun toolbar(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(u.dp(8), u.dp(4), u.dp(8), u.dp(4)); background = u.rounded(0xE61C1F25.toInt(), 30)
        }
        fun t(g: String, d: String, f: (TextView) -> Unit) = u.tool(g, d, f).also { row.addView(it) }
        t("⌨", "Keyboard") { showKeyboard() }
        rightView = t("◩", "Right-click with the next click (or hold the trigger)") { setRight(!rightNext) }
        t("esc", "Esc") { sendKey(53) }
        t("tab", "Tab") { sendKey(48) }
        t("←", "Left") { sendKey(123) }; t("→", "Right") { sendKey(124) }; t("↑", "Up") { sendKey(126) }; t("↓", "Down") { sendKey(125) }
        val labels = if (pc) listOf("Ctrl", "Alt", "Win", "⇧") else listOf("⌘", "⌥", "⌃", "⇧")
        for ((label, bit) in labels.zip(listOf(HubP.MOD_CMD, HubP.MOD_OPT, HubP.MOD_CTRL, HubP.MOD_SHIFT))) {
            modViews[bit] = t(label, "Hold $label for the next key") { v -> mods = mods xor bit; v.setTextColor(if (mods and bit != 0) u.accent else u.text2) }.also { it.setTextColor(u.text2) }
        }
        t("📋", "Paste the headset's clipboard as typing") {
            getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.let { sendText(it) }
        }
        t("⏯", "Play / pause") { macAction("play") }
        t("🔉", "Volume down") { macAction("voldown") }
        t("🔊", "Volume up") { macAction("volup") }
        t("🔇", "Mute") { macAction("mute") }
        t("📷", "Screenshot on the computer") { macAction("screenshot") }
        t("🔒", "Lock the computer") { macAction("lock") }
        t("✕", "Close") { finish() }
        return HorizontalScrollView(this).apply { addView(row); isHorizontalScrollBarEnabled = false }
    }

    private val statTick = object : Runnable {
        override fun run() {
            if (askedOwn && !gotCursor && firstFrameAt > 0 && SystemClock.uptimeMillis() - firstFrameAt > 2500) {
                noOwnCursor = true; sendStart()   // the Mac restarts its stream with the pointer in the video
            }
            stats.text = if (decoder.frames > 0) "${Phone.computerName(os) ?: if (pc) "PC" else "Mac"} · ${decoder.width}×${decoder.height} · ${decoder.fps} fps" else ""
            Phone.lastNote?.takeIf { System.currentTimeMillis() - it.first < 4000 }?.let { stats.text = it.second }
            main.postDelayed(this, 1000)
        }
    }
}
