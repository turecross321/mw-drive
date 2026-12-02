package ture.mwdrive.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** RBJ biquad, transposed direct form II; state is stored per channel by the caller. */
internal class Biquad {
    var b0 = 1.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0

    private fun set(nb0: Double, nb1: Double, nb2: Double, a0: Double, na1: Double, na2: Double) {
        b0 = nb0 / a0; b1 = nb1 / a0; b2 = nb2 / a0; a1 = na1 / a0; a2 = na2 / a0
    }

    fun lowpass(f: Double, q: Double, sr: Int) {
        val w = 2 * PI * f / sr; val cs = cos(w); val al = sin(w) / (2 * q)
        set((1 - cs) / 2, 1 - cs, (1 - cs) / 2, 1 + al, -2 * cs, 1 - al)
    }

    fun highpass(f: Double, q: Double, sr: Int) {
        val w = 2 * PI * f / sr; val cs = cos(w); val al = sin(w) / (2 * q)
        set((1 + cs) / 2, -(1 + cs), (1 + cs) / 2, 1 + al, -2 * cs, 1 - al)
    }

    fun bandpass(f: Double, q: Double, sr: Int) {
        val w = 2 * PI * f.coerceAtMost(sr * 0.45) / sr; val cs = cos(w); val al = sin(w) / (2 * q)
        set(al, 0.0, -al, 1 + al, -2 * cs, 1 - al)
    }

    fun peaking(f: Double, q: Double, db: Double, sr: Int) {
        val a = 10.0.pow(db / 40); val w = 2 * PI * f / sr; val cs = cos(w); val al = sin(w) / (2 * q)
        set(1 + al * a, -2 * cs, 1 - al * a, 1 + al / a, -2 * cs, 1 - al / a)
    }

    fun lowShelf(f: Double, db: Double, sr: Int) {
        val a = 10.0.pow(db / 40); val w = 2 * PI * f / sr; val cs = cos(w); val al = sin(w) / sqrt(2.0); val sa = 2 * sqrt(a) * al
        set(a * ((a + 1) - (a - 1) * cs + sa), 2 * a * ((a - 1) - (a + 1) * cs), a * ((a + 1) - (a - 1) * cs - sa),
            (a + 1) + (a - 1) * cs + sa, -2 * ((a - 1) + (a + 1) * cs), (a + 1) + (a - 1) * cs - sa)
    }

    fun highShelf(f: Double, db: Double, sr: Int) {
        val a = 10.0.pow(db / 40); val w = 2 * PI * f / sr; val cs = cos(w); val al = sin(w) / sqrt(2.0); val sa = 2 * sqrt(a) * al
        set(a * ((a + 1) + (a - 1) * cs + sa), -2 * a * ((a - 1) + (a + 1) * cs), a * ((a + 1) + (a - 1) * cs - sa),
            (a + 1) - (a - 1) * cs + sa, 2 * ((a - 1) - (a + 1) * cs), (a + 1) - (a - 1) * cs - sa)
    }

    /** |H| at frequency f (for drawing the response curve). */
    fun magnitude(f: Double, sr: Int): Double {
        val w = 2 * PI * f / sr
        val c1 = cos(w); val s1 = sin(w); val c2 = cos(2 * w); val s2 = sin(2 * w)
        val nr = b0 + b1 * c1 + b2 * c2; val ni = -(b1 * s1 + b2 * s2)
        val dr = 1 + a1 * c1 + a2 * c2; val di = -(a1 * s1 + a2 * s2)
        return sqrt((nr * nr + ni * ni) / (dr * dr + di * di))
    }

    fun process(x: Double, s: DoubleArray, i: Int): Double {
        val y = b0 * x + s[i]
        s[i] = b1 * x - a1 * y + s[i + 1]
        s[i + 1] = b2 * x - a2 * y
        return y
    }
}
