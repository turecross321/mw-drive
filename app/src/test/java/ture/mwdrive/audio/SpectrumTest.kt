package ture.mwdrive.audio

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpectrumTest {
    @Test fun sinePeaksInTheRightBand() {
        val sr = 44100
        val ring = FloatArray(8192)
        val f = 1000.0
        for (i in ring.indices) ring[i] = (0.5 * sin(2 * PI * f * i / sr)).toFloat()
        val s = Spectrum()
        repeat(5) { s.update(ring, 8192, 0, sr, true) }
        val peak = s.bands.indices.maxBy { s.bands[it] }
        // band containing 1 kHz on the 30 Hz..16 kHz log scale
        val expected = (kotlin.math.ln(f / 30.0) / kotlin.math.ln(16000.0 / 30.0) * s.bandCount).toInt()
        assertTrue(kotlin.math.abs(peak - expected) <= 1, "peak band $peak, expected ~$expected")
        assertTrue(s.bands[peak] > 0.7f)
        assertTrue(s.bands[2] < 0.3f, "low band should be quiet: ${s.bands[2]}")
    }

    @Test fun decaysWithoutAudio() {
        val s = Spectrum()
        val ring = FloatArray(8192) { if (it % 2 == 0) 0.5f else -0.5f }
        s.update(ring, 8192, 0, 44100, true)
        repeat(40) { s.update(ring, 8192, 0, 44100, false) }
        assertTrue(s.bands.all { it < 0.01f })
    }

    @Test fun fftOfImpulseIsFlat() {
        val re = DoubleArray(8); val im = DoubleArray(8); re[0] = 1.0
        Spectrum.fft(re, im)
        re.forEach { assertEquals(1.0, it, 1e-9) }
    }
}
