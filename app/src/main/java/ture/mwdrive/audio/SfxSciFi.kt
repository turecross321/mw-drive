package ture.mwdrive.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * The sci-fi sound set: the same events as the cinematic set, voiced with synth tricks instead of booms and
 * noise - FM (one sine bending another's pitch: metallic, laser-like), ring modulation (two tones multiplied:
 * robotic wobble), bit-crushing (fewer samples and steps: digital grit), stereo ping-pong echoes and
 * true left/right movement. Output: interleaved stereo float, peak-normalized, with a reverb tail.
 */
internal object SfxSciFi {

    /** Kick-in "warp jump": sub boom, a rising FM laser chirp and shimmer, bouncing left/right. */
    fun launch(sr: Int): FloatArray {
        val n = (sr * 2.4).toInt()
        val l = DoubleArray(n); val r = DoubleArray(n)
        sub(l, r, sr, 70.0, 30.0, 0.22, 1.0)
        fm(l, r, sr, len = 0.55, pan = 0.0,
            carrier = { t -> 180.0 * (2400.0 / 180.0).pow((t / 0.4).coerceAtMost(1.0)) },
            ratio = 1.5, index = { t -> 6.0 * exp(-t / 0.18) + 0.8 },
            env = { t -> (t / 0.01).coerceAtMost(1.0) * exp(-t / 0.22) }, amp = 0.55)
        // shimmer: three detuned rising sines
        for ((k, det) in doubleArrayOf(0.0, 0.007, -0.006).withIndex()) {
            tone(l, r, sr, len = 0.9, pan = (k - 1) * 0.6,
                freq = { t -> 600.0 * (1 + det) * (3200.0 / 600.0).pow((t / 0.6).coerceAtMost(1.0)) },
                env = { t -> if (t < 0.12) t / 0.12 else exp(-(t - 0.12) / 0.3) }, amp = 0.12)
        }
        crack(l, r, sr, 0.25, seed = 7)
        return finish(l, r, sr, echoMs = 125.0, echoFb = 0.45, feedback = 0.86, damp = 0.3, wet = 0.38)
    }

    /** Gear change "servo snap": a short descending FM "pew" with a metallic ring-modulated click. */
    fun shift(sr: Int): FloatArray {
        val n = (sr * 1.6).toInt()
        val l = DoubleArray(n); val r = DoubleArray(n)
        fm(l, r, sr, len = 0.12, pan = 0.0,
            carrier = { t -> 2000.0 * (400.0 / 2000.0).pow((t / 0.07).coerceAtMost(1.0)) },
            ratio = 2.0, index = { t -> 3.0 * exp(-t / 0.04) }, env = { t -> (t / 0.002).coerceAtMost(1.0) * exp(-t / 0.035) }, amp = 0.7)
        ringClick(l, r, sr, 1800.0, 0.008, 0.5, seed = 3)
        sub(l, r, sr, 110.0, 50.0, 0.05, 0.6)
        return finish(l, r, sr, echoMs = 70.0, echoFb = 0.35, feedback = 0.87, damp = 0.45, wet = 0.38)
    }

    /** Hard brake "power-down": a wobbly ring-modulated tone diving 900 -> 50 Hz, getting grittier, in a big icy room. */
    fun brake(sr: Int): FloatArray {
        val n = (sr * 2.4).toInt()
        val l = DoubleArray(n); val r = DoubleArray(n)
        sub(l, r, sr, 62.0, 28.0, 0.3, 0.9)
        var ph = 0.0; var mph = 0.0
        val len = (sr * 1.0).toInt()
        for (i in 0 until len) {
            val t = i.toDouble() / sr
            val f = 900.0 * (50.0 / 900.0).pow((t / 0.9).coerceAtMost(1.0))
            mph += 2 * PI * f * 2.0 / sr
            ph += 2 * PI * f / sr
            val fmIdx = 0.5 + 3.5 * t
            val v = sin(ph + fmIdx * sin(mph)) * (0.55 + 0.45 * sin(2 * PI * 37.0 * t))   // ring-mod wobble at 37 Hz
            val e = (t / 0.01).coerceAtMost(1.0) * exp(-t / 0.45)
            l[i] += v * e * 0.5; r[i] += v * e * 0.5
        }
        return finish(l, r, sr, echoMs = 180.0, echoFb = 0.3, feedback = 0.9, damp = 0.05, wet = 0.55)
    }

