package ture.mwdrive.audio

import ture.mwdrive.FxSettings
import ture.mwdrive.Mix
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Throttle blips while the clutch is in (rev matching) must not look like flooring it. */
class RevMatchTest {
    private val s = FxSettings()

    /** 60 Hz mix steps, 10 Hz OBD samples with integer km/h, like the real adapter. */
    private class Drive(val b: DriveBrain, val s: FxSettings) {
        var t = 0.0; var v = 0.0; var rpm = 800.0; var ms = 0L; var nextObd = 0L
        val labels = mutableListOf<String>()
        var last: Mix? = null
        fun run(sec: Double, accel: Double, thr: Float, rpmAt: (Drive) -> Double) {
            repeat((sec * 60).toInt()) {
                t += 1 / 60.0; ms = (t * 1000).toLong(); v = max(0.0, v + accel / 60.0); rpm = rpmAt(this)
                if (ms >= nextObd) { b.onSample(v.roundToInt().toFloat(), thr * 100f, rpm.toFloat(), ms, s); nextObd += 100 }
                last = b.step(1 / 60.0, v.toFloat(), thr, rpm.toFloat(), s).also { labels += it.label }
            }
        }
    }

    private val ratio4 = 3000.0 / 80   // rpm per km/h in 4th
    private val ratio3 = 3000.0 / 58   // ... in 3rd

    private fun cruise(d: Drive, ratio: Double) = d.run(2.0, 0.0, 0.15f) { it.v * ratio }

    /** clutch in (revs sag toward idle), blip, clutch out in 3rd, while slowing at [decel] km/h/s */
    private fun downshiftWithBlip(d: Drive, decel: Double) {
        d.run(0.35, -decel, 0f) { maxOf(900.0, it.rpm - 2500.0 / 60) }                 // clutch in, revs fall
        d.run(0.3, -decel, 0.7f) { minOf(it.v * ratio3 * 1.08, it.rpm + 9000.0 / 60) } // blip: free revving
        d.run(0.15, -decel, 0f) { it.v * ratio3 }                                      // clutch out in 3rd
        d.run(0.6, -decel, 0f) { it.v * ratio3 }
    }

    @Test fun heelToeDownshiftIsNotAKickIn() {
        val d = Drive(DriveBrain(), s); d.v = 80.0
        cruise(d, ratio4)
        d.run(0.5, -6.0, 0f) { it.v * ratio4 }   // on the brakes
        downshiftWithBlip(d, 6.0)
        val m = d.last!!
        assertEquals(0, m.launchEvents, "the blip must not kick in")
        assertEquals(0, m.shiftEvents, "no upshift dip from the blip dying away")
        assertEquals(1, m.downshiftEvents, "the downshift itself is seen once")
        assertEquals(0, m.gearEvents, "...as a downshift, not an upshift shockwave")
        assertTrue("Downshift" in d.labels)
        assertTrue(!m.clutchIn, "clutch is out again")
        assertTrue("Rev match" in d.labels, "labels: ${d.labels.distinct()}")
        assertTrue(d.labels.none { it.startsWith("Full throttle") || it == "Kick-in!" }, "labels: ${d.labels.distinct()}")
    }

    @Test fun coastingDownshiftWithBlipIsNotAKickIn() {
        val d = Drive(DriveBrain(), s); d.v = 80.0
        cruise(d, ratio4)
        downshiftWithBlip(d, 1.0)
        assertEquals(0, d.last!!.launchEvents)
        assertEquals(1, d.last!!.downshiftEvents)
    }

    /** clutch and blip almost together (the pedal goes down before OBD can see the revs come off the road speed) */
    private fun quickBlip(d: Drive, decel: Double) {
        d.run(0.05, -decel, 0f) { maxOf(900.0, it.rpm - 2500.0 / 60) }
        d.run(0.3, -decel, 0.85f) { minOf(it.v * ratio3 * 1.08, it.rpm + 9000.0 / 60) }
        d.run(0.15, -decel, 0f) { it.v * ratio3 }
        d.run(0.6, -decel, 0f) { it.v * ratio3 }
    }

