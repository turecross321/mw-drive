package ture.mwdrive.audio

import ture.mwdrive.FxSettings
import ture.mwdrive.Mix
import ture.mwdrive.demo.SimCar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Pulling away calmly must not boom on every gear; a real floor-it still does. */
class CalmPullAwayTest {
    private val s = FxSettings(shiftPunch = true)   // shift sounds on, to check they're gated too

    /** Drives the 206 through the brain like the OBD path: absolute throttle 12..88 %, 10 Hz, fresh calibration. */
    private fun drive(pedal: Double, shiftAt: Double, liftS: Double, seconds: Double): Mix {
        val car = SimCar().apply { auto = false }
        val b = DriveBrain(); val cal = ThrottleCal()
        var t = 0.0; var ms = 0L; var lift = -1.0; var m = Mix(); var n = 0
        while (t < seconds + IDLE_S) {
            if (t < IDLE_S) car.gasTarget = 0.0   // engine idling first, like any real start (calibration sees idle)
            else if (lift >= 0) {
                lift += 0.01
                car.gasTarget = 0.0; car.clutchIn = lift > 0.1 && lift < liftS - 0.1
                if (lift > 0.2 && car.clutchIn) car.selectGear(car.gear + 1)
                if (lift >= liftS) { lift = -1.0; car.clutchIn = false }
            } else {
                car.gasTarget = pedal
                if (car.rpm > shiftAt && car.gear < SimCar.GEARS) lift = 0.0
            }
            car.step(0.01); t += 0.01
            if (++n % 10 == 0) {
                ms += 100
                val raw = (12 + 76 * car.throttle).toFloat()
                val thr = b.onSample(car.kmh.toFloat(), raw, car.rpm.toFloat(), ms, s, cal)
                m = b.step(0.1, car.kmh.toFloat(), thr, car.rpm.toFloat(), s)
            }
        }
        return m
    }

    @Test fun calmPullAwayIsQuiet() {
        val m = drive(pedal = 0.4, shiftAt = 2800.0, liftS = 0.8, seconds = 25.0)
        println("calm: launches ${m.launchEvents}, shift sounds ${m.shiftEvents}, gears ${m.gearEvents}")
        assertEquals(0, m.launchEvents, "no kick-in boom on a calm pull-away")
        assertEquals(0, m.shiftEvents, "no shift sounds on a calm pull-away")
    }

    @Test fun flooringItStillKicksIn() {
        val m = drive(pedal = 1.0, shiftAt = 6200.0, liftS = 0.4, seconds = 12.0)
        println("floored: launches ${m.launchEvents}, shift sounds ${m.shiftEvents}, gears ${m.gearEvents}")
        assertTrue(m.launchEvents >= 1, "a real launch booms")
        assertTrue(m.launchEvents <= 2, "...but not on every gear")
    }

    private companion object { const val IDLE_S = 2.0 }
}
