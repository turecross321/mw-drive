package ture.mwdrive.car

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GForceRingTest {
    @Test fun longitudinalFromSpeed() {
        val g = GForce()
        // 0 -> 100 km/h in ~10 s = 10 km/h/s ≈ 0.28 g
        var t = 0.0; var v = 0f
        repeat(60) { v += 1f; t += 0.1; g.onSpeed(v, t); g.step(0.1f, true) }
        assertTrue(abs(g.longitudinal - 10f / GForce.KMH_PER_S_PER_G) < 0.03f, "accel ${g.longitudinal}")
        // full brake 30 km/h/s ≈ 0.85 g, negative
        repeat(30) { v -= 3f; t += 0.1; g.onSpeed(v, t); g.step(0.1f, true) }
        assertTrue(g.longitudinal < -0.7f, "brake ${g.longitudinal}")
        // clamped
        repeat(20) { v -= 10f; t += 0.1; g.onSpeed(v, t); g.step(0.1f, true) }
        assertTrue(g.longitudinal >= -GForce.MAX_G)
        // no data -> back to 0
        repeat(40) { g.step(0.1f, false) }
        assertTrue(abs(g.longitudinal) < 0.01f)
    }

    @Test fun lateralLearnsForwardDirection() {
        val g = GForce()
        g.onGravity(0f, 9.81f, 0f)              // phone upright in a mount: +y is up
        // speeding up pushes along phone -z (screen facing the driver, car's forward = -z)
        var t = 0.0; var v = 0f
        repeat(60) {
            v += 1.5f; t += 0.1; g.onSpeed(v, t)
            g.onLinearAccel(0f, 0f, -4f)        // forward acceleration
            g.step(0.1f, true)
        }
        // now a pure sideways push along phone x
        repeat(20) { t += 0.1; g.onSpeed(v, t); g.onLinearAccel(4f, 0f, 0f); g.step(0.1f, true) }
        assertTrue(abs(g.lateral) > 0.3f, "lateral ${g.lateral}")
        // and nothing sideways when the push is straight ahead
        repeat(20) { t += 0.1; g.onSpeed(v, t); g.onLinearAccel(0f, 0f, -4f); g.step(0.1f, true) }
        assertTrue(abs(g.lateral) < 0.05f, "lateral ${g.lateral}")
    }

    @Test fun lateralStaysZeroUntilLearned() {
        val g = GForce()
        repeat(30) { g.onLinearAccel(5f, 0f, 0f); g.step(0.1f, true) }
        assertEquals(0f, g.lateral)
    }

    @Test fun ringIsMirroredAndCalmIsSmoother() {
        // steady music for a while, then a bass hit (+8 dB on the low bands only)
        val steady = FloatArray(40) { -20f }
        val hit = FloatArray(40) { if (it < 5) -12f else -20f }
        val full = RingBands(64)
        repeat(60) { full.update(steady, hasAudio = true, full = 1f, dt = 0.05f) }
        assertTrue(full.values[0] in 0.25f..0.4f, "rests around the middle: ${full.values[0]}")
        repeat(3) { full.update(hit, hasAudio = true, full = 1f, dt = 0.05f) }
        // mirrored: bar i and bar n-1-i match; the hit shows at the bottom (bass), not at the top
        for (i in 0 until 32) assertEquals(full.values[i], full.values[63 - i], 1e-5f)
        assertTrue(full.values[0] > 0.75f && full.values[31] < 0.4f, "bass jumps: ${full.values[0]} top ${full.values[31]}")

        val calm = RingBands(64)
        repeat(60) { calm.update(steady, hasAudio = true, full = 0f, dt = 0.05f) }
        repeat(3) { calm.update(hit, hasAudio = true, full = 0f, dt = 0.05f) }
        assertTrue(calm.values[0] < full.values[0], "calm reacts a bit softer: ${calm.values[0]} vs ${full.values[0]}")
        assertTrue(calm.values[0] > 0.55f, "...but still clearly on the beat: ${calm.values[0]}")
    }
    @Test fun ringBreathesWithoutMusic() {
        val r = RingBands(64)
        val seen = mutableSetOf<Int>()
        repeat(60) { r.update(FloatArray(0), hasAudio = false, full = 0f, dt = 0.05f); seen += (r.values[0] * 100).toInt() }
        assertTrue(r.values.all { it in 0f..0.3f })
        assertTrue(seen.size > 2, "breathing should move")
    }
}
