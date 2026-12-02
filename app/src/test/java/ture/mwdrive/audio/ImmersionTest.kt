package ture.mwdrive.audio

import ture.mwdrive.FxSettings
import ture.mwdrive.Mix
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BeatTrackerTest {
    @Test fun locksOntoASteadyKickAndPredictsTheNext() {
        val b = BeatTracker()
        val beatMs = 500L   // 120 bpm, snapshots every 50 ms like the visualizer
        var t = 0L
        repeat(200) { i ->
            t = i * 50L * 1_000_000
            val onBeat = (i * 50L) % beatMs == 0L
            b.feed(if (onBeat) 1f else 0.1f, t)
        }
        assertEquals(120f, b.bpm, 3f)
        // last beat was at 9500 ms (i = 190); now is 9950 ms -> next beat in ~50 ms
        val next = assertNotNull(b.msToNextBeat(t))
        assertTrue(abs(next - 50f) < 15f, "next beat in $next ms")
    }

    @Test fun noBeatWithoutAKick() {
        val b = BeatTracker()
        repeat(100) { b.feed(0.2f, it * 50L * 1_000_000) }
        assertNull(b.msToNextBeat(100 * 50L * 1_000_000))
    }
}

class BumpDetectorTest {
    @Test fun aJoltWhileDrivingIsABump() {
        val d = BumpDetector()
        var t = 0.0
        repeat(200) { t += 0.02; assertNull(d.feed(if (it % 2 == 0) 0.5f else -0.5f, t, 60f), "road buzz isn't a bump") }
        t += 0.02
        assertNotNull(d.feed(7f, t, 60f))
        assertNull(d.feed(7f, t + 0.05, 60f), "one bump, not a rattle of them")
    }

    @Test fun handlingThePhoneWhileStoppedIsNot() {
        assertNull(BumpDetector().feed(9f, 1.0, 0f))
    }
}

class ImmersionBrainTest {
    private fun run(b: DriveBrain, s: FxSettings, sec: Double, speed: Float, thr: Float, rpm: Float, lat: Float = 0f): Mix {
        var m = Mix()
        repeat((sec / 0.016).toInt()) { m = b.step(0.016, speed, thr, rpm, s, lat) }
        return m
    }

    @Test fun limiterChopsOnlyAtTheLimiter() {
        val s = FxSettings(limiterRpm = 6600f)
        val b = DriveBrain()
        assertEquals(0f, run(b, s, 0.5, 80f, 1f, 5500f).stutter, "pulling hard below the limiter: no chop")
        // a full-throttle pull climbing through the top of the revs to the shift point: no chop
        val pull = DriveBrain()
        var rpm = 5800f; var m = Mix()
        while (rpm < 6600f) { m = pull.step(0.016, 80f, 1f, rpm, s); assertEquals(0f, m.stutter, "still climbing at $rpm rpm"); rpm += 2500f * 0.016f }
        assertTrue(run(b, s, 1.5, 80f, 1f, 6550f).stutter > 0f, "pinned at the limiter (held there): chop")
        assertEquals(0f, run(b, s, 0.6, 80f, 0.3f, 6550f).stutter, "off the gas: no chop")
        assertEquals(0f, run(DriveBrain(), s.copy(limiterStutter = false), 0.5, 80f, 1f, 6550f).stutter)
    }

    @Test fun liftFromHighRevsCrackles() {
        val s = FxSettings()
        val b = DriveBrain()
        run(b, s, 1.0, 80f, 0.9f, 5800f)
        val m = run(b, s, 0.3, 80f, 0f, 5500f)
        assertEquals(1, m.crackleEvents)
        assertTrue(m.crackleSize > 0.5f)
        val calm = DriveBrain()
        run(calm, s, 1.0, 50f, 0.9f, 2500f)
        assertEquals(0, run(calm, s, 0.3, 50f, 0f, 2300f).crackleEvents, "low revs: no crackle")
    }

    @Test fun cornersTiltTheMusicTheWayYouArePushed() {
        val s = FxSettings(cornerPanDb = 4f)
        assertTrue(run(DriveBrain(), s, 0.2, 60f, 0.3f, 3000f, lat = 0.5f).panDb > 3f)
        assertTrue(run(DriveBrain(), s, 0.2, 60f, 0.3f, 3000f, lat = -0.5f).panDb < -3f)
        assertEquals(0f, run(DriveBrain(), s, 0.2, 5f, 0.3f, 1000f, lat = 0.5f).panDb, "not while crawling")
        assertEquals(0f, run(DriveBrain(), s.copy(cornerPan = false), 0.2, 60f, 0.3f, 3000f, lat = 0.5f).panDb)
    }

    @Test fun turboSpoolsWithPedalAndRevsAndDropsOnLift() {
        val s = FxSettings()
        val b = DriveBrain()
        val up = run(b, s, 1.5, 80f, 1f, 5500f).spool
        assertTrue(up > 0.8f, "spooled: $up")
        assertTrue(run(b, s, 0.5, 80f, 0f, 3000f).spool < 0.1f, "lift: spool drops")
        assertEquals(0f, run(DriveBrain(), s.copy(turbo = false), 1.5, 80f, 1f, 5500f).spool)
    }

    @Test fun pressureBuildsAtFullThrottleOnly() {
        val s = FxSettings(pressureAmount = 1f)
        assertTrue(run(DriveBrain(), s, 2.0, 80f, 1f, 5000f).pressure > 0.5f)
        assertTrue(run(DriveBrain(), s, 2.0, 80f, 0.3f, 3000f).pressure < 0.05f)
    }

    @Test fun bumpGivesAShortThud() {
        val s = FxSettings()
        val b = DriveBrain()
        run(b, s, 0.5, 60f, 0.3f, 3000f)
        b.triggerBump(1f)
        val m = b.step(0.016, 60f, 0.3f, 3000f, s)
        assertEquals(1, m.bumpEvents)
        assertTrue(m.cutoffHz <= 650f, "muffled for a moment")
        assertTrue(run(b, s, 0.4, 60f, 0.3f, 3000f).cutoffHz > 5000f, "and back open")
    }
}
