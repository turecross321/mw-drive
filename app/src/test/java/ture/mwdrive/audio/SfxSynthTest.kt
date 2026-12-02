package ture.mwdrive.audio

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertTrue

class SfxSynthTest {
    private val sr = 48000

    private fun rms(pcm: FloatArray, fromSec: Double, toSec: Double): Double {
        val a = (fromSec * sr).toInt() * 2; val b = ((toSec * sr).toInt() * 2).coerceAtMost(pcm.size)
        var e = 0.0
        for (i in a until b) e += pcm[i] * pcm[i]
        return sqrt(e / (b - a).coerceAtLeast(1))
    }

    @Test fun everySoundIsLoudBoundedAndHasAReverbTail() {
        for (style in SfxSynth.Style.entries) for (s in SfxSynth.Sound.entries) {
            val pcm = SfxSynth.render(s, sr, style)
            assertTrue(pcm.none { it.isNaN() || abs(it) > 1f }, "$s bounded")
            val peak = pcm.maxOf { abs(it) }
            assertTrue(peak > 0.5f, "$s not silent (peak $peak)")
            val head = rms(pcm, 0.0, 0.3)
            val tail = rms(pcm, 1.0, 1.4)
            println("$style $s: ${pcm.size / 2 / sr.toDouble()} s, head rms $head, tail rms $tail")
            // the bump thud is dry on purpose (a knock you feel; a ringing tail on every pothole would grate)
            if (s != SfxSynth.Sound.THUD) assertTrue(tail > 1e-3, "$s has a reverb tail at 1.0–1.4 s")
            assertTrue(tail < head || s == SfxSynth.Sound.NITRO || s == SfxSynth.Sound.RISER, "$s decays (swells excepted)")
        }
    }

    @Test fun turboLoopsWithoutASeam() {
        for (style in SfxSynth.Style.entries) {
            val pcm = SfxSynth.turboLoop(sr, style)
            // the wrap-around step (last sample -> first) should look like any other step inside the loop
            var maxStep = 0f
            for (i in 2 until pcm.size step 2) maxStep = maxOf(maxStep, abs(pcm[i] - pcm[i - 2]))
            val jump = abs(pcm[0] - pcm[pcm.size - 2])
            assertTrue(jump <= maxStep * 1.05f, "$style turbo loop seam ($jump) is no bigger than its steps ($maxStep)")
        }
    }

    @Test fun sciFiFlyByMovesLeftToRight() {
        val pcm = SfxSynth.render(SfxSynth.Sound.SWOOSH, sr, SfxSynth.Style.SCIFI)
        fun side(a: Double, b: Double): Double { var l = 0.0; var r = 0.0
            for (i in (a * sr).toInt() until (b * sr).toInt()) { l += abs(pcm[2 * i]); r += abs(pcm[2 * i + 1]) }
            return r - l }
        assertTrue(side(0.05, 0.25) < 0, "starts on the left")
        assertTrue(side(0.55, 0.75) > 0, "ends on the right")
    }

    @Test fun stereoReverbIsWide() {
        val pcm = SfxSynth.render(SfxSynth.Sound.SHIFT, sr)
        var diff = 0.0
        for (i in (sr * 0.5).toInt() until sr) diff += abs(pcm[2 * i] - pcm[2 * i + 1])
        assertTrue(diff > 1.0, "left and right tails differ")
    }
}
