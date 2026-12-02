package ture.mwdrive.car

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpeedLinesTest {
    private fun run(k: Float, punch: Float = 0f) = SpeedLines().apply { repeat(120) { step(1f / 60f, k, punch) } }

    @Test fun noneWhenSlow() = assertEquals(0, run(0f).active)

    @Test fun moreAndDeeperWhenFaster() {
        val mid = run(0.4f); val top = run(1f)
        assertTrue(top.active > mid.active, "${top.active} > ${mid.active}")
        val avg = { s: SpeedLines -> (0 until s.active).map { s.reach[it] }.average() }
        assertTrue(avg(top) < avg(mid), "lines reach further in at full speed")
    }

    @Test fun launchBurstAddsLines() = assertTrue(run(0.2f, punch = 1f).active > run(0.2f).active)

    @Test fun staysInRange() {
        val s = run(1f, 1f)
        for (i in 0 until s.active) {
            assertTrue(s.alpha[i] in 0f..1f); assertTrue(s.reach[i] in 0.38f..0.97f)
            assertTrue(s.tone[i] in 0 until SpeedLines.TONES)
        }
    }
}
