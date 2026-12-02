package ture.mwdrive

import ture.mwdrive.audio.DriveBrain
import ture.mwdrive.obd.ObdClient
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogicTest {
    @Test fun parsesElmResponses() {
        assertContentEquals(intArrayOf(0x3C), ObdClient.parse("410D3C\r\r", "0D"))
        assertContentEquals(intArrayOf(0x1A, 0xF8), ObdClient.parse("SEARCHING...\r41 0C 1A F8\r", "0C"))
        assertNull(ObdClient.parse("NO DATA\r", "0D"))
        assertNull(ObdClient.parse("410C1AF8", "0D"))
    }

    @Test fun brainStates() {
        val s = FxSettings()
        val b = DriveBrain()
        assertEquals("Stopped", b.step(0.05, 0f, 0f, 3000f, s).label)
        assertTrue(b.step(0.05, 0f, 0f, 3000f, s).cutoffHz < 1000f)
        assertEquals("Cruising", b.step(0.05, 80f, 0.2f, 3000f, s).label)
        // 80 -> 70 km/h in 0.4 s = 25 km/h/s: hard brake
        b.onSample(80f, 20f, 3000f, 1000, s); b.onSample(70f, 20f, 3000f, 1400, s)
        val hit = b.step(0.05, 70f, 0f, 3000f, s)
        assertEquals("Hard brake hit", hit.label)
        assertTrue(hit.cutoffHz <= 480f && hit.wet > 0.3f)
        // and it wears off
        repeat(40) { b.step(0.05, 70f, 0f, 3000f, s) }
        assertEquals("Cruising", b.step(0.05, 70f, 0f, 3000f, s).label)
    }

    @Test fun gentleSlowdownIsNotAHit() {
        val s = FxSettings(); val b = DriveBrain()
        var t = 0L
        for (v in 100 downTo 50 step 2) { b.onSample(v.toFloat(), 20f, 3000f, t, s); t += 250 } // 8 km/h/s
        assertEquals("Cruising", b.step(0.05, 50f, 0f, 3000f, s).label)
    }

    @Test fun fullThrottleStages() {
        val s = FxSettings(throttleFilter = false); val b = DriveBrain()
        val cruise = b.step(0.05, 80f, 0.2f, 3000f, s)
        assertEquals(0f, cruise.boost)
        b.step(0.05, 80f, 1f, 3000f, s)                  // rolling, manual box: a moment to rule out a rev-match blip
        repeat(2) { b.step(0.05, 80f, 1f, 3000f, s) }
        val kick = b.step(0.05, 80f, 1f, 3000f, s)
        assertEquals("Kick-in!", kick.label)
        assertTrue(kick.cutoffHz <= 1800f && kick.whoosh == 1)
        repeat(20) { b.step(0.05, 80f, 1f, 3000f, s) }   // 1 s in, riser done
        val early = b.step(0.05, 80f, 1f, 3000f, s)
        assertEquals("Full throttle", early.label)
        assertTrue(early.cutoffHz > 15000f)
        repeat(60) { b.step(0.05, 100f, 1f, 6000f, s) } // held + high revs -> bigger
        val held = b.step(0.05, 100f, 1f, 6000f, s)
        assertTrue(held.boost > early.boost && held.bassDb > early.bassDb && held.width > 1.3f)
        // upshift: revs drop 6000 -> 4000 while on it
        b.onSample(100f, 80f, 6000f, 10_000, s); b.onSample(102f, 80f, 4000f, 10_200, s)
        val shifted = b.step(0.05, 102f, 1f, 4000f, s)
        assertTrue(shifted.label.startsWith("Full throttle"), "seamless: ${shifted.label}")
        assertEquals(1, shifted.gearEvents, "shockwave signal")
        // lift off: no new whoosh until the next kick-in
        repeat(40) { b.step(0.05, 100f, 0.1f, 2500f, s) }
        assertEquals(0f, b.step(0.05, 100f, 0.1f, 2500f, s).boost)
        assertEquals(2, (1..30).map { b.step(0.05, 100f, 1f, 3000f, s) }.last().whoosh)
    }
}
