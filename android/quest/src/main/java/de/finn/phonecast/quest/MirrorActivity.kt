package de.finn.phonecast.quest

import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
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
import android.widget.LinearLayout
import android.widget.TextView
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The phone's screen in its own panel. Point and pull the trigger (or pinch) to touch, several
 * fingers work; the thumbstick swipes; a Bluetooth keyboard types; B / Y is the phone's Back.
 */
class MirrorActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var u: Ui
    private lateinit var root: FrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var msg: TextView
    private lateinit var bar: View
    private lateinit var stats: TextView
    private lateinit var keys: KeyCatcher
    private val main = Handler(Looper.getMainLooper())
    private val decoder = Decoder { send(Mirror.KEYFRAME) }
    @Volatile private var link: MirrorLink? = null
    private var cinema = false
    private var audio: AudioTrack? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Phone.init(this); LinkService.start(this)
        u = Ui(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surface = SurfaceView(this).apply { holder.addCallback(this@MirrorActivity) }
        root.addView(surface, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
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

    /** B / Y on the controllers act as Android's Back: on the mirror that's the phone's Back.
     *  In cinema mode a quick double press brings the bar back. */
    @Deprecated("Back goes to the phone")
    override fun onBackPressed() {
        val now = SystemClock.uptimeMillis()
        if (cinema && now - lastBack < 450) setCinema(false) else global(Mirror.BACK)
        lastBack = now
    }

    override fun onStart() {
        super.onStart()
        start()
        main.post(statTick)
    }

    /** The headset was taken off or the panel closed: stop the picture (saves the phone's battery). */
    override fun onStop() {
        main.removeCallbacks(statTick)
        waitLink?.let { Phone.unlisten(it) }; waitLink = null
        stopRecording()
        link?.close(); link = null
        Phone.castSink = null
        decoder.release()
        audio?.let { try { it.stop(); it.release() } catch (_: Exception) {} }; audio = null
        super.onStop()
    }

    private fun start() {
        if (!Phone.connected) {
            show("Connecting to the phone…")
            if (waitLink == null) waitLink = { if (Phone.connected && link == null && !isFinishing) { waitLink?.let { Phone.unlisten(it) }; waitLink = null; start() } }.also { Phone.listen(it) }
            return
        }
        Phone.castSink = { ready -> main.post { if (ready && link == null) connectMirror() else if (!ready) show("Screen sharing stopped on the phone.\nTap Retry to ask again.", retry = true) } }
        if (Phone.castReady) connectMirror()
        else { show("Asking the phone to share its screen…\nIf the phone asks, choose “Share entire screen” and Start."); Phone.send(HubP.CAST_REQUEST) }
    }

    private var waitLink: (() -> Unit)? = null

    private var retryBtn: View? = null
    private fun show(s: String?, retry: Boolean = false) {
        msg.text = s ?: ""; u.gone(msg, s == null)
        retryBtn?.let { root.removeView(it) }; retryBtn = null
        if (retry) retryBtn = u.button("Retry", filled = true) { start() }.also {
            root.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply { topMargin = u.dp(110) })
        }
    }

    private fun connectMirror() {
        val host = Phone.host ?: return show("Not connected to the phone.")
        show("Connecting the picture…")
        val l = MirrorLink(host, Store.str(this, "mirrorKey"), Store.str(this, "pin") ?: "")
        link = l
        l.onPacket = { t, p -> packet(t, p) }
        l.onReady = { control ->
            send(Mirror.SETTINGS, ByteBuffer.allocate(3).putShort(Store.int(this, "maxSize", 1920).toShort()).put(Store.int(this, "bitrate", 16).toByte()).array())
            main.post { if (!control) Phone.note("Mouse & keyboard is off on the phone: you can watch but not touch. Turn it on in the phone app.") }
        }
        l.onClosed = { why -> main.post { if (link === l) { link = null; decoder.release(); show("The picture stopped: $why", retry = true) } } }
        l.start()
    }

    private fun packet(t: Int, p: ByteArray) {
        when (t) {
            Mirror.FORMAT -> { val b = ByteBuffer.wrap(p); decoder.format(b.int, b.int); main.post { layoutSurface() } }
            Mirror.CONFIG -> decoder.config(p)
            Mirror.FRAME -> {
                decoder.frame(p, 1, p.size - 1, p[0].toInt() == 1)
                if (decoder.frames == 1) main.post { show(null) }
            }
            Mirror.AUDIO -> playAudio(p)
            Mirror.PONG -> if (p.size >= 8) rtt = (SystemClock.uptimeMillis() - ByteBuffer.wrap(p).long).toInt()
        }
    }

    // ---- sound (PCM s16le 48 kHz stereo) ----

    private fun playAudio(p: ByteArray) {
        if (!Store.bool(this, "audio", true)) return
        val a = audio ?: AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT) * 2)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build().also { it.play(); audio = it }
        a.write(p, 0, p.size, AudioTrack.WRITE_NON_BLOCKING)   // late audio is dropped, never queued up
    }

    // ---- picture layout ----

    private fun layoutSurface() {
        val w = decoder.width; val h = decoder.height
        if (w == 0) return
        val bottom = if (cinema) 0 else bar.height + u.dp(24)
        val vw = root.width; val vh = root.height - bottom
        if (vw <= 0 || vh <= 0) return
        val s = minOf(vw.toFloat() / w, vh.toFloat() / h)
        val lp = FrameLayout.LayoutParams((w * s).toInt(), (h * s).toInt(), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = (vh - (h * s).toInt()) / 2 }
        val old = surface.layoutParams as FrameLayout.LayoutParams
        if (old.width != lp.width || old.height != lp.height || old.topMargin != lp.topMargin) surface.layoutParams = lp
    }

    override fun surfaceCreated(h: SurfaceHolder) { decoder.setSurface(h.surface) }
    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
    override fun surfaceDestroyed(h: SurfaceHolder) { decoder.setSurface(null) }

    // ---- touch: every pointer (controller ray, pinch, several fingers) is a finger on the phone ----

    private fun nx(x: Float) = (x / surface.width).coerceIn(0f, 1f)
    private fun ny(y: Float) = (y / surface.height).coerceIn(0f, 1f)

    private fun touchPkt(action: Int, id: Int, x: Float, y: Float) {
        val ux = (nx(x) * 65535).toInt(); val uy = (ny(y) * 65535).toInt()
        send(Mirror.TOUCH, byteArrayOf(action.toByte(), id.toByte(), (ux shr 8).toByte(), ux.toByte(), (uy shr 8).toByte(), uy.toByte()))
    }

    private fun touch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                touchPkt(Mirror.DOWN, e.getPointerId(i) % 8, e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) touchPkt(Mirror.MOVE, e.getPointerId(i) % 8, e.getX(i), e.getY(i))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                touchPkt(Mirror.UP, e.getPointerId(i) % 8, e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_CANCEL -> send(Mirror.TOUCH, byteArrayOf(Mirror.CANCEL_ALL.toByte(), 0, 0, 0, 0, 0))
        }
    }

    // ---- thumbstick: a swipe on the phone where the ray points ----

    private var hoverX = 0f; private var hoverY = 0f
    private var swipeX = -1f; private var swipeY = 0f
    private val swipeEnd = Runnable { if (swipeX >= 0) { touchPkt(Mirror.UP, 9, swipeX, swipeY); swipeX = -1f } }

    private fun generic(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_ENTER -> { hoverX = e.x; hoverY = e.y; return true }
            MotionEvent.ACTION_SCROLL -> {
                val dy = e.getAxisValue(MotionEvent.AXIS_VSCROLL); val dx = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
                if (dx == 0f && dy == 0f) return false
                if (swipeX < 0) { swipeX = e.x.takeIf { it > 0 } ?: hoverX; swipeY = e.y.takeIf { it > 0 } ?: hoverY; touchPkt(Mirror.DOWN, 9, swipeX, swipeY) }
                val step = surface.height * 0.06f
                swipeX = (swipeX - dx * step).coerceIn(0f, surface.width.toFloat())
                swipeY = (swipeY + dy * step).coerceIn(0f, surface.height.toFloat())
                touchPkt(Mirror.MOVE, 9, swipeX, swipeY)
                main.removeCallbacks(swipeEnd); main.postDelayed(swipeEnd, 140)
                return true
            }
        }
        return false
    }

    // ---- keyboard (Bluetooth keyboard or the headset's own) ----

    fun sendText(s: String) { if (s.isNotEmpty()) send(Mirror.TEXT, s.toByteArray()) }
    fun sendKey(k: Int) = send(Mirror.KEY, byteArrayOf(k.toByte()))
    private fun global(g: Int) = send(Mirror.GLOBAL, byteArrayOf(g.toByte()))

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN && keys.handle(e)) return true
        return super.dispatchKeyEvent(e)
    }

    private fun showKeyboard() {
        keys.requestFocus()
        getSystemService(InputMethodManager::class.java).showSoftInput(keys, 0)
    }

    /** Takes the keyboard's input (soft or Bluetooth) and types it on the phone. */
    private class KeyCatcher(val a: MirrorActivity) : View(a) {
        init { isFocusable = true; isFocusableInTouchMode = true }
        override fun onCheckIsTextEditor() = true
        override fun onCreateInputConnection(out: EditorInfo): InputConnection {
            out.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            out.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
            return object : BaseInputConnection(this, false) {
                override fun commitText(text: CharSequence, pos: Int): Boolean { val s = text.toString(); if (s == "\n") a.sendKey(Mirror.KEY_ENTER) else a.sendText(s); return true }
                override fun deleteSurroundingText(before: Int, after: Int): Boolean { repeat(before.coerceAtMost(50)) { a.sendKey(Mirror.KEY_BACKSPACE) }; return true }
                override fun sendKeyEvent(e: KeyEvent): Boolean { if (e.action == KeyEvent.ACTION_DOWN) handle(e); return true }
                override fun performEditorAction(action: Int): Boolean { a.sendKey(Mirror.KEY_ENTER); return true }
            }
        }
        fun handle(e: KeyEvent): Boolean {
            if (e.source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD) return false
            when (e.keyCode) {
                KeyEvent.KEYCODE_DEL -> { a.sendKey(Mirror.KEY_BACKSPACE); return true }
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { a.sendKey(Mirror.KEY_ENTER); return true }
                KeyEvent.KEYCODE_ESCAPE -> { a.global(Mirror.BACK); return true }
                KeyEvent.KEYCODE_MOVE_HOME -> { a.global(Mirror.HOME); return true }
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> return false   // the headset's own volume
            }
            val ch = e.unicodeChar
            if (ch != 0 && !e.isCtrlPressed && !e.isMetaPressed) { a.sendText(String(Character.toChars(ch))); return true }
            return false
        }
    }

    // ---- toolbar ----

    private fun toolbar(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(u.dp(8), u.dp(4), u.dp(8), u.dp(4)); background = u.rounded(0xE61C1F25.toInt(), 30)
        }
        fun t(g: String, d: String, f: (TextView) -> Unit) = row.addView(u.tool(g, d, f))
        t("◀", "Back") { global(Mirror.BACK) }
        t("●", "Home") { global(Mirror.HOME) }
        t("▦", "Recent apps") { global(Mirror.RECENTS) }
        t("🔔", "Notifications") { global(Mirror.NOTIFICATIONS) }
        t("⚙", "Quick settings") { global(Mirror.QUICK_SETTINGS) }
        t("🔉", "Volume down") { global(Mirror.VOL_DOWN) }
        t("🔊", "Volume up") { global(Mirror.VOL_UP) }
        t("🔇", "Mute") { global(Mirror.MUTE) }
        t("🔒", "Lock the phone") { global(Mirror.LOCK) }
        t("⌨", "Type on the phone") { showKeyboard() }
        t("📋", "Paste the headset's clipboard on the phone") {
            getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.let { sendText(it) }
        }
        t("📷", "Screenshot to the headset (Pictures/PhoneCast)") { screenshot() }
        t("⏺", "Record the mirror (Movies/PhoneCast)") { v -> if (decoder.recorder == null) startRecording(v) else stopRecording(v) }
        t("⛶", "Cinema: picture only (tap the picture's top edge to bring the bar back)") { setCinema(true) }
        t("✕", "Close") { finish() }
        return HorizontalScrollView(this).apply { addView(row); isHorizontalScrollBarEnabled = false }
    }

    private fun setCinema(on: Boolean) {
        cinema = on
        u.gone(bar, on); u.gone(stats, on)
        if (on) Phone.note("Cinema: press B (or Y) twice quickly to bring the bar back")
        root.post { layoutSurface() }
    }

    private var lastBack = 0L

    private fun screenshot() {
        val w = surface.width; val h = surface.height
        if (decoder.frames == 0 || w < 2) return
        val bmp = Bitmap.createBitmap(decoder.width.coerceAtLeast(w), decoder.height.coerceAtLeast(h), Bitmap.Config.ARGB_8888)
        PixelCopy.request(surface, bmp, { r ->
            if (r != PixelCopy.SUCCESS) { Phone.note("Screenshot failed"); return@request }
            Thread {
                val name = "Phone ${java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.ROOT).format(java.util.Date())}.png"
                val v = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PhoneCast")
                }
                contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)?.let { uri ->
                    contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
                Phone.note("Saved $name in Pictures/PhoneCast")
            }.start()
        }, Handler(HandlerThread("shot").apply { start() }.looper))
    }

    private fun startRecording(v: TextView) {
        if (decoder.width == 0) return
        val name = "Phone ${java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.ROOT).format(java.util.Date())}.mp4"
        decoder.recorder = Recorder(this, decoder.width, decoder.height, name)
        send(Mirror.KEYFRAME)
        v.setTextColor(u.red)
    }

    private fun stopRecording(v: TextView? = null) {
        val r = decoder.recorder ?: return
        decoder.recorder = null
        r.stop()?.let { Phone.note("Saved $it in Movies/PhoneCast") }
        v?.setTextColor(u.text)
    }

    // ---- stats ----

    @Volatile private var rtt = -1
    private val statTick = object : Runnable {
        override fun run() {
            send(Mirror.PING, ByteBuffer.allocate(8).putLong(SystemClock.uptimeMillis()).array())
            val rec = decoder.recorder?.let { " · ⏺ ${it.seconds / 60}:${"%02d".format(it.seconds % 60)}" } ?: ""
            stats.text = if (decoder.frames > 0) "${decoder.width}×${decoder.height} · ${decoder.fps} fps" + (if (rtt >= 0) " · $rtt ms" else "") + rec else ""
            Phone.lastNote?.takeIf { System.currentTimeMillis() - it.first < 4000 }?.let { stats.text = it.second }
            main.postDelayed(this, 1000)
        }
    }

    private fun send(type: Int, p: ByteArray = ByteArray(0)) { link?.send(type, p) }
}

