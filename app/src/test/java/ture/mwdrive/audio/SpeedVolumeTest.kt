package ture.mwdrive.audio

import ture.mwdrive.FxSettings
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpeedVolumeTest {
    private val curve = listOf(0f, 1f, 2f, 3f, 4f, 5f, 6f, 8f)   // at 0/30/50/70/90/110/130/160

    @Test fun interpolatesBetweenPoints() {
        assertEquals(0f, SpeedVolume.dbAt(curve, 0f))
        assertEquals(2f, SpeedVolume.dbAt(curve, 50f))
        assertEquals(2.5f, SpeedVolume.dbAt(curve, 60f), 1e-4f)
        assertEquals(8f, SpeedVolume.dbAt(curve, 200f), "holds beyond the last point")
        assertEquals(0f, SpeedVolume.dbAt(listOf(1f, 2f), 50f), "a broken curve is flat")
    }

    @Test fun nudgeMovesTheVolumeExactlyWhereYouAre() {
        for (v in listOf(0f, 12f, 50f, 64f, 100f, 145f, 170f)) {
            val after = SpeedVolume.nudge(curve, v, 2f)
            assertEquals(SpeedVolume.dbAt(curve, v) + 2f, SpeedVolume.dbAt(after, v), 1e-3f, "at $v km/h")
        }
        // and leaves far-away speeds alone
        val after = SpeedVolume.nudge(curve, 64f, 2f)
        assertEquals(SpeedVolume.dbAt(curve, 130f), SpeedVolume.dbAt(after, 130f))
    }

    @Test fun nudgeIsClamped() {
        var c = curve
        repeat(40) { c = SpeedVolume.nudge(c, 90f, 3f) }
        assertTrue(c.all { it <= SpeedVolume.MAX_DB })
    }

    @Test fun oldSettingCarriesOver() {
        val c = SpeedVolume.fromLoudAt130(10f)
        assertEquals(0f, c.first())
        assertEquals(10f, SpeedVolume.dbAt(c, 130f), 0.05f)
        assertTrue(SpeedVolume.dbAt(c, 50f) < 4f, "town speeds stay modest, like before")
    }

    @Test fun encodeDecodeRoundTrip() {
        assertEquals(curve, SpeedVolume.decode(SpeedVolume.encode(curve)))
        assertEquals(null, SpeedVolume.decode("1,2,3"))
        assertEquals(null, SpeedVolume.decode(null))
    }

    @Test fun brainFollowsTheCurve() {
        // louder at speed than standing still by about the curve's difference (other effects aside)
        val flat = FxSettings(speedCurve = List(SpeedVolume.SPEEDS.size) { 0f }, stoppedMuffle = false, throttleBoost = false)
        val loud = flat.copy(speedCurve = List(SpeedVolume.SPEEDS.size) { 6f })
        val g0 = DriveBrain().step(0.1, 90f, 0f, 2500f, flat).gain
        val g6 = DriveBrain().step(0.1, 90f, 0f, 2500f, loud).gain
        assertTrue(abs(20 * kotlin.math.log10(g6 / g0) - 6f) < 0.1f, "6 dB louder: ${20 * kotlin.math.log10(g6 / g0)}")
    }
}
