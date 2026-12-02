package ture.mwdrive

import ture.mwdrive.demo.SimCar
import kotlin.test.Test
import kotlin.test.assertTrue

class SimCarTest {
    @Test fun topSpeedLikeA206GTi() {
        val car = SimCar(); car.gasTarget = 1.0
        repeat(150 * 60) { car.step(1 / 60.0) }   // 2.5 minutes flat out
        println("top speed ${car.kmh} km/h in gear ${car.gear} at ${car.rpm} rpm")
        assertTrue(car.kmh in 195.0..222.0, "published top speed is 210 km/h, sim reached ${car.kmh}")
        assertTrue(car.gear == SimCar.GEARS)
    }

    @Test fun acceleratesShiftsAndBrakes() {
        val car = SimCar()
        car.gasTarget = 1.0
        var t = 0.0
        var to100 = -1.0
        var biggestRpmDrop = 0.0
        var prevRpm = car.rpm
        // sample at 10 Hz like the published signal
        while (t < 20) {
            repeat(6) { car.step(1 / 60.0) }; t += 0.1
            biggestRpmDrop = maxOf(biggestRpmDrop, prevRpm - car.rpm); prevRpm = car.rpm
            if (to100 < 0 && car.kmh >= 100) to100 = t
        }
        println("0-100: $to100 s, top after 20 s: ${car.kmh} km/h, gear ${car.gear}, biggest rpm drop ${biggestRpmDrop}")
        assertTrue(to100 in 7.3..9.5, "206 GTi 2.0: published 0-100 is 8.3-8.4 s, sim did $to100")
        assertTrue(car.gear >= 4)
        assertTrue(biggestRpmDrop > 600, "upshift should drop revs enough to trigger the shift punch")

        car.gasTarget = 0.0; car.brakeTarget = 1.0
        val before = car.kmh
        repeat(6) { car.step(1 / 60.0) }; repeat(6) { car.step(1 / 60.0) }
        val decel = (before - car.kmh) / 0.2
        println("full brake: $decel km/h per s")
        assertTrue(decel > 20, "full braking should exceed the hard-brake threshold")
    }
}

class ThrottleFilterTest {
    @Test fun filterRidesTheRevs() {
        val s = ture.mwdrive.FxSettings()
        val b = ture.mwdrive.audio.DriveBrain()
        repeat(40) { b.step(0.05, 80f, 1f, 2500f, s) }       // past kick-in, low revs
        val low = b.step(0.05, 80f, 1f, 2500f, s)
        repeat(10) { b.step(0.05, 90f, 1f, 6000f, s) }
        val high = b.step(0.05, 90f, 1f, 6000f, s)
        println("low revs sweep ${low.sweepHz} Hz +${low.sweepDb} dB, high revs ${high.sweepHz} Hz; cutoff ${low.cutoffHz} hp ${low.highpassHz} bass ${low.bassDb} gain ${low.gain}")
        // the sweep climbs with the revs and is ADDED: nothing is filtered away at full throttle
        assertTrue(high.sweepHz > low.sweepHz * 2 && low.sweepDb > 3f)
        assertTrue(low.cutoffHz > 19000f && low.highpassHz <= 20f && low.bassDb > 3f && low.gain > 1f)
        val off = ture.mwdrive.audio.DriveBrain().step(0.05, 90f, 1f, 2500f, s.copy(throttleFilter = false))
        assertTrue(off.sweepDb == 0f)
    }
}

class BrakeHoldTest {
    @Test fun holdsWhileBrakingHard() {
        val s = ture.mwdrive.FxSettings()
        val b = ture.mwdrive.audio.DriveBrain()
        // full braking from 120 km/h at ~30 km/h/s, 10 Hz samples: takes ~4 s to stop
        var v = 120f; var ts = 0L
        val labels = mutableListOf<String>()
        while (v > 0f) {
            v = maxOf(0f, v - 3f); ts += 100
            b.onSample(v, 0f, 2000f, ts, s)
            labels += b.step(0.1, v, 0f, 2000f, s).label
        }
        val held = labels.drop(2).takeWhile { it == "Hard brake hit" }.size
        println("brake labels: ${labels.joinToString()}")
        assertTrue(held >= 30, "should hold for the whole ~4 s stop, held $held steps")
        // ease off to gentle braking: tail then release
        repeat(10) { ts += 100; b.onSample(0f, 0f, 900f, ts, s); b.step(0.1, 0f, 0f, 900f, s) }
        assertTrue(b.step(0.1, 0f, 0f, 900f, s).label != "Hard brake hit")
    }
}

class ManualShiftTest {
    @Test fun liftShiftKeepsTheRun() {
        val s = ture.mwdrive.FxSettings(manualGearbox = true)
        val b = ture.mwdrive.audio.DriveBrain()
        fun run(sec: Double, thr: Float, rpm: Float) = (1..(sec / 0.05).toInt()).map { b.step(0.05, 80f, thr, rpm, s) }.last()
        val pull = run(1.5, 1f, 5500f)
        assertTrue(pull.whoosh == 1 && pull.boost > 0.5f)
        val lifted = run(0.4, 0f, 3000f)                     // clutch in
        assertTrue(lifted.label.startsWith("Full throttle") && lifted.boost >= pull.boost - 0.02f,
            "seamless: boost held through the lift: ${lifted.boost} vs ${pull.boost}, label ${lifted.label}")
        val back = run(0.6, 1f, 3800f)                       // next gear, floored again
        assertTrue(back.whoosh == 1, "no new kick-in after a shift")
        assertTrue(back.label.startsWith("Full throttle"))
        run(2.0, 0f, 2000f)                                  // really let off
        val again = run(1.0, 1f, 3000f)
        assertTrue(again.whoosh == 2, "a fresh run gets a fresh kick-in")
    }
}
