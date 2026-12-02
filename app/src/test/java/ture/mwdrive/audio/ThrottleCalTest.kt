package ture.mwdrive.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ThrottleCalTest {
    private fun ThrottleCal.feed(raw: Float, n: Int = 5, rpm: Float = 900f): Float { var x = 0f; repeat(n) { x = sample(raw, rpm) }; return x }

    @Test fun restingValveReadsZero() {
        val c = ThrottleCal()
        assertEquals(0f, c.feed(13f))
        assertEquals(0f, c.feed(14f), "idle wobbling up a percent stays in the dead zone")
        c.feed(85f, rpm = 5000f)
        assertEquals(1f, c.feed(85f, rpm = 5000f), 0.001f)
        assertEquals(0.5f, c.sample(49f, 3000f), 0.03f)
    }

    @Test fun engineOffReadingsAreIgnored() {
        val c = ThrottleCal()
        c.feed(4f, rpm = 0f)      // ignition on, engine off: valve parked somewhere odd
        c.feed(13f)
        assertEquals(13f, c.idle)
    }

    @Test fun oneGlitchDoesNotMoveTheRange() {
        val c = ThrottleCal()
        c.feed(13f)
        c.sample(2f, 900f)        // single bad low reading
        c.sample(13f, 900f)
        c.sample(99f, 3000f)      // single bad high reading
        c.sample(13f, 900f)
        assertEquals(13f, c.idle)
        assertTrue(c.wot < 50f)
    }

    @Test fun firmPressIsNotFullBeforeFlooringIt() {
        val c = ThrottleCal()
        c.feed(13f)
        c.feed(40f, rpm = 3000f)  // never floored yet
        assertTrue(c.sample(40f, 3000f) < 0.85f)
    }

    @Test fun restoredRangeIsUsedRightAway() {
        val c = ThrottleCal(idle = 15f, wot = 82f)
        assertEquals(1f, c.sample(82f, 3000f), 0.001f)
        assertEquals(0f, c.sample(15f, 900f))
        assertTrue(!c.dirty)
    }
}