    private fun sounds(m: Mix) = listOf(m.launchEvents, m.riserEvents, m.crackleEvents, m.nitroEvents, m.shiftEvents)

    @Test fun quickClutchAndBlipPlaysNoSounds() {
        for (offset in 0 until 100 step 17) {   // every phase of the 10 Hz OBD against the pedal
            val d = Drive(DriveBrain(), s); d.v = 80.0; d.nextObd = offset.toLong()
            cruise(d, ratio4)
            quickBlip(d, 1.0)
            assertEquals(listOf(0, 0, 0, 0, 0), sounds(d.last!!), "offset $offset labels: ${d.labels.distinct()}")
        }
    }

    @Test fun blipRightAfterAPullPlaysNoSounds() {
        for (offset in 0 until 100 step 17) {
            val d = Drive(DriveBrain(), s); d.v = 60.0; d.nextObd = offset.toLong()
            cruise(d, ratio4)
            d.run(2.0, 8.0, 1f) { it.v * ratio4 }     // a hard pull
            val before = sounds(d.last!!)
            d.run(0.4, -7.0, 0f) { it.v * ratio4 }    // off it, onto the brakes (not a crash stop)
            quickBlip(d, 7.0)
            assertEquals(before.take(1), sounds(d.last!!).take(1), "no new launch, offset $offset labels: ${d.labels.distinct()}")
            assertEquals(before[2], d.last!!.crackleEvents, "no crackle from the blip, offset $offset")
        }
    }

    @Test fun flooringItInGearStillKicksIn() {
        val d = Drive(DriveBrain(), s); d.v = 80.0
        cruise(d, ratio4)
        d.run(1.5, 6.0, 1f) { it.v * ratio4 }
        assertEquals(1, d.last!!.launchEvents)
        assertTrue("Rev match" !in d.labels)
    }

    @Test fun flooringItAfterTheDownshiftKicksIn() {
        val d = Drive(DriveBrain(), s); d.v = 80.0
        cruise(d, ratio4)
        downshiftWithBlip(d, 1.0)
        d.run(1.5, 8.0, 1f) { it.v * ratio3 }   // clutch out, now floor it for the overtake
        assertEquals(1, d.last!!.launchEvents, "labels: ${d.labels.distinct()}")
    }
}

class ClutchStateTest {
    @Test fun clutchShowsInWhileRevsAreOffTheRoadSpeed() {
        val b = DriveBrain(); val s = FxSettings()
        var ms = 0L; var seenIn = false
        fun feed(sec: Double, v: Float, rpm: (Double) -> Float, thr: Float): Mix? {
            var m: Mix? = null
            var t = 0.0
            while (t < sec) { t += 0.1; ms += 100; b.onSample(v, thr * 100, rpm(t).toFloat(), ms, s); m = b.step(0.1, v, thr, rpm(t), s) }
            return m
        }
        assertTrue(!feed(2.0, 70f, { _ -> 2600f }, 0.15f)!!.clutchIn, "in gear")
        val m = feed(0.6, 70f, { t: Double -> maxOf(900f, 2600f - 2000f * t.toFloat()) }, 0f)
        seenIn = m!!.clutchIn
        assertTrue(seenIn, "revs sag while speed holds: clutch in")
        assertTrue(!feed(1.0, 70f, { _ -> 2600f }, 0.15f)!!.clutchIn, "back in the same gear: clutch out")
    }
}

class RevvingStillTest {
    @Test fun revvingOnTheSpotIsShownButNotAKickIn() {
        val b = DriveBrain(); val s = FxSettings()
        var m = b.step(0.1, 0f, 0f, 850f, s)
        repeat(10) { m = b.step(0.05, 0f, 0.8f, 4500f, s) }
        assertEquals("Revving", m.label)
        assertEquals(0, m.launchEvents, "revving in neutral doesn't launch")
    }
}
