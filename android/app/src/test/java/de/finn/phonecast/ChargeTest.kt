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
}
