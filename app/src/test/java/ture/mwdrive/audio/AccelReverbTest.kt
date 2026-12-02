package ture.mwdrive.audio

import ture.mwdrive.FxSettings
import ture.mwdrive.demo.SimCar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The music gets reverb while the car is really accelerating, more on a hard pull, none when cruising or off. */
class AccelReverbTest {
    /** Peak and final reverb over a drive with the pedal held at [pedal] (auto gearbox), like the OBD path at 10 Hz. */
    private fun drive(pedal: Double, seconds: Double, s: FxSettings = FxSettings()): Pair<Float, Float> {
        val car = SimCar().apply { auto = true }
        val b = DriveBrain(); val cal = ThrottleCal()
        var t = 0.0; var ms = 0L; var n = 0; var peak = 0f; var last = 0f
        while (t < seconds + 2.0) {
            car.gasTarget = if (t < 2.0) 0.0 else pedal
            car.step(0.01); t += 0.01
            if (++n % 10 == 0) {
                ms += 100
                val thr = b.onSample(car.kmh.toFloat(), (12 + 76 * car.throttle).toFloat(), car.rpm.toFloat(), ms, s, cal)
                val m = b.step(0.1, car.kmh.toFloat(), thr, car.rpm.toFloat(), s)
                peak = maxOf(peak, m.reverb); last = m.reverb
            }
        }
        return peak to last
    }

    @Test fun hardPullGetsReverb() {
        val (peak, _) = drive(pedal = 1.0, seconds = 8.0)
        println("hard pull: peak reverb $peak")
        assertTrue(peak > 0.4f, "a hard pull is clearly wet")
    }

    @Test fun calmerPullGetsLess() {
        val (hard, _) = drive(pedal = 1.0, seconds = 8.0)
        val (calm, _) = drive(pedal = 0.35, seconds = 8.0)
        println("calm pull: peak reverb $calm (hard $hard)")
        assertTrue(calm < hard, "gentler acceleration = less reverb")
    }

    @Test fun standingStillIsDry() {
        val (peak, _) = drive(pedal = 0.0, seconds = 5.0)
        assertEquals(0f, peak, "no acceleration, no reverb")
    }

    @Test fun switchedOffIsDry() {
        val (peak, _) = drive(pedal = 1.0, seconds = 8.0, s = FxSettings(accelReverb = false))
        assertEquals(0f, peak)
    }
}
