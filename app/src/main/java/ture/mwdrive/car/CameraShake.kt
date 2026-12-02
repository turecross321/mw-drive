package ture.mwdrive.car

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * "Trauma" camera shake for the dashboard visualizer. Pure Kotlin (no Android) so it is unit-testable.
 *
 * Events add trauma (0..1) that decays on its own; the shake amplitude is trauma², so small hits barely move
 * and big ones (launch, hard brake) really kick. The motion is smooth noise (a few incommensurate sines per
 * axis), not random per-frame jitter, so it reads as a camera being knocked rather than flicker.
 *
 * Safety: while moving the shake is capped low (about 1 % of the screen, ≤ 1°) and dies out in well under a
 * second; the big shake only plays when stopped. The renderer only shakes the visualizer, never the HUD.
 */
class CameraShake {
    var trauma = 0f
        private set
    /** Offset as a fraction of the screen's short side, and rotation in degrees. */
    var x = 0f
        private set
    var y = 0f
        private set
    var rotDeg = 0f
        private set

    private var t = 0.0
    private var calm = 0f   // 0 = stopped (full shake), 1 = moving (capped), eased

    fun add(amount: Float) { trauma = (trauma + amount).coerceIn(0f, 1f) }

    /** Keep at least [level] trauma while a condition holds (e.g. heavy braking), without stacking up. */
    fun hold(level: Float) { if (trauma < level) trauma = level }

    fun step(dt: Float, moving: Boolean, enabled: Boolean = true) {
        if (!enabled) { trauma = 0f; x = 0f; y = 0f; rotDeg = 0f; return }
        calm += ((if (moving) 1f else 0f) - calm) * (1f - exp(-dt / 0.3f))
        // decays faster while moving so it never lingers on the road
        val decay = DECAY_STOPPED + (DECAY_MOVING - DECAY_STOPPED) * calm
        trauma = (trauma - decay * dt).coerceAtLeast(0f)
        t += dt
        val amp = trauma * trauma
        val maxOff = MAX_OFFSET_STOPPED + (MAX_OFFSET_MOVING - MAX_OFFSET_STOPPED) * calm
        val maxRot = MAX_ROT_STOPPED + (MAX_ROT_MOVING - MAX_ROT_STOPPED) * calm
        x = amp * maxOff * noise(t, 0.0)
        y = amp * maxOff * noise(t, 17.3)
        rotDeg = amp * maxRot * noise(t, 41.9)
    }

    /** Smooth pseudo-noise in -1..1. */
    private fun noise(t: Double, seed: Double): Float {
        val a = sin(2 * PI * (FREQ * t + seed))
        val b = sin(2 * PI * (FREQ * 1.73 * t + seed * 2.1))
        val c = sin(2 * PI * (FREQ * 2.91 * t + seed * 3.7))
        return ((a * 0.55 + b * 0.3 + c * 0.15)).toFloat()
    }

    companion object {
        const val FREQ = 9.0                 // Hz, base shake rate
        const val DECAY_STOPPED = 1.4f       // trauma per second
        const val DECAY_MOVING = 2.6f
        const val MAX_OFFSET_STOPPED = 0.035f
        const val MAX_OFFSET_MOVING = 0.010f
        const val MAX_ROT_STOPPED = 3f
        const val MAX_ROT_MOVING = 1f

        // trauma per event
        const val LAUNCH = 0.75f
        const val BRAKE = 0.8f
        const val BRAKE_HOLD = 0.35f
        const val SHIFT = 0.45f
        const val NITRO = 0.5f
    }
}
