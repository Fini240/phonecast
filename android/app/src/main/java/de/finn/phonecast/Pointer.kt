package de.finn.phonecast

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * The linked Mac's pointer on this phone ("shared keyboard & mouse"): push the Mac's (or, through the Mac, the PC's)
 * pointer over the edge where the phone sits in the layout and a mouse arrow appears here. The Mac does the maths
 * and sends where the arrow is (0..65535 of the screen, so rotation and the Fold's two screens just work) plus the
 * touches, text and keys, which go through InputService like the mirror's. The arrow is an accessibility overlay:
 * no extra permission, and it never takes a touch (the injected taps go through it).
 */
class PhonePointer(private val svc: InputService) {
    companion object {
        const val AT = 0       // u16 x, u16 y: show the arrow there
        const val HIDE = 1     // the pointer left the phone
        const val INPUT = 2    // u8 Proto type, payload: TOUCH / GLOBAL / TEXT / KEY for InputService
        /** Finger ids of the hub pointer: slot 7, clear of the mirror viewers' slots (StreamServer.FINGER_SLOT apiece). */
        const val FINGER_BASE = 7 * StreamServer.FINGER_SLOT
    }

    private val wm = svc.getSystemService(WindowManager::class.java)
    private var view: Arrow? = null
    /** The Mac's mouse is on this phone right now. */
    val shown: Boolean get() = view != null
    private var tx = 0; private var ty = 0
    private var framePending = false

    /** Main thread. */
    fun packet(p: ByteArray) {
        if (p.isEmpty()) return
        when (p[0].toInt()) {
            AT -> if (p.size >= 5) {
                val nx = ((p[1].toInt() and 0xff) shl 8 or (p[2].toInt() and 0xff)) / 65535f
                val ny = ((p[3].toInt() and 0xff) shl 8 or (p[4].toInt() and 0xff)) / 65535f
                val (w, h) = screen()
                tx = Math.round(nx * (w - 1)); ty = Math.round(ny * (h - 1))
                show()
            }
            HIDE -> hide()
            INPUT -> if (p.size >= 2) svc.handle(p[1].toInt() and 0xff, p.copyOfRange(2, p.size))
        }
    }

    /** The Mac went away: no finger stays down, no arrow stays on screen. */
    fun lost() {
        svc.handle(Proto.TOUCH, byteArrayOf(Proto.TOUCH_CANCEL_ALL.toByte(), FINGER_BASE.toByte(), 0, 0, 0, 0))
        hide()
    }

    private fun screen(): Pair<Int, Int> {
        val d = svc.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        @Suppress("DEPRECATION") d.getRealMetrics(m)
        return m.widthPixels to m.heightPixels
    }

    private fun show() {
        if (view == null) {
            // a dark phone would swallow the pointer: wake the screen (the lock screen can be swiped away with the mouse)
            val pm = svc.getSystemService(PowerManager::class.java)
            if (!pm.isInteractive) {
                @Suppress("DEPRECATION")
                pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "phonecast:pointer").acquire(3000)
            }
            val v = Arrow(svc)
            val lp = WindowManager.LayoutParams(v.w, v.h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.START
                x = tx; y = ty
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                title = "PhoneCast pointer"
            }
            try { wm.addView(v, lp); view = v } catch (e: Exception) { android.util.Log.w("PhoneCastPointer", "overlay", e) }
            return
        }
        // up to 250 moves a second arrive: move the window once per frame
        if (!framePending) {
            framePending = true
            Choreographer.getInstance().postFrameCallback {
                framePending = false
                val v = view ?: return@postFrameCallback
                val lp = v.layoutParams as WindowManager.LayoutParams
                if (lp.x != tx || lp.y != ty) { lp.x = tx; lp.y = ty; try { wm.updateViewLayout(v, lp) } catch (_: Exception) {} }
            }
        }
    }

    private fun hide() {
        view?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        view = null
    }

    /** A classic arrow, white with a dark edge; its tip is the window's top-left corner (the touch point). */
    private class Arrow(c: Context) : View(c) {
        private val d = c.resources.displayMetrics.density
        val w = (15 * d).toInt(); val h = (23 * d).toInt()
        private val path = Path().apply {
            val s = d * 1.05f
            moveTo(1f * s, 1f * s); lineTo(1f * s, 18f * s); lineTo(5.2f * s, 14f * s); lineTo(8.2f * s, 20.5f * s)
            lineTo(11f * s, 19.3f * s); lineTo(8f * s, 13f * s); lineTo(13.5f * s, 13f * s); close()
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.3f * d; strokeJoin = Paint.Join.ROUND }
        override fun onDraw(canvas: Canvas) { canvas.drawPath(path, fill); canvas.drawPath(path, edge) }
    }
}
