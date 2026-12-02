package ture.mwdrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ture.mwdrive.obd.SignalSmoother
import kotlin.math.abs

class SignalSmootherTest {
    /** Feeds samples every [every] ms from [f], reads at 60 Hz; returns (t, shown, truth) per frame. */
    private fun run(s: SignalSmoother, every: Long, untilMs: Long, f: (Long) -> Float): List<Triple<Long, Float, Float>> {
        val out = mutableListOf<Triple<Long, Float, Float>>()
        var next = 0L
        var t = 0L
        while (t <= untilMs) {
            while (next <= t) { s.onSample(f(next), next, t); next += every }
            out += Triple(t, s.value(t), f(t))
            t += 16
        }
        return out
    }

    @Test fun rampIsSmoothNotStepped() {
        // 0 -> 100 km/h over 10 s, OBD at ~12 Hz, whole km/h only
        val frames = run(SignalSmoother(min = 0f), 83, 6000) { t -> (t / 100f).toInt().toFloat() }
        val steps = frames.zipWithNext { a, b -> b.second - a.second }.drop(30)
        // the raw signal moves in 1 km/h jumps; smoothed, no frame moves more than a fraction of that
        assertTrue("max frame step ${steps.max()}", steps.max() < 0.6f)
        assertTrue("never goes backwards much: ${steps.min()}", steps.min() > -0.2f)
        // and it keeps up: within ~1.5 km/h of the truth
        for ((t, v, truth) in frames.drop(30)) assertTrue("t=$t $v vs $truth", abs(v - truth) < 1.5f)
    }

    @Test fun stepArrivesQuicklyWithoutJumping() {
        val s = SignalSmoother(min = 0f, max = 1f, trend = 0.5f)
        val frames = run(s, 70, 1500) { t -> if (t >= 700) 1f else 0f }
        val after = frames.filter { it.first >= 700 }
        // within ~150 ms of the sample that saw the stab it's most of the way there
        assertTrue(after.first { it.first >= 850 }.second > 0.8f)
        assertTrue(frames.all { it.second in 0f..1f })
        assertEquals(1f, frames.last().second, 0.01f)
    }

    @Test fun lateSampleHoldsInsteadOfRunningAway() {
        val s = SignalSmoother()
        for (i in 0..5) s.onSample(i * 10f, i * 100L)   // +10 every 100 ms
        val soon = s.value(600)
        val muchLater = s.value(3000)
        assertEquals(60f, soon, 1f)
        assertTrue("capped extrapolation: $muchLater", muchLater < 63f)
    }
}
