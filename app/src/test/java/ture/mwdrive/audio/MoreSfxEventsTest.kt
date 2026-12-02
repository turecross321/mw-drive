package ture.mwdrive.audio

import ture.mwdrive.FxSettings
import ture.mwdrive.Mix
import kotlin.test.Test
import kotlin.test.assertEquals

class MoreSfxEventsTest {
    private val s = FxSettings(manualGearbox = false)

    private fun run(b: DriveBrain, sec: Double, speed: Float, thr: Float, rpm: Float = 4000f): Mix {
        var m = Mix()
        repeat((sec / 0.02).toInt()) { m = b.step(0.02, speed, thr, rpm, s) }
        return m
    }

    @Test fun riserStartsDuringAPullAndStopsOnLift() {
        val b = DriveBrain()
        run(b, 1.0, 60f, 0.1f)
        assertEquals(0, run(b, 0.2, 60f, 1f).riserEvents, "not yet: the launch boom comes first")
        val pull = run(b, 0.5, 70f, 1f)
        assertEquals(1, pull.riserEvents)
        assertEquals(0, pull.riserStopEvents)
        val lifted = run(b, 0.3, 75f, 0.05f)
        assertEquals(1, lifted.riserStopEvents)
        assertEquals(1, lifted.riserEvents, "no new riser while off the gas")
    }

    @Test fun blowOffWhenLiftingAfterAHardPull() {
        val b = DriveBrain()
        run(b, 1.0, 60f, 0.1f)
        assertEquals(0, run(b, 1.5, 70f, 1f).blowoffEvents)
        assertEquals(1, run(b, 0.3, 80f, 0.05f).blowoffEvents)
        // a gentle lift from light throttle doesn't blow off
        val calm = DriveBrain()
        run(calm, 2.0, 60f, 0.4f)
        assertEquals(0, run(calm, 0.3, 60f, 0.05f).blowoffEvents)
    }

    @Test fun swooshAtSpeedMilestonesOnlyWhenAccelerating() {
        val b = DriveBrain()
        var m = Mix()
        var v = 40f
        while (v < 110f) { m = b.step(0.05, v, 0.9f, 5000f, s); v += 1f }
        assertEquals(2, m.speedEvents, "50 and 100 km/h")
        // coasting down through 100 again: nothing
        while (v > 90f) { m = b.step(0.05, v, 0f, 2500f, s); v -= 1f }
        assertEquals(2, m.speedEvents)
    }
}