/** The mirror connection (port 27183). Login with the mirror key from the link ("T1:" + HMAC), else the PIN. */
class MirrorLink(private val host: String, private val mirrorKey: String?, private val pin: String) {
    var onPacket: ((Int, ByteArray) -> Unit)? = null
    var onReady: ((Boolean) -> Unit)? = null
    var onClosed: ((String) -> Unit)? = null
    @Volatile private var closed = false
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private val q = java.util.concurrent.LinkedBlockingQueue<ByteArray>()

    fun start() = Thread({ run() }, "mirror").start()

    private fun run() {
        try {
            val s = Socket().apply { tcpNoDelay = true; receiveBufferSize = 4 shl 20; connect(InetSocketAddress(host, Mirror.PORT), 6000) }
            socket = s
            out = s.getOutputStream()
            Thread({ writeLoop() }, "mirror-write").start()
            val input = DataInputStream(s.getInputStream().buffered(256 * 1024))
            var nonce: ByteArray? = null
            s.soTimeout = 1500
            try {
                val t = input.readUnsignedByte(); val len = input.readInt()
                if (t == Mirror.NONCE && len in 1..64) nonce = ByteArray(len).also { input.readFully(it) }
            } catch (_: IOException) {}
            s.soTimeout = 15_000
            send(Mirror.HELLO, (if (nonce != null && !mirrorKey.isNullOrEmpty()) "T1:" + Crypto.mirrorProof(mirrorKey, nonce) else pin).toByteArray())
            while (!closed) {
                val t = input.readUnsignedByte(); val len = input.readInt()
                if (len < 0 || len > (64 shl 20)) throw IOException("bad packet")
                val p = ByteArray(len); input.readFully(p)
                when (t) {
                    Mirror.HELLO_OK -> onReady?.invoke(p.isNotEmpty() && p[0].toInt() == 1)
                    Mirror.HELLO_BAD -> { finish("the phone didn't accept the login. Pair again in Settings."); return }
                    Mirror.STOPPED -> { finish(if (p.isNotEmpty() && p[0].toInt() == 1) "the phone locked (Android ends screen sharing then)." else "sharing was stopped on the phone."); return }
                    else -> onPacket?.invoke(t, p)
                }
            }
        } catch (e: Exception) { finish(if (closed) "closed" else e.message ?: "connection lost") }
    }

    /** Queued: touches come from the main thread, which may not use the network. */
    fun send(type: Int, p: ByteArray) {
        if (closed) return
        q.offer(ByteBuffer.allocate(3 + p.size).order(ByteOrder.BIG_ENDIAN).put(type.toByte()).putShort(p.size.toShort()).put(p).array())
    }

    private fun writeLoop() {
        try {
            val o = out ?: return
            while (!closed) {
                var f = q.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                while (true) { o.write(f); f = q.poll() ?: break }
                o.flush()
            }
        } catch (_: Exception) { finish("write error") }
    }

    fun close() = finish("closed")
    private fun finish(why: String) {
        if (closed) return
        closed = true
        try { socket?.close() } catch (_: Exception) {}
        onClosed?.invoke(why)
    }
}
