package de.finn.phonecast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChargeTest {
    @Test fun netPower() {
        assertEquals(0.04, Charge.netWatts(10_000.0, 4000)!!, 0.0001)
        assertEquals(-4.0, Charge.netWatts(-1_000_000.0, 4000)!!, 0.0001)
        assertNull(Charge.netWatts(0.0, 4000))
    }
    // 4400 mAh battery: at 10 % the counter says 440 mAh are left
    @Test fun fastChargeFromTenPercent() {
        // 70 % = 3080 mAh at 4 A = 46.2 min, then 20 % = 880 mAh at 2 A = 26.4 min -> ~73 min
        assertEquals(73, Charge.minutesToFull(10, 440_000, 4_000_000))
    }

    @Test fun aboveEightyOnlyTheTaper() {
        // 10 % = 440 mAh at 1 A (half of 2 A) = 26.4 min
        assertEquals(27, Charge.minutesToFull(90, 3_960_000, 2_000_000))
    }

    @Test fun noGuessWithoutData() {
        assertNull(Charge.minutesToFull(50, 0, 2_000_000))       // counter unreadable
        assertNull(Charge.minutesToFull(50, 2_200_000, 20_000))  // trickle / draining
        assertNull(Charge.minutesToFull(50, 2_200_000, -900_000))
        assertNull(Charge.minutesToFull(100, 4_400_000, 1_000_000))
        assertNull(Charge.minutesToFull(0, 0, 1_000_000))
    }

    @Test fun learnsInvertedCurrentWhileUnplugged() {
        assertEquals(1, Charge.learnSign(0, -600_000, plugged = false))   // draining reads negative: Android's convention
        assertEquals(-1, Charge.learnSign(0, 600_000, plugged = false))   // draining reads positive: inverted phone
        assertEquals(-1, Charge.learnSign(-1, -2_000_000, plugged = true)) // plugged readings never change it
        assertEquals(1, Charge.learnSign(1, 50_000, plugged = false))     // too small to tell
        assertEquals(0, Charge.learnSign(0, 0, plugged = false))
    }

    @Test fun invertedPhoneGetsTimeToFull() {
        val ua = Charge.corrected(-2_000_000, sign = -1)
        assertEquals(2_000_000L, ua)
        assertEquals(27, Charge.minutesToFull(90, 3_960_000, ua))
        assertEquals(-900_000L, Charge.corrected(-900_000, sign = 1))
        assertEquals(-900_000L, Charge.corrected(-900_000, sign = 0))
    }
}
