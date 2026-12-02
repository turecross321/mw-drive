package ture.mwdrive.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Log-band spectrum analyser over a mono ring buffer. Pure Kotlin (no Android), so it is unit-testable.
 * [update] reads the N samples that end [delaySamples] before writePos, FFTs them and smooths [bands] (0..1).
 */
class Spectrum(private val n: Int = 2048, val bandCount: Int = 40, private val fMin: Double = 30.0, private val fMax: Double = 16000.0) {
    val bands = FloatArray(bandCount)
    /** Latest raw (unsmoothed) per-band level in dB, -90 when silent. */
    val bandsDb = FloatArray(bandCount) { -90f }
    private val re = DoubleArray(n)
    private val im = DoubleArray(n)
    private val window = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / (n - 1)) }

    fun update(ring: FloatArray, writePos: Long, delaySamples: Int, sampleRate: Int, hasAudio: Boolean) {
        if (!hasAudio) { decay(); return }
        val mask = ring.size - 1
        val end = writePos - delaySamples
        if (end < n) { decay(); return }
        for (i in 0 until n) {
            re[i] = ring[((end - n + i).toInt()) and mask] * window[i]
            im[i] = 0.0
        }
        fft(re, im)
        val binHz = sampleRate.toDouble() / n
        for (b in 0 until bandCount) {
            val lo = fMin * exp(ln(fMax / fMin) * b / bandCount)
            val hi = fMin * exp(ln(fMax / fMin) * (b + 1) / bandCount)
            val i0 = (lo / binHz).toInt().coerceIn(1, n / 2 - 1)
            val i1 = max(i0 + 1, (hi / binHz).toInt().coerceIn(1, n / 2))
            var peak = 0.0
            for (i in i0 until i1) peak = max(peak, sqrt(re[i] * re[i] + im[i] * im[i]))
            // full-scale sine with a Hann window peaks at ~n/4
            val db = 20 * log10((peak / (n / 4.0)).coerceAtLeast(1e-7))
            bandsDb[b] = db.toFloat().coerceAtLeast(-90f)
            val v = ((db + 90) / 90).toFloat().coerceIn(0f, 1f)
            bands[b] = if (v > bands[b]) bands[b] + (v - bands[b]) * 0.6f else bands[b] * 0.86f + v * 0.14f
        }
    }

    private fun decay() { for (i in bands.indices) bands[i] *= 0.85f; bandsDb.fill(-90f) }

    companion object {
        /** In-place iterative radix-2 FFT. Size must be a power of two. */
        fun fft(re: DoubleArray, im: DoubleArray) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
            }
            var len = 2
            while (len <= n) {
                val ang = -2 * PI / len
                val wr = cos(ang); val wi = sin(ang)
                var i = 0
                while (i < n) {
                    var cr = 1.0; var ci = 0.0
                    for (k in 0 until len / 2) {
                        val ar = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                        val ai = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                        re[i + k + len / 2] = re[i + k] - ar; im[i + k + len / 2] = im[i + k] - ai
                        re[i + k] += ar; im[i + k] += ai
                        val ncr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = ncr
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }
}
