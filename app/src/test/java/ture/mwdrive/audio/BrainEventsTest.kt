package ture.mwdrive.audio

import ture.mwdrive.FxSettings
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BrainEventsTest {
    private val s = FxSettings()

    @Test fun hardBrakeDetectedAt50HzWithIntegerSpeeds() {
        val b = DriveBrain()
        var v = 100.0; var ts = 0L
        var firstHitMs = -1L
        // cruise, then brake at 30 km/h per s; OBD-style integer km/h, 50 Hz samples
        repeat(50) { ts += 20; b.onSample(v.roundToInt().toFloat(), 20f, 3000f, ts, s); b.step(0.02, v.toFloat(), 0f, 3000f, s) }
        val brakeStart = ts
        while (v > 30) {
            v -= 30 * 0.02; ts += 20
            b.onSample(v.roundToInt().toFloat(), 20f, 2500f, ts, s)
            val m = b.step(0.02, v.toFloat(), 0f, 2500f, s)
            if (firstHitMs < 0 && m.label == "Hard brake hit") firstHitMs = ts - brakeStart
        }
        println("hard brake detected after $firstHitMs ms")
        assertTrue(firstHitMs in 0..200, "detected within 200 ms, was $firstHitMs")
        assertEquals(1, b.step(0.02, v.toFloat(), 0f, 2500f, s).brakeEvents)
    }

    @Test fun gentleSlowdownAt50HzIsNotAHit() {
        val b = DriveBrain()
        var v = 100.0; var ts = 0L
        while (v > 40) {
            v -= 8 * 0.02; ts += 20   // 8 km/h/s, integer speeds -> steps of 1 km/h
            b.onSample(v.roundToInt().toFloat(), 20f, 2500f, ts, s)
            assertTrue(b.step(0.02, v.toFloat(), 0f, 2500f, s).label != "Hard brake hit", "false hit at $v km/h")
        }
    }

    @Test fun eventsFireOncePerAction() {
        val b = DriveBrain()
        fun run(sec: Double, thr: Float, rpm: Float) = (1..(sec / 0.016).toInt()).map { b.step(0.016, 80f, thr, rpm, s) }.last()
        run(0.5, 0.2f, 2500f)
        val pull = run(3.0, 1f, 5500f)            // floor it and hold past MAX
        assertEquals(1, pull.launchEvents)
        assertEquals(1, pull.nitroEvents)
        assertEquals(0, pull.shiftEvents)
        run(0.3, 0f, 3000f)                        // manual lift-shift...
        val back = run(0.5, 1f, 4000f)             // ...and back on it
        assertEquals(0, back.shiftEvents, "shifts are seamless: no shift sound")
        assertEquals(1, back.gearEvents, "...but the visual shockwave still fires")
        assertEquals(1, back.launchEvents, "a shift is not a new launch")
        b.triggerHit()
        assertEquals(1, run(0.1, 1f, 4000f).brakeEvents)
    }

    @Test fun pedalStabKicksInEarly() {
        val slow = DriveBrain(); val stab = DriveBrain()
        // slow squeeze vs a stab to the same pedal position, 60 Hz
        var tSlow = -1; var tStab = -1
        for (i in 1..60) {
            val p = i / 60f
            if (tSlow < 0 && slow.step(0.016, 60f, (0.3f + 0.7f * p * 0.5f), 3000f, s).launchEvents > 0) tSlow = i
            if (tStab < 0 && stab.step(0.016, 60f, minOf(1f, 0.3f + i * 0.1f), 3000f, s).launchEvents > 0) tStab = i
        }
        println("kick-in frame: stab $tStab, slow squeeze $tSlow")
        // rolling with a manual box the kick-in waits ~150 ms (BLIP_CONFIRM_S) to rule out a rev-match blip
        assertTrue(tStab in 1..16, "stab kicks in within ~250 ms (frame $tStab)")
    }
}