    /** Nitro "hyperdrive charge": a rising FM pad whose shimmer speeds up, swelling into the tail. */
    fun nitro(sr: Int): FloatArray {
        val n = (sr * 2.0).toInt()
        val l = DoubleArray(n); val r = DoubleArray(n)
        val len = 1.4
        var ph = 0.0; var mph = 0.0
        for (i in 0 until (sr * len).toInt()) {
            val t = i.toDouble() / sr
            val p = t / len
            val f = 110.0 * 2.0.pow(p)
            ph += 2 * PI * f / sr; mph += 2 * PI * f * 2.01 / sr
            val trem = 0.6 + 0.4 * sin(2 * PI * (4.0 * t + 7.0 * t * t))   // tremolo 4 -> 18 Hz
            // fast attack (~80 ms), long tail: it lands the moment boost maxes out
            val env = if (t < 0.08) sin(t / 0.08 * PI / 2).pow(2) else exp(-(t - 0.08) * 2.2)
            val pad = sin(ph + (2.0 + 2.0 * p) * sin(mph))
            val sh = sin(2 * PI * 1760.0 * t + 0.4 * sin(2 * PI * 6.0 * t)) * 0.25 + sin(2 * PI * 2637.0 * t) * 0.15
            l[i] += (pad * 0.35 + sh * 0.6) * env * trem
            r[i] += (pad * 0.35 + sh * 0.6 * -1) * env * trem   // shimmer out of phase: wide
        }
        sub(l, r, sr, 140.0, 60.0, 0.08, 0.5)   // a soft thump up front so it registers instantly
        return finish(l, r, sr, echoMs = 160.0, echoFb = 0.4, feedback = 0.9, damp = 0.2, wet = 0.5)
    }

    /** Riser: a rising FM saw-ish tone through a sweeping phaser, tremolo speeding up. */
    fun riser(sr: Int): FloatArray {
        val len = 2.4
        val n = (sr * (len + 0.6)).toInt()
        val l = DoubleArray(n); val r = DoubleArray(n)
        var ph = 0.0; var mph = 0.0
        val ap = DoubleArray(4); val apR = DoubleArray(4)
        for (i in 0 until (sr * len).toInt()) {
            val t = i.toDouble() / sr
            val p = t / len
            val f = 110.0 * 2.0.pow(p * 3)   // three octaves up
            ph += 2 * PI * f / sr; mph += 2 * PI * f / sr
            val x = sin(ph + 2.2 * sin(mph))
            val trem = 0.7 + 0.3 * sin(2 * PI * (6.0 * t + 5.0 * t * t / len))
            val fade = if (t > len - 0.08) ((len - t) / 0.08).coerceAtLeast(0.0) else 1.0
            val env = p.pow(1.5) * trem * fade * 0.5
            // phaser: 4 all-pass stages swept at 0.5 Hz, mixed with the dry
            val coef = 0.6 + 0.35 * sin(2 * PI * 0.5 * t)
            l[i] += (x + allpass(x, coef, ap)) * env
            r[i] += (x + allpass(x, -coef * 0.9, apR)) * env
        }
        return finish(l, r, sr, echoMs = 110.0, echoFb = 0.3, feedback = 0.82, damp = 0.4, wet = 0.25)
    }

    /** Blow-off "airlock vent": a flanged hiss with a falling "pshew" tone. */
    fun blowoff(sr: Int): FloatArray {
        val n = (sr * 1.7).toInt()
        val l = DoubleArray(n); val r = DoubleArray(n)
        var rng = 0xA1B2L
        val hp = Biquad().apply { highpass(1200.0, 0.7, sr) }; val sh = DoubleArray(2)
        val buf = DoubleArray(sr / 50); var w = 0
        val len = (sr * 0.9).toInt()
        for (i in 0 until len) {
            val t = i.toDouble() / sr
            rng = xs(rng)
            val x = hp.process(noise(rng), sh, 0)
            buf[w] = x
            val d = (0.0015 + 0.0012 * sin(2 * PI * 3.0 * t)) * sr   // flanger
            val y = x + buf[((w - d.toInt()) % buf.size + buf.size) % buf.size]
            w = (w + 1) % buf.size
            val env = (t / 0.006).coerceAtMost(1.0) * exp(-t / 0.2)
            l[i] += y * env * 0.7; r[i] += (x - buf[((w - d.toInt() * 2) % buf.size + buf.size) % buf.size]) * env * 0.7
        }
        tone(l, r, sr, len = 0.35, pan = 0.0, freq = { t -> 1200.0 * (300.0 / 1200.0).pow(t / 0.3) },
            env = { t -> (t / 0.005).coerceAtMost(1.0) * exp(-t / 0.1) }, amp = 0.35)
        return finish(l, r, sr, echoMs = 90.0, echoFb = 0.35, feedback = 0.9, damp = 0.35, wet = 0.4)
    }

