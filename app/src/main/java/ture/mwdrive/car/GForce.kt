package ture.mwdrive.car

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * G-force estimate for the "G ball". Pure (no Android) so it is unit-testable.
 *
 * Longitudinal G: from the speed signal (OBD / test drive / demo): km/h per second / 35.3 ≈ g. Positive = speeding up.
 * Lateral G (ESTIMATE): the phone sits in an unknown orientation in its mount, so we can't just read an axis.
 * With phone sensors we get the horizontal acceleration vector (linear acceleration minus its component along
 * gravity). We learn which phone direction is "forward" by averaging that vector while the speed signal says we're
 * clearly speeding up or braking; "right" is then gravity × forward, and lateral G = horizontal · right.
 * Until forward has been learned (or with no sensors) lateral stays 0.
 */
class GForce {
    /** Smoothed, clamped to ±MAX_G. */
    var longitudinal = 0f; private set
    var lateral = 0f; private set

    private var lastSpeed = Float.NaN
    private var lastT = 0.0
    private var rawLong = 0f

    // learned forward direction in phone coordinates (unnormalised running sum)
    private val fwd = FloatArray(3)
    private var fwdWeight = 0f
    private val grav = floatArrayOf(0f, 0f, 9.81f)
    private var rawLat = 0f

    /** New speed sample (km/h) at time [tSec]. */
    fun onSpeed(speedKmh: Float, tSec: Double) {
        if (!lastSpeed.isNaN()) {
            val dt = tSec - lastT
            // closer than 20 ms (60 fps frames): keep the older reference so the difference stays meaningful
            if (dt < 0.02) return
            if (dt <= 2.0) {
                val g = ((speedKmh - lastSpeed) / dt / KMH_PER_S_PER_G).toFloat()
                rawLong = rawLong * 0.5f + g * 0.5f
            } else rawLong = 0f
        }
        lastSpeed = speedKmh; lastT = tSec
    }

    fun onGravity(x: Float, y: Float, z: Float) { grav[0] = x; grav[1] = y; grav[2] = z }

    /** Phone linear acceleration (m/s², gravity already removed). */
    fun onLinearAccel(x: Float, y: Float, z: Float) {
        val gn = norm(grav[0], grav[1], grav[2]).coerceAtLeast(0.1f)
        val ux = grav[0] / gn; val uy = grav[1] / gn; val uz = grav[2] / gn
        // horizontal part
        val along = x * ux + y * uy + z * uz
        val hx = x - along * ux; val hy = y - along * uy; val hz = z - along * uz
        // learn forward from clear longitudinal events: speeding up = pushed forward along +fwd
        if (abs(rawLong) > LEARN_G) {
            val s = if (rawLong > 0) 1f else -1f
            fwd[0] += hx * s; fwd[1] += hy * s; fwd[2] += hz * s
            fwdWeight += 1f
        }
        if (fwdWeight < LEARN_SAMPLES) { rawLat = 0f; return }
        val fn = norm(fwd[0], fwd[1], fwd[2]).coerceAtLeast(1e-3f)
        val fx = fwd[0] / fn; val fy = fwd[1] / fn; val fz = fwd[2] / fn
        // right = gravity(up-ish unit) × forward
        val rx = uy * fz - uz * fy; val ry = uz * fx - ux * fz; val rz = ux * fy - uy * fx
        rawLat = (hx * rx + hy * ry + hz * rz) / 9.81f
    }

    /** Smooth towards the raw values; call once per frame. */
    fun step(dt: Float, hasSpeed: Boolean) {
        if (!hasSpeed) rawLong = 0f
        val k = 1f - exp(-dt / SMOOTH_S)
        longitudinal += (rawLong.coerceIn(-MAX_G, MAX_G) - longitudinal) * k
        lateral += (rawLat.coerceIn(-MAX_G, MAX_G) - lateral) * k
    }

    private fun norm(x: Float, y: Float, z: Float) = sqrt(x * x + y * y + z * z)

    companion object {
        const val KMH_PER_S_PER_G = 35.3f
        const val MAX_G = 1.2f
        const val SMOOTH_S = 0.25f
        const val LEARN_G = 0.15f
        const val LEARN_SAMPLES = 40f
    }
}
