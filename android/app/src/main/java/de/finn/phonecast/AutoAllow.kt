package de.finn.phonecast

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

private const val WINDOW_MS = 6_000L
internal fun freshRequest(now: Long, at: Long) = at != 0L && now - at in 0 until WINDOW_MS

/**
 * "Don't ask every time" (Settings, both off by default). Android wants a yes for every single screen share and has no
 * lasting permission for it, so with the switch on, the Accessibility service presses "Share screen" in Android's own
 * question: only in the few seconds after Pockdoor itself opened it, and only when that question names Pockdoor.
 */
internal object AutoAllow {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var requestedAt = 0L
    private var until = 0L

    /** Someone who may skip the question asked for the screen: a paired computer, the phone's own buttons, an unlock. */
    fun requested() { requestedAt = SystemClock.elapsedRealtime() }
    fun locked(c: Context) = c.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    /** Right before Android's question opens. */
    fun arm(c: Context) {
        val now = SystemClock.elapsedRealtime()
        val ok = freshRequest(now, requestedAt)
        requestedAt = 0
        if (!ok || !Prefs.autoScreen(c) || locked(c) || InputService.instance == null) return
        until = now + WINDOW_MS
        main.removeCallbacks(look)
        main.postDelayed(look, 80)
    }

    /** The question was answered (by us or by a finger). */
    fun disarm() { until = 0; main.removeCallbacks(look) }

    private val look = object : Runnable {
        override fun run() {
            val svc = InputService.instance
            if (svc == null || SystemClock.elapsedRealtime() >= until) return disarm()
            if (press(svc)) return disarm()
            main.postDelayed(this, 80)
        }
    }

    private fun press(svc: AccessibilityService): Boolean = try {
        val root = svc.rootInActiveWindow
        root != null && root.packageName == "com.android.systemui" &&
            root.findAccessibilityNodeInfosByText(svc.applicationInfo.loadLabel(svc.packageManager).toString()).isNotEmpty() &&
            root.findAccessibilityNodeInfosByViewId("android:id/button1").firstOrNull { it.isEnabled && it.isVisibleToUser }
                ?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
    } catch (_: Exception) { false }
}
