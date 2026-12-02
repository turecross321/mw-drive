package ture.mwdrive.car

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CoverPaletteTest {
    private val hsv = FloatArray(3)
    private fun hueOf(c: Int): Float { CoverPalette.rgbToHsv(c, hsv); return hsv[0] }
    private fun circ(a: Float, b: Float) = minOf(kotlin.math.abs(a - b), 360f - kotlin.math.abs(a - b))

    @Test fun greyscaleCoverFallsBackToRainbow() {
        val px = IntArray(1024) { i -> val v = (i % 256); CoverPalette.rgb(v, v, v) }
        assertSame(CoverPalette.RAINBOW, CoverPalette.fromPixels(px))
    }

    @Test fun picksDominantHuesInOrder() {
        // 70% blue, 30% red, rest black
        val blue = CoverPalette.rgb(20, 60, 230); val red = CoverPalette.rgb(220, 30, 40)
        val px = IntArray(1000) { i -> when { i < 600 -> blue; i < 860 -> red; else -> 0xFF000000.toInt() } }
        val pal = CoverPalette.fromPixels(px)
        assertTrue(pal.colors.size >= 2)
        assertTrue(circ(hueOf(pal.colors[0]), hueOf(blue)) < 15f, "main colour should be the blue")
        assertTrue(pal.colors.any { circ(hueOf(it), hueOf(red)) < 15f }, "red should be in the palette")
        // background: dark tint of the main hue
        CoverPalette.rgbToHsv(pal.bg, hsv)
        assertTrue(hsv[2] < 0.2f && circ(hsv[0], hueOf(blue)) < 15f)
    }

    @Test fun singleColourCoverGetsNeighbours() {
        val px = IntArray(500) { CoverPalette.rgb(240, 180, 20) }
        assertEquals(3, CoverPalette.fromPixels(px).colors.size)
    }

    @Test fun hsvRoundTrip() {
        for (c in listOf(CoverPalette.rgb(255, 0, 0), CoverPalette.rgb(0, 200, 100), CoverPalette.rgb(30, 60, 220))) {
            CoverPalette.rgbToHsv(c, hsv)
            val back = CoverPalette.hsvToRgb(hsv[0], hsv[1], hsv[2])
            for (sh in listOf(16, 8, 0)) assertTrue(kotlin.math.abs(((c shr sh) and 0xFF) - ((back shr sh) and 0xFF)) <= 2)
        }
    }
}
