package ture.mwdrive.obd

import kotlin.math.exp

/**
 * Turns a slow, stepwise signal (OBD: ~10-20 samples/s) into a smooth one that can be read every frame (60 Hz).
 * Pure (no Android) so it is unit-testable.
 *
 * Between samples the value is extrapolated along the recent trend (a least-squares slope over the last few
 * samples, so 1 km/h speed steps don't make it jerky), for at most about one sample interval, so a late sample
 * makes it hold rather than run away. When a new sample arrives the prediction is usually a little off: instead of
 * jumping, that error is faded out over a fraction of a sample interval. No added delay: a sudden change (a stab of
 * the pedal) shows up as soon as its sample does, just spread over a few frames.
 */
class SignalSmoother(
    private val min: Float = Float.NEGATIVE_INFINITY,
    private val max: Float = Float.POSITIVE_INFINITY,
    /** How much of the trend to follow between samples (0 = hold the last sample, 1 = full extrapolation). */
    private val trend: Float = 1f,
) {
    private val ts = LongArray(N)
    private val vs = FloatArray(N)
    private var count = 0
    private var head = 0           // index of the newest sample
    private var slope = 0f         // per ms
    private var intervalMs = 70f   // typical time between samples (EMA)
    private var offset = 0f        // fading correction: shown - prediction at the moment a sample arrived
    private var offsetAt = 0L

    val hasData get() = count > 0

    fun reset() { count = 0; offset = 0f; slope = 0f }

    /** A new reading [v] taken at [tMs] (monotonic ms). [nowMs] is the frame clock, for a seamless hand-over. */
    fun onSample(v: Float, tMs: Long, nowMs: Long = tMs) {
        if (count > 0 && tMs <= ts[head]) return
        val shownBefore = if (count > 0) value(nowMs) else v
        if (count > 0) {
            val gap = (tMs - ts[head]).toFloat()
            if (gap > GAP_RESET_MS) count = 0   // the stream stalled: start over, no stale trend
            else intervalMs += (gap.coerceIn(10f, 500f) - intervalMs) * 0.2f
        }
        head = (head + 1) % N
        ts[head] = tMs; vs[head] = v
        if (count < N) count++
        val fit = fitSlope() * trend
        slope = if (count > 2) slope + (fit - slope) * SLOPE_K else fit   // calm the trend: whole-km/h steps make it jitter
        // the shown value continues from where it was; the difference fades out
        offset = if (count > 1) shownBefore - predict(nowMs) else 0f
        offsetAt = nowMs
    }

    /** The smoothed value at [nowMs]. */
    fun value(nowMs: Long): Float {
        if (count == 0) return 0f
        val age = (nowMs - offsetAt).coerceAtLeast(0L).toFloat()
        val fade = exp(-age / (intervalMs * FADE))
        return (predict(nowMs) + offset * fade).coerceIn(min, max)
    }

    private fun predict(nowMs: Long): Float {
        val ahead = (nowMs - ts[head]).toFloat().coerceIn(0f, intervalMs * MAX_AHEAD)
        return (vs[head] + slope * ahead).coerceIn(min, max)
    }

    /** Least-squares slope (per ms) over the stored samples, newest first. */
    private fun fitSlope(): Float {
        if (count < 2) return 0f
        val t0 = ts[head]
        var st = 0.0; var sv = 0.0
        for (k in 0 until count) { val i = (head - k + N) % N; st += (ts[i] - t0); sv += vs[i] }
        val mt = st / count; val mv = sv / count
        var num = 0.0; var den = 0.0
        for (k in 0 until count) {
            val i = (head - k + N) % N
            val dt = ts[i] - t0 - mt
            num += dt * (vs[i] - mv); den += dt * dt
        }
        return if (den > 0) (num / den).toFloat() else 0f
    }

    companion object {
        private const val N = 5                 // samples in the trend fit (~250-400 ms of OBD)
        private const val SLOPE_K = 0.5f        // how fast the trend follows a new fit
        private const val MAX_AHEAD = 1.2f      // extrapolate at most this many sample intervals
        private const val FADE = 0.45f          // correction time constant, in sample intervals
        private const val GAP_RESET_MS = 1000L
    }
}
