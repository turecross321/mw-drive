package ture.mwdrive.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * Synthesized impact sounds (no samples): each is a dry hit rendered through a stereo algorithmic reverb
 * (Freeverb-style damped combs + allpasses), peak-normalized. Output: interleaved stereo float, -1..1.
 */
object SfxSynth {
    enum class Sound { SHIFT, LAUNCH, BRAKE, NITRO, RISER, BLOWOFF, SWOOSH, CRACKLE, THUD }

    /** Sound set: [SCIFI] (synth: FM, ring mod, bit-crush, ping-pong) or [CINEMATIC] (booms, whooshes, crunch). */
    enum class Style { SCIFI, CINEMATIC }

    fun render(sound: Sound, sr: Int, style: Style): FloatArray =
        if (style == Style.CINEMATIC || sound == Sound.THUD) render(sound, sr) else when (sound) {
            Sound.SHIFT -> SfxSciFi.shift(sr)
            Sound.LAUNCH -> SfxSciFi.launch(sr)
            Sound.BRAKE -> SfxSciFi.brake(sr)
            Sound.NITRO -> SfxSciFi.nitro(sr)
            Sound.RISER -> SfxSciFi.riser(sr)
            Sound.BLOWOFF -> SfxSciFi.blowoff(sr)
            Sound.SWOOSH -> SfxSciFi.swoosh(sr)
            Sound.CRACKLE -> SfxSciFi.crackle(sr)
            Sound.THUD -> thud(sr)
        }

    fun turboLoop(sr: Int, style: Style): FloatArray = if (style == Style.SCIFI) SfxSciFi.turboLoop(sr) else turboLoop(sr)

    /** The cinematic set. */
    fun render(sound: Sound, sr: Int): FloatArray = when (sound) {
        Sound.SHIFT -> shift(sr)
        Sound.LAUNCH -> launch(sr)
        Sound.BRAKE -> brake(sr)
        Sound.NITRO -> nitro(sr)
        Sound.RISER -> riser(sr)
        Sound.BLOWOFF -> blowoff(sr)
        Sound.SWOOSH -> swoosh(sr)
        Sound.CRACKLE -> crackle(sr)
        Sound.THUD -> thud(sr)
    }

    /**
     * Overrun crackle: a burst of exhaust pops after a lift from high revs. Irregular little cracks (band-passed
     * noise ticks) with the odd deeper "bap", thinning out over about a second; a short dark room around them.
     */
    fun crackle(sr: Int): FloatArray {
        val n = (sr * 1.5).toInt()
        val dry = DoubleArray(n)
        var rng = 0x5EED1234L
        var t = 0.0   // first pop right away (no lead-in: it should feel like the lift caused it)
        var k = 0
        while (t < 1.05) {
            rng = xorshift(rng)
            val r = (rng and 0xFFFF) / 65536.0
            val pop = DoubleArray((sr * 0.08).toInt())
            val strength = (0.35 + 0.65 * r) * (1.0 - t / 1.2)
            noiseHit(pop, sr, hp = 700.0 + 1500 * r, lp = 5500.0, tau = 0.002 + 0.004 * r, amp = strength, seed = 100L + k)
            if (r > 0.6) thump(pop, sr, 180.0, 90.0, 0.01, 0.012, strength * 0.7)   // the odd deeper "bap"
            val off = (t * sr).toInt()
            for (i in pop.indices) if (off + i < n) dry[off + i] += pop[i]
            // gaps grow as the burst dies out (dense at first, then the last few stragglers)
            t += 0.025 + 0.11 * r * (0.3 + t)
            k++
        }
        return finish(dry, sr, feedback = 0.7, damp = 0.55, wet = 0.22)
    }

    /** Bump / pothole: a soft, deep knock you feel more than hear. */
    fun thud(sr: Int): FloatArray {
        val n = (sr * 0.9).toInt()
        val dry = DoubleArray(n)
        thump(dry, sr, 70.0, 38.0, 0.03, 0.07, 1.0)
        noiseHit(dry, sr, hp = null, lp = 220.0, tau = 0.02, amp = 0.35, seed = 71)
        return finish(dry, sr, feedback = 0.6, damp = 0.7, wet = 0.15)   // dry on purpose: felt, not heard
    }

