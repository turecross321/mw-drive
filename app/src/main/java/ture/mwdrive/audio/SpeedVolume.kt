package ture.mwdrive.audio

import kotlin.math.sqrt

/**
 * "Volume by speed": how much louder (or quieter) the music should be at each speed, calibrated by the user.
 * A dB value per point in [SPEEDS]; in between it's interpolated in a straight line, beyond the ends it holds.
 * Pure (no Android) so it's unit-testable.
 */
object SpeedVolume {
    /** Calibration points, km/h. */
    val SPEEDS = floatArrayOf(0f, 30f, 50f, 70f, 90f, 110f, 130f, 160f)
    const val MIN_DB = -12f
    const val MAX_DB = 15f

    /** The old single-slider behaviour ([loudDb] at 130 km/h, curved), as a starting curve. */
    fun fromLoudAt130(loudDb: Float): List<Float> = SPEEDS.map { v ->
        val k = (v / 130f).coerceIn(0f, 1.15f)
        round1(loudDb * k * sqrt(k)).coerceIn(MIN_DB, MAX_DB)
    }

    val DEFAULT: List<Float> = fromLoudAt130(8f)

    /** Extra dB at [kmh]. A curve of the wrong length (old / corrupt data) counts as flat. */
    fun dbAt(curve: List<Float>, kmh: Float): Float {
        if (curve.size != SPEEDS.size) return 0f
        val v = kmh.coerceAtLeast(0f)
        if (v >= SPEEDS.last()) return curve.last()
        val i = segment(v)
        val f = (v - SPEEDS[i]) / (SPEEDS[i + 1] - SPEEDS[i])
        return curve[i] + (curve[i + 1] - curve[i]) * f
    }

    /**
     * "Louder / quieter here": moves the curve by [deltaDb] at [kmh], shared between the two points around it
     * (all of it on a point when you're right at it), so it changes the volume exactly where you are now.
     */
    fun nudge(curve: List<Float>, kmh: Float, deltaDb: Float): List<Float> {
        val c = if (curve.size == SPEEDS.size) curve.toMutableList() else DEFAULT.toMutableList()
        val v = kmh.coerceAtLeast(0f)
        if (v >= SPEEDS.last()) { c[c.lastIndex] = clamp(c.last() + deltaDb); return c }
        val i = segment(v)
        val f = (v - SPEEDS[i]) / (SPEEDS[i + 1] - SPEEDS[i])
        // weights w0 = 1 - f, w1 = f; dividing by w0² + w1² makes the curve at v move by exactly deltaDb
        val norm = (1f - f) * (1f - f) + f * f
        c[i] = clamp(c[i] + deltaDb * (1f - f) / norm)
        c[i + 1] = clamp(c[i + 1] + deltaDb * f / norm)
        return c
    }

    fun encode(curve: List<Float>): String = curve.joinToString(",") { "%.2f".format(java.util.Locale.ROOT, it) }

    fun decode(s: String?): List<Float>? = s?.split(',')?.mapNotNull { it.trim().toFloatOrNull() }
        ?.takeIf { it.size == SPEEDS.size }?.map { clamp(it) }

    private fun segment(v: Float): Int {
        for (i in 0 until SPEEDS.size - 1) if (v < SPEEDS[i + 1]) return i
        return SPEEDS.size - 2
    }

    private fun clamp(db: Float) = db.coerceIn(MIN_DB, MAX_DB)
    private fun round1(x: Float) = Math.round(x * 10f) / 10f
}
