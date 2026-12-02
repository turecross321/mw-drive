package ture.mwdrive.demo

import ture.mwdrive.CarData
import ture.mwdrive.FxSettings
import ture.mwdrive.audio.DriveBrain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DemoDriveTest {
    /** Runs the script like DriveEngine does: physics at 100 Hz, brain fed at 10 Hz. */
    @Test fun oneLoopHitsEveryEffect() {
        val s = FxSettings()
        val d = DemoDrive()
        val b = DriveBrain()
        var ts = 0L
        var maxKmh = 0f
        val labels = mutableListOf<String>()
        var gearEvents = 0
        var downshifts = 0
        var launches = 0
        var loops = 0
        var lastPhase = d.phase
        var steps = 0
        while (loops < 1 && steps < 1200) {   // 120 s cap
            repeat(10) { d.step(0.01) }
            ts += 100; steps++
            val thr = b.onSample(d.speedKmh, d.throttleRaw, d.rpm, ts, s)
            val m = b.step(0.1, d.speedKmh, thr, d.rpm, s)
            labels += m.label; gearEvents = m.gearEvents; downshifts = m.downshiftEvents; launches = m.launchEvents
            maxKmh = maxOf(maxKmh, d.speedKmh)
            if (lastPhase == DemoDrive.Phase.STOP && d.phase == DemoDrive.Phase.IDLE) loops++
            lastPhase = d.phase
        }
        val seconds = steps / 10.0
        // gear changes (visual shockwave only; the music keeps going through them)
        val shifts = gearEvents
        println("demo loop: ${seconds}s, max ${maxKmh} km/h, shifts $shifts, downshifts $downshifts, launches $launches, labels ${labels.distinct()}")

        assertEquals(1, loops, "script should complete a loop")
        assertTrue(seconds in 35.0..70.0, "loop length $seconds s")
        assertTrue(maxKmh > 100f, "max speed $maxKmh")
        assertTrue(shifts >= 2, "gear changes seen: $shifts")
        assertTrue("Shift!" !in labels, "shifts are seamless by default")
        assertTrue("Hard brake hit" in labels)
        assertTrue(downshifts >= 2, "heel-toe downshifts seen: $downshifts")
        assertTrue(launches <= 2, "blips must not kick in (launch + re-accel only): $launches")
        val firstBrake = labels.indexOf("Hard brake hit")
        assertTrue("Rev match" !in labels.subList(0, firstBrake), "upshifts are not rev-match blips")
        assertTrue("Stopped" in labels)
        assertTrue("Revving" in labels, "revs on the spot while waiting")
        assertTrue(labels.any { it.startsWith("Kick-in") })
        // the gentle final stop must not count as a hard brake: last hit happens before the STOP phase ends
        val lastHit = labels.lastIndexOf("Hard brake hit")
        assertTrue(labels.subList(lastHit, labels.size).contains("Stopped"))
    }

    @Test fun safetyStopsDemoWhenTheCarMoves() {
        assertTrue(DemoDrive.mustStop(CarData(connected = true, speedKmh = 30f)))
        assertTrue(DemoDrive.mustStop(CarData(connected = true, speedKmh = 6f)))
        assertFalse(DemoDrive.mustStop(CarData(connected = true, speedKmh = 0f)))
        assertFalse(DemoDrive.mustStop(CarData(connected = true, speedKmh = 4f)))
        assertFalse(DemoDrive.mustStop(CarData(connected = false, speedKmh = 80f)))   // stale reading, no adapter
    }
}