    /**
     * Turbo whistle loop (mono, interleaved stereo): a slightly breathy tone at exactly [TURBO_HZ] with whole
     * cycles in the buffer so it loops without a seam; its pitch is moved by the playback rate.
     */
    fun turboLoop(sr: Int): FloatArray {
        val n = sr   // 1 s; TURBO_HZ whole cycles
        // render a little past the end and crossfade that overhang into the start: the noise part has no
        // natural period, so without this it would click once a second where the loop wraps
        val xf = sr / 100
        val raw = FloatArray((n + xf) * 2)
        var rng = 0x7B1L
        val bp = Biquad().apply { bandpass(TURBO_HZ * 1.0, 6.0, sr) }; val st = DoubleArray(2)
        // warm-up the filter so the loop start matches its end closely
        repeat(sr / 4) { rng = xorshift(rng); bp.process(noise(rng), st, 0) }
        for (i in 0 until n + xf) {
            val t = i.toDouble() / sr
            rng = xorshift(rng)
            val tone = sin(2 * PI * TURBO_HZ * t) * 0.6 + sin(2 * PI * TURBO_HZ * 2 * t) * 0.12
            val air = bp.process(noise(rng), st, 0) * 0.5
            val v = ((tone + air) * 0.5).toFloat()
            raw[2 * i] = v; raw[2 * i + 1] = v
        }
        val out = raw.copyOf(n * 2)
        for (i in 0 until xf) {
            val g = i.toFloat() / xf
            for (c in 0..1) out[2 * i + c] = raw[2 * i + c] * g + raw[2 * (n + i) + c] * (1 - g)
        }
        return out
    }

    const val TURBO_HZ = 1200

    /**
     * Gear shift: a gearbox "clunk-THUMP". A short knock as the lever leaves the gear, then ~70 ms later
     * a deep body thump as the next gear bites. Dark, short room reverb (no bright/metallic content).
     */
    fun shift(sr: Int): FloatArray {
        val n = (sr * 1.6).toInt()
        val dry = DoubleArray(n)
        val knock = DoubleArray(n)
        thump(knock, sr, 150.0, 60.0, 0.03, 0.04, 0.6)
        noiseHit(knock, sr, hp = null, lp = 700.0, tau = 0.012, amp = 0.45, seed = 11)
        val bite = DoubleArray(n)
        thump(bite, sr, 90.0, 34.0, 0.06, 0.15, 1.0)
        noiseHit(bite, sr, hp = null, lp = 380.0, tau = 0.03, amp = 0.4, seed = 12)
        val off = (sr * 0.015).toInt()   // the bite right behind the knock: one tight hit, no lag
        for (i in 0 until n) {
            dry[i] += knock[i] * 0.8
            if (i + off < n) dry[i + off] += bite[i]
        }
        // a slightly longer hall (0.84): with the bite moved forward the tail still rings to ~1.5 s
        return finish(dry, sr, feedback = 0.84, damp = 0.6, wet = 0.3)
    }

    /** Launch / kick-in: instant boom + crack, then an upward whoosh riding into the reverb. */
    fun launch(sr: Int): FloatArray {
        val n = (sr * 2.4).toInt()
        val dry = DoubleArray(n)
        thump(dry, sr, 75.0, 32.0, 0.25, 0.25, 1.0)
        noiseHit(dry, sr, hp = null, lp = 800.0, tau = 0.05, amp = 0.5, seed = 21)
        noiseHit(dry, sr, hp = 2500.0, lp = null, tau = 0.008, amp = 0.35, seed = 22)
        sweep(dry, sr, from = 300.0, to = 7000.0, len = 0.7, q = 1.4, amp = 0.38, seed = 23) { t ->
            if (t < 0.15) (t / 0.15).pow(2) else exp(-(t - 0.15) * 4.0)
        }
        return finish(dry, sr, feedback = 0.88, damp = 0.25, wet = 0.4)
    }

