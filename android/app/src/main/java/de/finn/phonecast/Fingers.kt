package de.finn.phonecast

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One finger a computer holds on this phone. [S]: Android's stroke (InputService); null = it hasn't gone down yet. */
class Finger<S>(var x: Float, var y: Float) {
    var lastX = x
    var lastY = y
    var stroke: S? = null
    var up = false
    /** Where the finger first went down (the joystick's centre). */
    val downX = x
    val downY = y
    /** After a re-press, hold still until then so the game registers the touch before the slide. */
    var holdUntil = 0L
}

/** Which fingers are down, and whether Android has answered for every gesture sent. No Android in here (tests); InputService sends the gestures. Main thread. */
class Fingers<S> {
    val held = HashMap<Int, Finger<S>>()
    /** Fingers whose lift hasn't been sent yet but whose id may already belong to a new touch. */
    val ending = ArrayList<Finger<S>>()

    private var sent = 0L
    private var answered = 0L
    /** A gesture goes to Android: its number for [answered]. */
    fun sending(): Long = ++sent
    /** Android finished or cancelled gesture [n], and so every one before it. A refused or unanswered gesture stays open until a later one is answered. */
    fun answered(n: Long) { if (n > answered) answered = n }

    /** No finger is down and nothing sent can still arrive. */
    val quiet: Boolean get() = held.isEmpty() && ending.isEmpty() && answered == sent

    fun down(id: Int, x: Float, y: Float) {
        val f = held[id]
        if (f != null && f.up && f.stroke != null) ending.add(f) // must still send its lift
        if (f == null || f.up) held[id] = Finger(x, y) else { f.x = x; f.y = y }
    }
    fun move(id: Int, x: Float, y: Float) { held[id]?.let { it.x = x; it.y = y } }
    fun up(id: Int, x: Float, y: Float) { held[id]?.let { it.x = x; it.y = y; it.up = true } }

    /** Lifts fingers where they are, for good: they are never pressed again, and one that hadn't gone down yet doesn't tap any more. */
    fun lift(which: (Int) -> Boolean) {
        for (id in held.keys.filter(which)) {
            val f = held.remove(id) ?: continue
            if (f.stroke == null) continue
            f.x = f.lastX; f.y = f.lastY; f.up = true
            ending.add(f)
        }
    }

    companion object {
        /** What of a computer's input counts while an agent's question is open: letting go, nothing else. */
        fun letsGo(type: Int, p: ByteArray): Boolean =
            type == Proto.TOUCH && p.size >= 6 && (p[0].toInt() == Proto.TOUCH_UP || p[0].toInt() == Proto.TOUCH_CANCEL_ALL)

        /**
         * Lifts everything, then waits until it is [quiet]; false when that takes longer than [waitMs]. [post] runs things in order
         * on the main thread. The lift is posted once and never taken back: however late it runs, it runs before any touch that
         * comes in after the question, so it can't hit a newer one.
         */
        fun drain(post: (Runnable) -> Unit, lift: () -> Unit, quiet: () -> Boolean, waitMs: Long = 1000): Boolean {
            post(Runnable { lift() })
            val end = System.nanoTime() + waitMs * 1_000_000
            while (true) {
                val look = FutureTask { quiet() }
                post(look)
                val left = (end - System.nanoTime()) / 1_000_000
                if (try { look.get(maxOf(left, 1), TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { look.cancel(false); false }) return true
                if (System.nanoTime() >= end) return false
                Thread.sleep(20)
            }
        }
    }
}
