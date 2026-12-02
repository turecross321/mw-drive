package ture.mwdrive.audio

import kotlin.math.max

/**
 * Learns one car's throttle range from OBD PID 0x11 (throttle valve position, 0..100 %), which is never 0 at
 * rest: the valve stays a little open at idle (often 10–18 %), and wide open is often 75–90 %. Pure, testable.
 *
 * - Only learns while the engine runs (rpm >= [ENGINE_RUNNING_RPM]): with the ignition on and the engine off,
 *   some cars park the valve at odd positions.
 * - A new lowest / highest point only counts once it held for [CONFIRM] samples in a row, so one glitchy
 *   reading can't skew the range for the whole drive.
 * - A small dead zone at the bottom keeps "foot off" at exactly 0 even when idle wobbles by a percent or two.
 * - [idle] / [wot] can be saved and restored, so the range survives between drives (per car).
 */
class ThrottleCal(idle: Float = Float.NaN, wot: Float = Float.NaN) {
    var idle = idle; private set
    var wot = wot; private set
    /** True when [idle] or [wot] changed since the last [markSaved]. */
    var dirty = false; private set

    private var lowRun = 0
    private var lowCand = 0f
    private var highRun = 0
    private var highCand = 0f

    /** Feeds one raw reading; returns the calibrated pedal 0..1. */
    fun sample(raw: Float, rpm: Float): Float {
        if (raw > 0f && raw <= 100f && rpm >= ENGINE_RUNNING_RPM) learn(raw)
        return calibrated(raw)
    }

    fun calibrated(raw: Float): Float {
        if (idle.isNaN()) return 0f
        // until a real floor-it has been seen, a firm press shouldn't already count as wide open
        val top = if (wot.isNaN()) idle + DEFAULT_SPAN else max(wot, idle + DEFAULT_SPAN)
        val x = ((raw - idle) / max(1f, top - idle)).coerceIn(0f, 1f)
        return ((x - DEAD_ZONE) / (1f - DEAD_ZONE)).coerceIn(0f, 1f)
    }

    fun markSaved() { dirty = false }

    private fun learn(raw: Float) {
        if (idle.isNaN()) { idle = raw; dirty = true; return }   // first reading: best guess until confirmed lower
        if (raw < idle) {
            // the run's HIGHEST value: a single dip inside the run doesn't drag idle down further
            lowCand = if (lowRun == 0) raw else max(lowCand, raw)
            if (++lowRun >= CONFIRM) { idle = lowCand; lowRun = 0; dirty = true }
        } else lowRun = 0
        if (wot.isNaN() || raw > wot) {
            highCand = if (highRun == 0) raw else minOf(highCand, raw)
            if (++highRun >= CONFIRM) { wot = highCand; highRun = 0; dirty = true }
        } else highRun = 0
    }

    companion object {
        const val ENGINE_RUNNING_RPM = 400f
        const val CONFIRM = 3
        const val DEAD_ZONE = 0.03f
        const val DEFAULT_SPAN = 55f   // wide open is at least idle + 55 % (most cars read 80-90 % flat out); until a real floor-it is seen, that's the guess
    }
}