    /** Hard brake: low boom + downward sweep + gritty crunch, cold bright reverb. */
    fun brake(sr: Int): FloatArray {
        val n = (sr * 2.4).toInt()
        val dry = DoubleArray(n)
        thump(dry, sr, 62.0, 28.0, 0.3, 0.3, 0.9)
        sweep(dry, sr, from = 5000.0, to = 180.0, len = 0.9, q = 1.8, amp = 0.45, seed = 31) { t -> exp(-t / 0.45) }
        // crunch: gated noise grains
        var rng = 0x51F0A3L
        val lp = Biquad().apply { lowpass(2500.0, 0.7, sr) }
        val st = DoubleArray(2)
        val len = (sr * 0.35).toInt()
        var gate = 0.0
        for (i in 0 until len.coerceAtMost(n)) {
            rng = xorshift(rng)
            if (i % (sr / 200) == 0) gate = if ((rng and 0xFF) > 150) 1.0 else 0.15
            val t = i.toDouble() / sr
            dry[i] += lp.process(noise(rng), st, 0) * gate * exp(-t / 0.08) * 0.4
        }
        return finish(dry, sr, feedback = 0.9, damp = 0.05, wet = 0.55)
    }

    /** Nitro at MAX boost: subtle airy swell with a shimmer. */
    fun nitro(sr: Int): FloatArray {
        val n = (sr * 2.0).toInt()
        val dry = DoubleArray(n)
        var rng = 0x7A11L
        val hp = Biquad().apply { highpass(3000.0, 0.7, sr) }
        val st = DoubleArray(2)
        val len = (sr * 1.4).toInt()
        // hits the moment boost maxes out: a soft thump up front, then the airy swell (fast attack, long tail)
        thump(dry, sr, 120.0, 55.0, 0.04, 0.09, 0.55)
        for (i in 0 until len) {
            val t = i.toDouble() / sr
            rng = xorshift(rng)
            val env = if (t < 0.08) sin(t / 0.08 * PI / 2).pow(2) else exp(-(t - 0.08) * 2.2)
            val trem = 0.75 + 0.25 * sin(2 * PI * 7.0 * t)
            // airy rush + a low swell underneath (no tonal/bell content)
            dry[i] += hp.process(noise(rng), st, 0) * env * 0.2 * trem + sin(2 * PI * 55.0 * t) * env * 0.25
        }
        return finish(dry, sr, feedback = 0.9, damp = 0.2, wet = 0.5)
    }

    /**
     * Acceleration riser (~2.4 s): noise swept up 300 Hz -> 7 kHz + a sub tone gliding up an octave, with a
     * tremolo that speeds up (tension). Faded out early by the player when you lift.
     */
    fun riser(sr: Int): FloatArray {
        val len = 2.4
        val n = (sr * (len + 0.6)).toInt()
        val dry = DoubleArray(n)
        sweep(dry, sr, from = 300.0, to = 7000.0, len = len, q = 2.2, amp = 0.55, seed = 41) { t ->
            val p = (t / len).coerceIn(0.0, 1.0)
            val trem = 0.7 + 0.3 * sin(2 * PI * (6.0 * t + 5.0 * t * t / len))   // 6 Hz -> 16 Hz
            p.pow(1.6) * trem * (if (t > len - 0.08) ((len - t) / 0.08).coerceAtLeast(0.0) else 1.0)
        }
        var phase = 0.0
        for (i in 0 until (sr * len).toInt()) {
            val t = i.toDouble() / sr
            val p = t / len
            phase += 2 * PI * (55.0 * 2.0.pow(p)) / sr
            dry[i] += sin(phase) * p.pow(1.3) * 0.35 * (if (t > len - 0.08) ((len - t) / 0.08) else 1.0)
        }
        return finish(dry, sr, feedback = 0.82, damp = 0.4, wet = 0.25)
    }

