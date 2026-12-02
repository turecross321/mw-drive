package ture.mwdrive.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CameraShakeTest {
    private fun peak(s: CameraShake, moving: Boolean, seconds: Float): Float {
        var p = 0f
        repeat((seconds / 0.016f).toInt()) { s.step(0.016f, moving); p = maxOf(p, abs(s.x), abs(s.y)) }
        return p
    }

    @Test fun idleDoesNotShake() {
        val s = CameraShake()
        assertEquals(0f, peak(s, moving = false, seconds = 1f), 0f)
    }

    @Test fun hitShakesThenSettles() {
        val s = CameraShake()
        s.add(CameraShake.BRAKE)
        assertTrue(peak(s, moving = false, seconds = 0.3f) > 0.005f)
        peak(s, moving = false, seconds = 1.5f)
        assertEquals(0f, s.trauma, 0f)
        assertEquals(0f, s.x, 0f)
    }

    @Test fun movingIsCappedAndShort() {
        val s = CameraShake()
        repeat(60) { s.step(0.016f, moving = true) }   // settle into moving mode
        s.add(1f)
        val p = peak(s, moving = true, seconds = 0.6f)
        assertTrue(p <= CameraShake.MAX_OFFSET_MOVING + 1e-4f)
        assertEquals(0f, s.trauma, 0f)                  // gone in under a second
    }

    @Test fun holdDoesNotStack() {
        val s = CameraShake()
        repeat(10) { s.hold(CameraShake.BRAKE_HOLD) }
        assertEquals(CameraShake.BRAKE_HOLD, s.trauma, 1e-6f)
    }

    @Test fun disabledIsStill() {
        val s = CameraShake()
        s.add(1f)
        s.step(0.016f, moving = false, enabled = false)
        assertEquals(0f, s.x, 0f); assertEquals(0f, s.rotDeg, 0f)
    }
}