    /** Speed milestone "fly-by": a tone that drops in pitch (Doppler) while it passes from left to right. */
    fun swoosh(sr: Int): FloatArray {
        val n = (sr * 1.4).toInt()
        val l = DoubleArray(n); val r = DoubleArray(n)
        var ph = 0.0
        var rng = 0x51L
        val bp = Biquad(); val st = DoubleArray(2)
        val len = 0.8
        for (i in 0 until (sr * len).toInt()) {
            val t = i.toDouble() / sr
            val p = t / len
            val f = 1400.0 - 700.0 / (1 + exp(-(p - 0.5) * 12))          // Doppler drop around the pass
            ph += 2 * PI * f / sr
            if (i % 32 == 0) bp.bandpass(f * 2, 2.0, sr)
            rng = xs(rng)
            // loud almost at once (~50 ms), then trails off as it flies past
            val env = if (t < 0.05) t / 0.05 else ((len - t) / (len - 0.05)).coerceIn(0.0, 1.0).pow(1.3)
            val v = (sin(ph) * 0.5 + bp.process(noise(rng), st, 0) * 0.6) * env
            val pan = -1.0 + 2.0 * p
            l[i] += v * (1 - pan) / 2 * 1.4; r[i] += v * (1 + pan) / 2 * 1.4
        }
        return finish(l, r, sr, echoMs = 0.0, echoFb = 0.0, feedback = 0.84, damp = 0.35, wet = 0.3)
    }

    /** Overrun crackle "plasma zaps": short bit-crushed FM zips at random pitches, thinning out. */
    fun crackle(sr: Int): FloatArray {
        val n = (sr * 1.5).toInt()
        val l = DoubleArray(n); val r = DoubleArray(n)
        var rng = 0x2A9L
        var t0 = 0.0   // first zap right away
        while (t0 < 1.05) {
            rng = xs(rng)
            val u = (rng and 0xFFFF) / 65536.0
            val f0 = 300.0 + 2700.0 * u
            val dur = 0.005 + 0.02 * u
            val off = (t0 * sr).toInt()
            val pan = (u - 0.5) * 1.4
            val strength = (0.4 + 0.6 * u) * (1.0 - t0 / 1.2)
            var ph = 0.0; var mph = 0.0
            for (i in 0 until (dur * sr * 3).toInt()) {
                if (off + i >= n) break
                val t = i.toDouble() / sr
                val f = f0 * exp(-t / dur)                               // a fast downward zip
                ph += 2 * PI * f / sr; mph += 2 * PI * f * 3.0 / sr
                var v = sin(ph + 4.0 * sin(mph)) * exp(-t / dur) * strength
                v = floor(v * 6) / 6                                       // bit-crush: 6 steps
                l[off + i] += v * (1 - pan) / 2; r[off + i] += v * (1 + pan) / 2
            }
            t0 += 0.025 + 0.11 * u * (0.3 + t0)
        }
        return finish(l, r, sr, echoMs = 60.0, echoFb = 0.25, feedback = 0.7, damp = 0.55, wet = 0.22)
    }

    /**
     * Turbo whine loop: FM tone at exactly [SfxSynth.TURBO_HZ] (sidebands at whole multiples, slow chorus at 2 Hz,
     * all whole cycles per second) so the 1 s buffer loops without a seam. Pitch is moved by the playback rate.
     */
    fun turboLoop(sr: Int): FloatArray {
        val n = sr
        val out = FloatArray(n * 2)
        val f = SfxSynth.TURBO_HZ.toDouble()
        for (i in 0 until n) {
            val t = i.toDouble() / sr
            val m = sin(2 * PI * f * 3 * t) * (1.2 + 0.4 * sin(2 * PI * 2.0 * t))
            val a = sin(2 * PI * f * t + m)
            val b = sin(2 * PI * f * 2 * t + 0.5 * sin(2 * PI * 4.0 * t))
            out[2 * i] = ((a * 0.6 + b * 0.15) * 0.5).toFloat()
            out[2 * i + 1] = ((a * 0.6 - b * 0.15) * 0.5).toFloat()
        }
        return out
    }

    // --- building blocks

    private fun fm(
        l: DoubleArray, r: DoubleArray, sr: Int, len: Double, pan: Double,
        carrier: (Double) -> Double, ratio: Double, index: (Double) -> Double, env: (Double) -> Double, amp: Double,
    ) {
        var ph = 0.0; var mph = 0.0
        for (i in 0 until (len * sr).toInt().coerceAtMost(l.size)) {
            val t = i.toDouble() / sr
            val f = carrier(t)
            ph += 2 * PI * f / sr; mph += 2 * PI * f * ratio / sr
            val v = sin(ph + index(t) * sin(mph)) * env(t) * amp
            l[i] += v * (1 - pan) / 2 * 2; r[i] += v * (1 + pan) / 2 * 2
        }
    }