    /** Turbo blow-off: a sharp "pssh" (band-passed noise) that flutters out ("tu-tu-tu"). */
    fun blowoff(sr: Int): FloatArray {
        val n = (sr * 1.7).toInt()
        val dry = DoubleArray(n)
        var rng = 0xB0FFL
        val bp = Biquad().apply { bandpass(2600.0, 0.9, sr) }
        val hp = Biquad().apply { highpass(900.0, 0.7, sr) }
        val sb = DoubleArray(2); val sh = DoubleArray(2)
        val len = (sr * 1.0).toInt()
        for (i in 0 until len) {
            val t = i.toDouble() / sr
            rng = xorshift(rng)
            val x = hp.process(bp.process(noise(rng), sb, 0), sh, 0)
            val env = (t / 0.008).coerceAtMost(1.0) * exp(-t / 0.22)
            // flutter after the initial blast: 22 Hz -> 14 Hz chop
            val flutter = if (t < 0.12) 1.0 else 0.45 + 0.55 * (0.5 + 0.5 * sin(2 * PI * (22.0 * t - 5.0 * t * t)))
            dry[i] += x * env * flutter * 1.4
        }
        return finish(dry, sr, feedback = 0.9, damp = 0.4, wet = 0.35)
    }

    /** Speed milestone: a quick airy whoosh, like passing something fast. */
    fun swoosh(sr: Int): FloatArray {
        val n = (sr * 1.4).toInt()
        val dry = DoubleArray(n)
        sweep(dry, sr, from = 3500.0, to = 500.0, len = 0.7, q = 1.2, amp = 0.6, seed = 51) { t ->
            // loud almost at once (~50 ms), then trails off: it should feel triggered, not arriving
            if (t < 0.05) t / 0.05 else ((0.7 - t) / 0.65).coerceIn(0.0, 1.0).pow(1.3)
        }
        // a touch more hall (0.87, wetter): the body is front-loaded now, the tail keeps it from sounding clipped
        return finish(dry, sr, feedback = 0.87, damp = 0.35, wet = 0.35)
    }

    // --- building blocks

    private fun thump(out: DoubleArray, sr: Int, f0: Double, f1: Double, glide: Double, tau: Double, amp: Double) {
        var phase = 0.0
        val len = (sr * tau * 7).toInt().coerceAtMost(out.size)
        for (i in 0 until len) {
            val t = i.toDouble() / sr
            val f = f1 + (f0 - f1) * exp(-t / glide * 3)
            phase += 2 * PI * f / sr
            val attack = (t / 0.002).coerceAtMost(1.0)
            out[i] += sin(phase) * attack * exp(-t / tau) * amp
        }
    }

    private fun noiseHit(out: DoubleArray, sr: Int, hp: Double?, lp: Double?, tau: Double, amp: Double, seed: Long) {
        var rng = seed * 0x9E3779B97F4A7C15uL.toLong() or 1
        val h = hp?.let { Biquad().apply { highpass(it, 0.7, sr) } }
        val l = lp?.let { Biquad().apply { lowpass(it, 0.7, sr) } }
        val sh = DoubleArray(2); val sl = DoubleArray(2)
        val len = (sr * tau * 8).toInt().coerceAtMost(out.size)
        for (i in 0 until len) {
            rng = xorshift(rng)
            var x = noise(rng)
            if (h != null) x = h.process(x, sh, 0)
            if (l != null) x = l.process(x, sl, 0)
            out[i] += x * exp(-(i.toDouble() / sr) / tau) * amp
        }
    }

    private fun tone(out: DoubleArray, sr: Int, f: Double, tau: Double, amp: Double) {
        val len = (sr * tau * 7).toInt().coerceAtMost(out.size)
        for (i in 0 until len) {
            val t = i.toDouble() / sr
            out[i] += sin(2 * PI * f * t) * exp(-t / tau) * amp * (t / 0.001).coerceAtMost(1.0)
        }
    }

