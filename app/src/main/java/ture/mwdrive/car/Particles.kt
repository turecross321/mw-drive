package ture.mwdrive.car

import java.util.Random
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Car inputs for one frame. */
data class FieldInputs(
    val throttle: Float = 0f,     // 0..1
    val speedKmh: Float = 0f,
    val rpmNorm: Float = 0f,      // 0..1 (idle .. redline-ish)
    val braking: Boolean = false, // "Hard brake hit"
    val shifting: Boolean = false,// "Shift!"
    val stopped: Boolean = false, // OBD/simulator says < 3 km/h: full music-reactive mode allowed
)

/** Audio energy 0..1 per range (only used in full mode). */
data class AudioEnergy(val bass: Float = 0f, val mid: Float = 0f, val high: Float = 0f)

/**
 * Pooled particle field in normalized coordinates (0..1 x, 0..1 y, y down). No per-frame allocation.
 *
 * Two looks, blended by [full] (fades over ~1 s):
 *  - CALM (moving): ≤120 particles, slow and smooth, driven only by the car — a throttle stream from the
 *    bottom centre and speed lines that stretch with speed. No music sync, no bursts, no flashing.
 *  - FULL (stopped): up to [capacity] particles, emission/size/velocity follow the music, bass hits make
 *    soft radial bursts, [pulse] can brighten the glow.
 */
class ParticleField(val capacity: Int = 400, seed: Long = 7L) {
    val x = FloatArray(capacity); val y = FloatArray(capacity)
    val vx = FloatArray(capacity); val vy = FloatArray(capacity)
    val life = FloatArray(capacity); val maxLife = FloatArray(capacity)
    val size = FloatArray(capacity)
    /** Each particle's own colour (hue degrees 0..360): the field is a rainbow, not one colour. */
    val hue = FloatArray(capacity)
    /** Visualizer centre (normalized); the renderer leans it with G-force. */
    var cx = CX; var cy = CY
    /** Rotating base hue from the renderer; new particles pick colours around it. */
    var baseHue = 0f
    /** Ring radius in normalized x / y units (the renderer sets these so the ring is a circle in pixels). */
    var ringRx = RING_R; var ringRy = RING_R
    val alive = BooleanArray(capacity)
    var aliveCount = 0; private set

    /** 0 = calm, 1 = full music-reactive. Smoothed. */
    var full = 0f; private set
    /** Beat glow 0..1 (always 0 in calm mode). */
    var pulse = 0f; private set
    /** Seconds since the last gear-shift shockwave started (≥ RING_LIFE = no ring). */
    var ringAge = RING_LIFE; private set
    /** Number of music bursts fired (for tests / debugging). */
    var bursts = 0; private set

    private val rng = Random(seed)
    private var emitAcc = 0f
    private var bassAvg = 0.1f
    private var beatCooldown = 0f
    private var wasShifting = false

    val maxAlive: Int get() = (CALM_MAX + (capacity - CALM_MAX) * full).toInt().coerceAtMost(capacity)

    fun step(dt: Float, input: FieldInputs, audio: AudioEnergy) {
        val d = dt.coerceIn(0f, 0.1f)
        // mode fade (~1 s)
        val target = if (input.stopped) 1f else 0f
        // linear ~1 s fade between calm and full
        full = if (target > full) min(target, full + d / FADE_S) else max(target, full - d / FADE_S)

        // shift shockwave on the rising edge
        if (input.shifting && !wasShifting) {
            ringAge = 0f
            kick(0.25f)
        }
        wasShifting = input.shifting
        ringAge = min(RING_LIFE, ringAge + d)

        // music: only counts in full mode (scaled by `full`, so it fades in/out with the mode)
        val energy = (audio.bass * 0.5f + audio.mid * 0.35f + audio.high * 0.15f) * full
        bassAvg += (audio.bass - bassAvg) * min(1f, d / 0.8f)
        beatCooldown -= d
        if (full > 0.5f && audio.bass > 0.25f && audio.bass > bassAvg * 1.35f && beatCooldown <= 0f) {
            beatCooldown = 0.28f
            burst((30 * full).toInt(), 0.18f + audio.bass * 0.35f)
            pulse = 1f
            bursts++
        }
        pulse = if (full < 0.5f) 0f else pulse * exp(-d * 5f)

        // emission
        val speedF = (input.speedKmh / 200f).coerceIn(0f, 1f)
        val rate = 18f + input.throttle * 55f + speedF * 30f + energy * 260f
        emitAcc += rate * d
        while (emitAcc >= 1f) {
            emitAcc -= 1f
            if (aliveCount >= maxAlive) { emitAcc = 0f; break }
            if (rng.nextFloat() < 0.55f + 0.4f * (1f - full)) spawnStream(input) else spawnRadial(energy)
        }

        // integrate
        val drag = if (input.braking) 3.2f else 0.35f
        val dragK = exp(-drag * d)
        val warp = 0.15f + speedF * 1.1f + input.throttle * 0.6f       // push away from centre = speed lines
        val turb = 0.02f + input.rpmNorm * 0.10f * (0.4f + 0.6f * full) // rpm makes it livelier
        var n = 0
        for (i in 0 until capacity) {
            if (!alive[i]) continue
            life[i] += d
            if (life[i] >= maxLife[i]) { alive[i] = false; continue }
            val dx = x[i] - cx; val dy = y[i] - cy
            val r = sqrt(dx * dx + dy * dy).coerceAtLeast(0.02f)
            var ax = dx / r * warp * 0.35f
            var ay = dy / r * warp * 0.35f
            // smooth turbulence: per-particle phase, no random jitter (no flicker)
            val ph = size[i] * 97f + life[i] * (1.5f + input.rpmNorm * 3f)
            ax += sin(ph) * turb; ay += cos(ph * 1.3f) * turb
            if (input.braking) { ay += 0.06f; ax *= 0.3f; ay *= 0.3f }
            vx[i] = (vx[i] + ax * d) * dragK
            vy[i] = (vy[i] + ay * d) * dragK
            x[i] += vx[i] * d; y[i] += vy[i] * d
            if (x[i] < -0.1f || x[i] > 1.1f || y[i] < -0.1f || y[i] > 1.15f) { alive[i] = false; continue }
            n++
        }
        aliveCount = n
    }