    private fun tone(l: DoubleArray, r: DoubleArray, sr: Int, len: Double, pan: Double, freq: (Double) -> Double, env: (Double) -> Double, amp: Double) {
        var ph = 0.0
        for (i in 0 until (len * sr).toInt().coerceAtMost(l.size)) {
            val t = i.toDouble() / sr
            ph += 2 * PI * freq(t) / sr
            val v = sin(ph) * env(t) * amp
            l[i] += v * (1 - pan) / 2 * 2; r[i] += v * (1 + pan) / 2 * 2
        }
    }

    private fun sub(l: DoubleArray, r: DoubleArray, sr: Int, f0: Double, f1: Double, tau: Double, amp: Double) {
        var ph = 0.0
        for (i in 0 until (sr * tau * 6).toInt().coerceAtMost(l.size)) {
            val t = i.toDouble() / sr
            ph += 2 * PI * (f1 + (f0 - f1) * exp(-t / 0.05)) / sr
            val v = sin(ph) * (t / 0.002).coerceAtMost(1.0) * exp(-t / tau) * amp
            l[i] += v; r[i] += v
        }
    }

    private fun crack(l: DoubleArray, r: DoubleArray, sr: Int, amp: Double, seed: Long) {
        var rng = seed * 0x9E3779B97F4A7C15uL.toLong() or 1
        val hp = Biquad().apply { highpass(3000.0, 0.7, sr) }; val st = DoubleArray(2)
        for (i in 0 until (sr * 0.03).toInt()) {
            rng = xs(rng)
            val v = hp.process(noise(rng), st, 0) * exp(-i.toDouble() / sr / 0.006) * amp
            l[i] += v; r[i] += v
        }
    }

    private fun ringClick(l: DoubleArray, r: DoubleArray, sr: Int, f: Double, tau: Double, amp: Double, seed: Long) {
        var rng = seed * 0x9E3779B97F4A7C15uL.toLong() or 1
        for (i in 0 until (sr * tau * 8).toInt()) {
            val t = i.toDouble() / sr
            rng = xs(rng)
            val v = noise(rng) * sin(2 * PI * f * t) * exp(-t / tau) * amp
            l[i] += v; r[i] += v
        }
    }

    /** One first-order all-pass per stage, [st] holds the stage memories. */
    private fun allpass(x: Double, a: Double, st: DoubleArray): Double {
        var y = x
        for (k in st.indices) { val o = -a * y + st[k]; st[k] = y + a * o; y = o }
        return y
    }

    /** Ping-pong echo (left -> right -> left ...) then the shared stereo reverb, peak-normalized to 0.89. */
    private fun finish(l: DoubleArray, r: DoubleArray, sr: Int, echoMs: Double, echoFb: Double, feedback: Double, damp: Double, wet: Double): FloatArray {
        val n = l.size
        if (echoMs > 0) {
            val d = (echoMs / 1000 * sr).toInt()
            for (i in d until n) {
                // what left d samples ago now sounds on the right, and vice versa
                l[i] += r[i - d] * echoFb
                r[i] += l[i - d] * echoFb
            }
        }
        val rv = StereoReverb(sr, feedback, damp)
        val out = FloatArray(n * 2)
        val lr = DoubleArray(2)
        var peak = 1e-9
        for (i in 0 until n) {
            rv.process((l[i] + r[i]) * 0.5, lr)
            val a = l[i] * (1 - wet * 0.5) + lr[0] * wet
            val b = r[i] * (1 - wet * 0.5) + lr[1] * wet
            out[2 * i] = a.toFloat(); out[2 * i + 1] = b.toFloat()
            peak = max(peak, max(abs(a), abs(b)))
        }
        val k = (0.89 / peak).toFloat()
        for (i in out.indices) out[i] *= k
        val fade = (sr * 0.005).toInt()
        for (j in 0 until fade) {
            val g = j.toFloat() / fade
            out[out.size - 2 - 2 * j] *= g; out[out.size - 1 - 2 * j] *= g
        }
        return out
    }

    private fun xs(x0: Long): Long { var x = x0; x = x xor (x shl 13); x = x xor (x ushr 7); x = x xor (x shl 17); return x }
    private fun noise(r: Long) = (r and 0xFFFF).toDouble() / 32768.0 - 1.0
}
