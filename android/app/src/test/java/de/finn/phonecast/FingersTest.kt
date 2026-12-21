package de.finn.phonecast

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** What happens to a computer's fingers when an agent's question opens. Strings stand in for Android's strokes. */
class FingersTest {
    private val f = Fingers<String>()
    private fun held(id: Int, x: Float = 10f) { f.down(id, x, x); f.held[id]!!.stroke = "s$id" }
    private fun touch(action: Int) = byteArrayOf(action.toByte(), 1, 0, 0, 0, 0)

    @Test fun onlyLettingGoCountsDuringAQuestion() {
        assertTrue(Fingers.letsGo(Proto.TOUCH, touch(Proto.TOUCH_UP)))
        assertTrue(Fingers.letsGo(Proto.TOUCH, touch(Proto.TOUCH_CANCEL_ALL)))
        for (a in listOf(Proto.TOUCH_DOWN, Proto.TOUCH_MOVE)) assertFalse(Fingers.letsGo(Proto.TOUCH, touch(a)))
        for (t in listOf(Proto.GLOBAL, Proto.TEXT, Proto.KEY)) assertFalse(Fingers.letsGo(t, touch(Proto.TOUCH_UP)))
        assertFalse(Fingers.letsGo(Proto.TOUCH, byteArrayOf(Proto.TOUCH_UP.toByte())))
    }

    @Test fun liftedDuringAQuestion() {
        held(1); held(2); f.move(1, 50f, 50f)
        f.lift { it == 1 }
        assertEquals(setOf(2), f.held.keys)
        val e = f.ending.single()
        assertTrue(e.up); assertEquals("s1", e.stroke); assertEquals("where it was, no last move", 10f, e.x)
    }

    @Test fun fingerThatNeverWentDownDoesntTap() {
        f.down(1, 5f, 5f); f.up(1, 5f, 5f)
        f.lift { true }
        assertTrue(f.held.isEmpty() && f.ending.isEmpty())
    }

    @Test fun ordinaryTouches() {
        held(1); f.up(1, 20f, 20f); f.down(1, 30f, 30f)             // the id is used again before the lift was sent
        assertEquals(20f, f.ending.single().x); assertEquals(30f, f.held[1]!!.x); assertFalse(f.held[1]!!.up)
        f.move(9, 1f, 1f); f.up(9, 1f, 1f); assertEquals(1, f.held.size)
    }

    @Test fun unansweredGestureIsntQuiet() {
        assertTrue(f.quiet)
        val a = f.sending(); assertFalse(f.quiet); f.answered(a); assertTrue(f.quiet)
        val lost = f.sending(); assertFalse(f.quiet)               // Android never says a word, or refused it
        val next = f.sending(); f.answered(lost); assertFalse("a late answer isn't one for the newer gesture", f.quiet)
        f.answered(next); assertTrue(f.quiet)                      // answered in order: all before it are over too
        held(1); assertFalse(f.quiet)
    }

    @Test fun drainThatTimesOutStillLiftsTheOldFingerOnly() {
        val main = ArrayList<Runnable>()                           // a main thread that is stuck
        held(1)
        assertFalse(Fingers.drain({ main.add(it) }, { f.lift { true } }, { f.quiet }, 60))
        assertFalse(f.held[1]!!.up)
        main.add(Runnable { held(1, 99f) })                        // the question is off; the user touches again with the same id
        main.forEach { it.run() }
        assertEquals("the old one", 10f, f.ending.single().lastX); assertTrue(f.ending.single().up)
        assertEquals(99f, f.held[1]!!.x); assertFalse(f.held[1]!!.up)
    }

    @Test fun drainWaitsForTheLift() {
        val main = LinkedBlockingQueue<Runnable>()
        val t = thread(isDaemon = true) { try { while (true) main.take().run() } catch (_: InterruptedException) {} }
        main.put { held(1) }
        var lifts = 0
        val ok = Fingers.drain({ main.put(it) }, { f.lift { true }; val n = f.sending(); lifts++
            thread { Thread.sleep(60); main.put { f.ending.clear(); f.answered(n) } } }, { f.quiet }, 3000)
        assertTrue(ok); assertEquals(1, lifts); assertTrue(f.quiet)
        t.interrupt()
    }
}