    /** Opacity 0..1 for particle i (fade in/out over its life). */
    fun alpha(i: Int): Float {
        val t = life[i] / maxLife[i]
        return min(1f, t * 6f) * (1f - t)
    }

    private fun spawnStream(input: FieldInputs) {
        val i = free() ?: return
        x[i] = 0.5f + (rng.nextFloat() - 0.5f) * 0.35f
        y[i] = 1.02f
        val up = 0.10f + input.throttle * 0.55f + (input.speedKmh / 200f).coerceIn(0f, 1f) * 0.25f
        vx[i] = (x[i] - 0.5f) * 0.4f + (rng.nextFloat() - 0.5f) * 0.03f
        vy[i] = -up * (0.7f + rng.nextFloat() * 0.6f)
        start(i, 1.8f + rng.nextFloat() * 1.6f, 0.004f + rng.nextFloat() * 0.004f)
        hue[i] = (baseHue + 200f + rng.nextFloat() * 120f) % 360f
    }

    private fun spawnRadial(energy: Float) {
        val i = free() ?: return
        // born on the spectrum ring, flying outward; colour follows its angle around the ring (rainbow wheel)
        val a = rng.nextFloat() * TWO_PI
        val r = 1f + rng.nextFloat() * 0.25f
        x[i] = cx + cos(a) * ringRx * r; y[i] = cy + sin(a) * ringRy * r
        val sp = 0.03f + energy * 0.35f * rng.nextFloat()
        vx[i] = cos(a) * sp; vy[i] = sin(a) * sp
        start(i, 1.5f + rng.nextFloat() * 2f, 0.004f + rng.nextFloat() * 0.006f + energy * 0.006f)
        hue[i] = (baseHue + a / TWO_PI * 360f) % 360f
    }

    private fun burst(count: Int, speed: Float) {
        repeat(count) {
            if (aliveCount >= maxAlive) return
            val i = free() ?: return
            val a = rng.nextFloat() * TWO_PI
            x[i] = cx + cos(a) * ringRx; y[i] = cy + sin(a) * ringRy
            val sp = speed * (0.6f + rng.nextFloat() * 0.6f)
            vx[i] = cos(a) * sp; vy[i] = sin(a) * sp
            start(i, 0.9f + rng.nextFloat() * 0.9f, 0.005f + rng.nextFloat() * 0.006f)
            hue[i] = (baseHue + a / TWO_PI * 360f) % 360f
        }
    }

    /** Outward impulse to everything alive (shift shockwave, song change). */
    fun kick(strength: Float) {
        for (i in 0 until capacity) if (alive[i]) {
            val dx = x[i] - cx; val dy = y[i] - cy
            val r = sqrt(dx * dx + dy * dy).coerceAtLeast(0.02f)
            vx[i] += dx / r * strength; vy[i] += dy / r * strength
        }
    }

    private var cursor = 0
    private fun free(): Int? {
        for (k in 0 until capacity) {
            val i = (cursor + k) % capacity
            if (!alive[i]) { cursor = i + 1; return i }
        }
        return null
    }

    private fun start(i: Int, lifeS: Float, sz: Float) {
        alive[i] = true; life[i] = 0f; maxLife[i] = lifeS; size[i] = sz
        aliveCount++
    }

    companion object {
        const val CALM_MAX = 120
        const val RING_LIFE = 0.6f
        const val FADE_S = 1.0f
        const val CX = 0.5f
        const val CY = 0.45f
        /** Spectrum ring radius in normalized units (of the shorter side, roughly). */
        const val RING_R = 0.16f
        private const val TWO_PI = (2 * Math.PI).toFloat()

        /** Bass/mid/high energy from Spectrum bands (40 log bands 30 Hz..16 kHz). */
        fun energyOf(bands: FloatArray): AudioEnergy {
            if (bands.isEmpty()) return AudioEnergy()
            val n = bands.size
            fun avg(a: Int, b: Int): Float { var s = 0f; for (i in a until b) s += bands[i]; return s / max(1, b - a) }
            return AudioEnergy(avg(0, n / 4), avg(n / 4, n * 7 / 10), avg(n * 7 / 10, n))
        }
    }
}
