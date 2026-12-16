package de.finn.phonecast

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.SystemClock


/**
 * Charging speed and time to full for the hub STATUS ("watts", "fullMin", "fullBy").
 * Sampled every 2 s by Hub.pushStatus; the current is smoothed so one spike doesn't swing the estimate.
 */
object Charge {
    data class Reading(val watts: Double?, val fullMin: Int?, val by: String?)

    private var emaUa = 0.0
    private var lastAt = 0L
    private var wasPlugged = false

    /**
     * Android says CURRENT_NOW is positive while charging, but some phones report it the other way round.
     * While unplugged the battery can only drain, so a clear reading then tells us this phone's sign.
     * +1 = Android's convention, -1 = inverted, 0 = not seen unplugged yet (assume Android's).
     */
    @Volatile private var sign = 0
    private const val SIGN_PREF = "charge_current_sign"

    /** The sign learned from one raw reading, or [known] when the reading can't tell. */
    fun learnSign(known: Int, rawUa: Long, plugged: Boolean): Int =
        if (plugged || kotlin.math.abs(rawUa) < 100_000) known else if (rawUa < 0) 1 else -1

    fun corrected(rawUa: Long, sign: Int): Long = if (sign < 0) -rawUa else rawUa

    /** Current into the battery in µA (+ charging, - draining), sign-corrected for this phone. 0 = unreadable. */
    fun microAmps(c: Context, bm: BatteryManager, plugged: Boolean): Long {
        val cur = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).toLong()
        if (cur == Long.MIN_VALUE || cur == Int.MIN_VALUE.toLong()) return 0
        val prefs = c.getSharedPreferences("phonecast", Context.MODE_PRIVATE)
        if (sign == 0) sign = prefs.getInt(SIGN_PREF, 0)
        val learned = learnSign(sign, cur, plugged)
        if (learned != sign) { sign = learned; prefs.edit().putInt(SIGN_PREF, learned).apply() }
        return corrected(cur, sign)
    }

    // Low current may simply be trickle charging. Never infer units from magnitude.
    fun netWatts(ua: Double, mv: Int): Double? = if (ua == 0.0 || mv <= 0) null else ua * mv / 1e9

    @Synchronized
    fun read(c: Context, bm: BatteryManager, bat: Intent): Reading? {
        val plugged = bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale
        val mv = bat.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val ua = microAmps(c, bm, plugged)
        val now = SystemClock.elapsedRealtime()
        // restart the average on plug/unplug and after a pause (the status loop only runs while linked)
        emaUa = if (plugged != wasPlugged || now - lastAt > 10_000 || emaUa == 0.0) ua.toDouble() else emaUa * 0.75 + ua * 0.25
        wasPlugged = plugged; lastAt = now
        val watts = if (ua == 0L) null else netWatts(emaUa, mv)
        if (!plugged) return Reading(watts, null, null)
        if (bat.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_FULL || level >= 100)
            return Reading(watts, 0, "full")
        if (bat.getIntExtra(BatteryManager.EXTRA_STATUS, 0) != BatteryManager.BATTERY_STATUS_CHARGING) return Reading(watts, null, null)
        // Android's own estimate knows the charger and the phone's taper; Samsung fills it in, many others return -1
        val sys = try { bm.computeChargeTimeRemaining() } catch (_: Exception) { -1L }
        if (sys in 1..86_400_000L) return Reading(watts, ((sys + 59_999) / 60_000).toInt(), "android")
        if (ua <= 0L) return Reading(watts, null, null)
        val counter = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER).toLong() // µAh left
        return Reading(watts, minutesToFull(level, counter, emaUa.toLong()), "estimate")
    }

    /**
     * Minutes from [level] % to 100 % at [microAmps] into the battery, given [chargeCounterUah] left in it.
     * Phones charge at full speed to about 80 % and then taper; above 80 % we count half the current.
     */
    fun minutesToFull(level: Int, chargeCounterUah: Long, microAmps: Long): Int? {
        if (level !in 1..99 || chargeCounterUah <= 0 || microAmps < 50_000) return null // < 50 mA: trickle, no honest guess
        val capacity = chargeCounterUah * 100.0 / level
        val to80 = capacity * (80 - level).coerceAtLeast(0) / 100
        val to100 = capacity * (100 - maxOf(level, 80)) / 100
        val hours = to80 / microAmps + to100 / (microAmps * 0.5)
        val min = (hours * 60).toInt() + 1
        return if (min in 1..24 * 60) min else null
    }
}
