package ture.mwdrive.car

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Colours taken from the album cover: up to 4 vivid accent colours (the cover's dominant hues, boosted so they glow)
 * and a dark background tint of the main one. Greyscale/dark covers fall back to the rainbow.
 * Pure Kotlin colour maths (no android.graphics) so it is unit-testable; colours are ARGB ints.
 */
object CoverPalette {
    class Pal(val colors: IntArray, val bg: Int)

    val RAINBOW = Pal(
        intArrayOf(rgb(255, 0, 110), rgb(255, 120, 0), rgb(255, 220, 0), rgb(0, 230, 120), rgb(0, 200, 255), rgb(120, 80, 255)),
        rgb(8, 8, 14),
    )

    private const val BUCKETS = 18   // 20° hue buckets

    /** [px]: ARGB pixels of a small (e.g. 32x32) downscale of the cover. */
    fun fromPixels(px: IntArray): Pal {
        val w = DoubleArray(BUCKETS); val hx = DoubleArray(BUCKETS); val hy = DoubleArray(BUCKETS)
        val ss = DoubleArray(BUCKETS); val vs = DoubleArray(BUCKETS)
        val hsv = FloatArray(3)
        var total = 0.0
        for (p in px) {
            rgbToHsv(p, hsv)
            val s = hsv[1]; val v = hsv[2]
            if (s < 0.25f || v < 0.18f) continue          // skip greys, blacks, near-whites
            val weight = (s * v).toDouble()
            val b = ((hsv[0] / 360f) * BUCKETS).toInt().coerceIn(0, BUCKETS - 1)
            val rad = Math.toRadians(hsv[0].toDouble())
            w[b] += weight; hx[b] += cos(rad) * weight; hy[b] += sin(rad) * weight
            ss[b] += s * weight; vs[b] += v * weight
            total += weight
        }
        if (total < px.size * 0.03) return RAINBOW       // basically a black/white/grey cover

        val order = (0 until BUCKETS).sortedByDescending { w[it] }
        val picked = mutableListOf<Int>()
        for (b in order) {
            if (w[b] < w[order[0]] * 0.08) break
            if (picked.any { circDist(it, b) <= 1 }) continue   // skip neighbours of an already picked hue
            picked += b
            if (picked.size == 4) break
        }
        val cols = picked.map { b ->
            val hue = ((Math.toDegrees(atan2(hy[b], hx[b])) + 360) % 360).toFloat()
            val s = (ss[b] / w[b] * 1.2).toFloat().coerceIn(0.55f, 1f)
            val v = (vs[b] / w[b] * 1.3).toFloat().coerceIn(0.8f, 1f)
            hue to hsvToRgb(hue, s, v)
        }.toMutableList()
        // one-colour covers: add close neighbours so the ring still has some variety
        if (cols.size == 1) {
            val (h, _) = cols[0]
            cols += (h + 28f) % 360f to hsvToRgb((h + 28f) % 360f, 0.85f, 1f)
            cols += (h + 332f) % 360f to hsvToRgb((h + 332f) % 360f, 0.85f, 0.9f)
        }
        val mainHue = cols[0].first
        return Pal(cols.map { it.second }.toIntArray(), hsvToRgb(mainHue, 0.6f, 0.11f))
    }

    private fun circDist(a: Int, b: Int): Int { val d = abs(a - b); return minOf(d, BUCKETS - d) }

    // ---------------------------------------------------------------- pure colour maths

    fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    fun rgbToHsv(c: Int, out: FloatArray) {
        val r = ((c shr 16) and 0xFF) / 255f; val g = ((c shr 8) and 0xFF) / 255f; val b = (c and 0xFF) / 255f
        val max = maxOf(r, g, b); val min = minOf(r, g, b); val d = max - min
        val h = when {
            d == 0f -> 0f
            max == r -> 60f * (((g - b) / d) % 6f)
            max == g -> 60f * ((b - r) / d + 2f)
            else -> 60f * ((r - g) / d + 4f)
        }
        out[0] = (h + 360f) % 360f; out[1] = if (max == 0f) 0f else d / max; out[2] = max
    }

    fun hsvToRgb(h: Float, s: Float, v: Float): Int {
        val c = v * s
        val hp = ((h % 360f) + 360f) % 360f / 60f
        val x = c * (1 - abs(hp % 2f - 1))
        val (r1, g1, b1) = when (hp.toInt()) {
            0 -> Triple(c, x, 0f); 1 -> Triple(x, c, 0f); 2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c); 4 -> Triple(x, 0f, c); else -> Triple(c, 0f, x)
        }
        val m = v - c
        return rgb(((r1 + m) * 255).toInt().coerceIn(0, 255), ((g1 + m) * 255).toInt().coerceIn(0, 255), ((b1 + m) * 255).toInt().coerceIn(0, 255))
    }
}
