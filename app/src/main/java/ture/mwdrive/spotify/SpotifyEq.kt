package ture.mwdrive.spotify

import ture.mwdrive.Mix
import ture.mwdrive.audio.Biquad
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** The smoothed chain parameters actually applied (same meaning as the original local-audio processor). */
data class ChainParams(
    val cutoff: Double = 20000.0,
    val q: Double = 0.9,
    val hpHz: Double = 20.0,
    val bassDb: Double = 0.0,
    val presenceDb: Double = 0.0,
    val airDb: Double = 0.0,
    val gain: Double = 1.0,
    val wet: Double = 0.0,
    val width: Double = 1.0,
    val drive: Double = 0.0,
    val sweepHz: Double = 1000.0,
    val sweepDb: Double = 0.0,
    val panDb: Double = 0.0,        // corner tilt (+ = right louder)
    val pressure: Double = 0.0,     // 0..1 low-end squeeze (multiband compressor)
    val stutter: Double = 0.0,      // 0..1 rev-limiter chop depth (not smoothed: it's a gate)
    val reverb: Double = 0.0,       // 0..1 reverb send (accelerating)
)

/**
 * Fast into a muffle (and fast into the boost colours), musical on the way back out. Attack times are
 * kept short because the DSP stage adds its own ~10 ms frame and Bluetooth adds more downstream.
 */
class ParamSmoother {
    var p = ChainParams(); private set

    fun step(t: Mix, dt: Double): ChainParams {
        fun k(tau: Double) = 1 - exp(-dt / tau)
        val c = p
        val target = ln(t.cutoffHz.toDouble().coerceIn(80.0, 20000.0))
        val cur = ln(c.cutoff)
        val cutoff = exp(cur + (target - cur) * k(if (target < cur) 0.02 else t.cutoffRelease.toDouble().coerceAtLeast(0.02)))
        val gain = c.gain + (t.gain - c.gain) * k(if (t.gain < c.gain) 0.02 else 0.25)
        val wet = c.wet + (t.wet - c.wet) * k(if (t.wet > c.wet) 0.05 else 0.8)
        fun glide(v: Double, to: Float) = v + (to - v) * k(if (to > v) 0.05 else 0.4)
        val q = c.q + (t.resonance - c.q) * k(0.05)
        val hp = exp(ln(c.hpHz) + (ln(t.highpassHz.toDouble().coerceIn(10.0, 1000.0)) - ln(c.hpHz)) * k(0.05))
        p = ChainParams(
            cutoff, q, hp, glide(c.bassDb, t.bassDb), glide(c.presenceDb, t.presenceDb), glide(c.airDb, t.airDb),
            gain, wet, glide(c.width, t.width), glide(c.drive, t.drive),
            exp(ln(c.sweepHz) + (ln(t.sweepHz.toDouble().coerceIn(100.0, 16000.0)) - ln(c.sweepHz)) * k(0.04)),
            glide(c.sweepDb, t.sweepDb),
            c.panDb + (t.panDb - c.panDb) * k(0.15),
            c.pressure + (t.pressure - c.pressure) * k(if (t.pressure > c.pressure) 0.1 else 0.35),
            t.stutter.toDouble(),
            // swells in over ~0.15 s, lets the tail ring out over ~0.8 s
            c.reverb + (t.reverb - c.reverb) * k(if (t.reverb > c.reverb) 0.15 else 0.8),
        )
        return p
    }
}

/**
 * Maps the effect chain onto a DynamicsProcessing pre-EQ: N log-spaced bands, each band's gain set to the
 * chain's magnitude response at the band center. Overall gain is left out (it goes to the input gain).
 */
object SpotifyEq {
    const val BANDS = 24
    private const val SR = 48000

    /** Upper cutoff of each band, 20 Hz .. 20 kHz log-spaced (the last band ends at 20 kHz). */
    fun bandEdges(n: Int = BANDS): FloatArray = FloatArray(n) { (20.0 * 1000.0.pow((it + 1).toDouble() / n)).toFloat() }

    fun bandCenters(edges: FloatArray): DoubleArray = DoubleArray(edges.size) {
        val lo = if (it == 0) 20.0 else edges[it - 1].toDouble()
        sqrt(lo * edges[it])
    }

    fun gainsDb(p: ChainParams, centers: DoubleArray, out: FloatArray = FloatArray(centers.size)): FloatArray {
        val hp = Biquad().apply { highpass(p.hpHz, 0.707, SR) }
        val ls = Biquad().apply { lowShelf(110.0, p.bassDb, SR) }
        val pk = Biquad().apply { peaking(3200.0, 0.8, p.presenceDb, SR) }
        val hs = Biquad().apply { highShelf(9000.0, p.airDb, SR) }
        val sw = Biquad().apply { peaking(p.sweepHz, 1.6, p.sweepDb, SR) }
        val lp = Biquad().apply { lowpass(p.cutoff.coerceAtMost(SR * 0.45), p.q, SR) }
        val qComp = 1.0 / (1.0 + 0.25 * (p.q - 0.9).coerceAtLeast(0.0))
        for (i in centers.indices) {
            val f = centers[i]
            // stages at rest are skipped so the neutral state leaves Spotify untouched
            var m = ls.magnitude(f, SR) * pk.magnitude(f, SR) * hs.magnitude(f, SR)
            if (p.hpHz > 25.0) m *= hp.magnitude(f, SR)
            if (p.sweepDb > 0.05) m *= sw.magnitude(f, SR)
            if (p.cutoff < 19000.0 || p.q > 1.0) m *= lp.magnitude(f, SR) * qComp
            out[i] = (20 * log10(m.coerceAtLeast(1e-6))).toFloat().coerceIn(MIN_DB, MAX_DB)
        }
        return out
    }

    fun inputGainDb(p: ChainParams): Float = (20 * log10(p.gain.coerceAtLeast(1e-3))).toFloat().coerceIn(-30f, 18f)

    const val MIN_DB = -40f
    const val MAX_DB = 15f
}

/** Finds the session id of a started media player owned by [uid] in `dumpsys audio` output. */
object AudioDumpParser {
    private val CONFIG = Regex("""AudioPlaybackConfiguration .*?u/pid:(\d+)/\d+ state:(\w+) .*?sessionId:(\d+)""")

    fun findSession(dump: String, uid: Int): Int? {
        var started: Int? = null
        var any: Int? = null
        for (line in dump.lineSequence()) {
            if (!line.contains("AudioPlaybackConfiguration")) continue
            val m = CONFIG.find(line) ?: continue
            if (m.groupValues[1].toInt() != uid) continue
            val session = m.groupValues[3].toInt()
            if (session == 0) continue
            val media = line.contains("usage=USAGE_MEDIA") || line.contains("usage=USAGE_GAME")
            if (!media) continue
            if (m.groupValues[2] == "started") started = session
            any = session
        }
        return started ?: any
    }
}
