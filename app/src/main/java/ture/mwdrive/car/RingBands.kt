package ture.mwdrive.car

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * The circular NCS-style spectrum ring: [bars] bars around the album cover, mirrored left/right so bass sits at the
 * bottom and treble at the top on both sides. Pure (no Android) so it is unit-testable.
 *
 * Each bar shows how many dB its band is above/below its OWN recent average: a typical ~6 dB swing in real music
 * moves a bar about half its length, so kicks and snares pump the ring. (Android's visualizer feed is
 * level-normalized, so absolute levels barely change; mapping them directly left the ring looking still.
 * Tuned on a real Spotify capture: bass bar swings ~0.3 -> 1.0 on every beat.)
 *
 * Full mode (stopped): snappier. Calm mode (moving): a little softer and smoother, still clearly on the beat.
 * No audio: a gentle breathing wave.
 */
class RingBands(val bars: Int = 64) {
    val values = FloatArray(bars)
    private var time = 0.0
    private var avgDb = FloatArray(0)
    private var norm = FloatArray(0)

    /** [bandsDb]: per-band level in dB (low..high), e.g. Spectrum.bandsDb. [full]: 0 = calm .. 1 = full mode. */
    fun update(bandsDb: FloatArray, hasAudio: Boolean, full: Float, dt: Float) {
        time += dt
        val half = bars / 2
        val live = hasAudio && bandsDb.isNotEmpty()
        if (live) {
            if (avgDb.size != bandsDb.size) { avgDb = bandsDb.copyOf(); norm = FloatArray(bandsDb.size) }
            val k = 1f - exp(-dt / AVG_SECONDS)
            val dbPerBar = 11f + 3f * (1f - full)      // calm: a 6 dB swing moves a bar a bit less
            for (j in bandsDb.indices) {
                avgDb[j] += (bandsDb[j] - avgDb[j]) * k
                norm[j] = (REST + (bandsDb[j] - avgDb[j]) / dbPerBar).coerceIn(0.06f, 1f)
            }
        }
        val attack = 1f - exp(-dt / (0.02f + 0.03f * (1f - full)))
        val release = 1f - exp(-dt / (0.08f + 0.12f * (1f - full)))
        for (i in 0 until bars) {
            // mirror: index 0 = bottom; both halves go bottom -> top
            val m = if (i < half) i else bars - 1 - i
            val target = if (live) {
                val pos = m.toFloat() / (half - 1).coerceAtLeast(1) * (norm.size - 1)
                val a = pos.toInt().coerceIn(0, norm.size - 1)
                val b = (a + 1).coerceAtMost(norm.size - 1)
                val f = pos - a
                norm[a] * (1 - f) + norm[b] * f
            } else {
                breathing(m, half)
            }
            val v = values[i]
            values[i] = v + (target - v) * (if (target > v) attack else release)
        }
    }

    private fun breathing(m: Int, half: Int): Float =
        0.10f + 0.06f * sin(time * 1.3 + m * 2 * PI / half).toFloat() + 0.03f * sin(time * 0.7).toFloat()

    private companion object {
        const val AVG_SECONDS = 0.8f   // what "normal" means for a band
        const val REST = 0.32f         // bar length at its average level
    }
}
