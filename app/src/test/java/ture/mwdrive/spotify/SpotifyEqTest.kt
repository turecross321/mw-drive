package ture.mwdrive.spotify

import ture.mwdrive.Mix
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpotifyEqTest {
    private val edges = SpotifyEq.bandEdges()
    private val centers = SpotifyEq.bandCenters(edges)
    private fun band(f: Double) = centers.indices.minBy { abs(centers[it] - f) }

    @Test fun bandsCoverTheAudibleRange() {
        assertEquals(SpotifyEq.BANDS, edges.size)
        assertTrue(abs(edges.last() - 20000f) < 1f)
        assertTrue(edges.toList().zipWithNext().all { (a, b) -> b > a })
    }

    @Test fun neutralChainIsFlat() {
        val g = SpotifyEq.gainsDb(ChainParams(), centers)
        assertTrue(g.all { abs(it) < 0.6f }, g.joinToString())
        assertEquals(0f, SpotifyEq.inputGainDb(ChainParams()), 0.01f)
    }

    @Test fun brakeHitIsAHeavyLowPass() {
        val g = SpotifyEq.gainsDb(ChainParams(cutoff = 480.0), centers)
        assertTrue(abs(g[band(100.0)]) < 1.5f)
        assertTrue(g[band(3000.0)] < -20f)
        assertTrue(g[band(10000.0)] < -35f)
        assertEquals(-4.4f, SpotifyEq.inputGainDb(ChainParams(gain = 0.6)), 0.1f)
    }

    @Test fun fullThrottleFilterHasResonanceAndThinBass() {
        val g = SpotifyEq.gainsDb(ChainParams(cutoff = 2300.0, q = 2.9, hpHz = 180.0), centers)
        assertTrue(g[band(2300.0)] > g[band(600.0)] + 2f, "resonant bump near the cutoff")
        assertTrue(g[band(50.0)] < -12f, "high-pass thins the low end")
        assertTrue(g[band(9000.0)] < -15f, "filtered top")
    }

    @Test fun smootherIsFastInSlowOut() {
        val s = ParamSmoother()
        s.step(Mix(cutoffHz = 480f), 0.1)
        assertTrue(s.p.cutoff < 700.0, "muffle hits within 100 ms: ${s.p.cutoff}")
        s.step(Mix(cutoffHz = 20000f, cutoffRelease = 0.45f), 0.1)
        assertTrue(s.p.cutoff < 5000.0, "opens slowly: ${s.p.cutoff}")
    }

    @Test fun findsSpotifySessionInAudioDump() {
        val dump = """
  AudioPlaybackConfiguration piid:3399 deviceIds:[] type:android.media.SoundPool u/pid:10324/20862 state:idle attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x800(FLAG_MUTE_HAPTIC)  tags= bundle=null sessionId:0 mutedState:none  FormatInfo{isSpatialized=false, channelMask=0x0, sampleRate=0}
  AudioPlaybackConfiguration piid:3591 deviceIds:[] type:android.media.AudioTrack u/pid:10515/1097 state:released attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0xA00(FLAG_DEEP_BUFFER+FLAG_MUTE_HAPTIC)  tags= bundle=null sessionId:3465 mutedState:none  FormatInfo{isSpatialized=false, channelMask=0x3, sampleRate=44100}
  AudioPlaybackConfiguration piid:3599 deviceIds:[1078] type:android.media.AudioTrack u/pid:10515/1097 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0xA00(FLAG_DEEP_BUFFER+FLAG_MUTE_HAPTIC)  tags= bundle=null sessionId:3481 mutedState:none  FormatInfo{isSpatialized=false, channelMask=0x3, sampleRate=44100}
  AudioPlaybackConfiguration piid:3535 deviceIds:[] type:android.media.SoundPool u/pid:10515/1097 state:idle attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_UNKNOWN flags=0x800(FLAG_MUTE_HAPTIC)  tags= bundle=null sessionId:0 mutedState:none  FormatInfo{isSpatialized=false, channelMask=0x0, sampleRate=0}
        """.trimIndent()
        assertEquals(3481, AudioDumpParser.findSession(dump, 10515))
        assertNull(AudioDumpParser.findSession(dump, 99999))
        assertEquals(3465, AudioDumpParser.findSession(dump.lines().filterNot { "3481" in it }.joinToString("\n"), 10515))
    }

    @Test fun revSweepIsABoostNotACut() {
        val centers = SpotifyEq.bandCenters(SpotifyEq.bandEdges())
        fun band(f: Double) = centers.indices.minByOrNull { kotlin.math.abs(kotlin.math.ln(centers[it] / f)) }!!
        val g = SpotifyEq.gainsDb(ChainParams(sweepHz = 1500.0, sweepDb = 6.0), centers)
        assertTrue(g[band(1500.0)] > 4f, "bump at the sweep")
        assertTrue(g.all { it > -0.5f }, "nothing cut")
    }
}