    private fun sweep(out: DoubleArray, sr: Int, from: Double, to: Double, len: Double, q: Double, amp: Double, seed: Long, env: (Double) -> Double) {
        var rng = seed * 0x9E3779B97F4A7C15uL.toLong() or 1
        val bp = Biquad(); val st = DoubleArray(2)
        val n = (sr * len * 1.6).toInt().coerceAtMost(out.size)
        for (i in 0 until n) {
            val t = i.toDouble() / sr
            if (i % 32 == 0) bp.bandpass(from * (to / from).pow((t / len).coerceAtMost(1.0)), q, sr)
            rng = xorshift(rng)
            out[i] += bp.process(noise(rng), st, 0) * env(t) * amp
        }
    }

    /** Dry (centred) + stereo reverb, peak-normalized to 0.89. */
    private fun finish(dry: DoubleArray, sr: Int, feedback: Double, damp: Double, wet: Double): FloatArray {
        val rv = StereoReverb(sr, feedback, damp)
        val out = FloatArray(dry.size * 2)
        var peak = 1e-9
        val lr = DoubleArray(2)
        for (i in dry.indices) {
            rv.process(dry[i], lr)
            val l = dry[i] * (1 - wet * 0.5) + lr[0] * wet
            val r = dry[i] * (1 - wet * 0.5) + lr[1] * wet
            out[2 * i] = l.toFloat(); out[2 * i + 1] = r.toFloat()
            peak = max(peak, max(abs(l), abs(r)))
        }
        val k = (0.89 / peak).toFloat()
        for (i in out.indices) out[i] *= k
        // 5 ms fade-out so the buffer never ends on a click
        val fade = (sr * 0.005).toInt()
        for (j in 0 until fade) {
            val g = j.toFloat() / fade
            out[out.size - 2 - 2 * j] *= g; out[out.size - 1 - 2 * j] *= g
        }
        return out
    }

    private fun xorshift(x0: Long): Long { var x = x0; x = x xor (x shl 13); x = x xor (x ushr 7); x = x xor (x shl 17); return x }
    private fun noise(r: Long) = (r and 0xFFFF).toDouble() / 32768.0 - 1.0
}

/** Freeverb-style stereo reverb: 8 damped combs + 4 allpasses per side, right side detuned by 23 samples. */
internal class StereoReverb(sr: Int, private val feedback: Double, private val damp: Double) {
    private val scale = sr / 44100.0
    private val combTunings = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
    private val apTunings = intArrayOf(556, 441, 341, 225)
    private val combL = combTunings.map { DoubleArray((it * scale).toInt()) }
    private val combR = combTunings.map { DoubleArray(((it + 23) * scale).toInt()) }
    private val apL = apTunings.map { DoubleArray((it * scale).toInt()) }
    private val apR = apTunings.map { DoubleArray(((it + 23) * scale).toInt()) }
    private val ciL = IntArray(8); private val ciR = IntArray(8)
    private val cfL = DoubleArray(8); private val cfR = DoubleArray(8)
    private val aiL = IntArray(4); private val aiR = IntArray(4)

    fun process(x: Double, out: DoubleArray) {
        val input = x * 0.015
        out[0] = side(input, combL, ciL, cfL, apL, aiL) * 3.0
        out[1] = side(input, combR, ciR, cfR, apR, aiR) * 3.0
    }

    private fun side(input: Double, combs: List<DoubleArray>, ci: IntArray, cf: DoubleArray, aps: List<DoubleArray>, ai: IntArray): Double {
        var sum = 0.0
        for (i in combs.indices) {
            val b = combs[i]; val o = b[ci[i]]
            cf[i] = o * (1 - damp) + cf[i] * damp
            b[ci[i]] = input + cf[i] * feedback
            ci[i] = (ci[i] + 1) % b.size
            sum += o
        }
        var y = sum
        for (i in aps.indices) {
            val b = aps[i]; val bo = b[ai[i]]
            b[ai[i]] = y + bo * 0.5
            y = bo - y
            ai[i] = (ai[i] + 1) % b.size
        }
        return y
    }
}
