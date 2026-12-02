package ture.mwdrive.car

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ArtBlurTest {
    private fun rgb(r: Int, g: Int, b: Int) = (255 shl 24) or (r shl 16) or (g shl 8) or b

    @Test fun flatColourStaysFlat() {
        val px = IntArray(16 * 16) { rgb(200, 40, 10) }
        ArtBlur.boxBlur(px, 16, 16, 3)
        assertTrue(px.all { it == rgb(200, 40, 10) })
    }

    @Test fun hardEdgeBecomesAGradient() {
        val w = 32; val h = 4
        val px = IntArray(w * h) { if (it % w < w / 2) rgb(0, 0, 0) else rgb(255, 255, 255) }
        ArtBlur.boxBlur(px, w, h, 3)
        val row = (0 until w).map { (px[it] shr 16) and 255 }
        assertEquals(0, row.first()); assertEquals(255, row.last())
        assertTrue(row.zipWithNext().all { (a, b) -> b >= a }, "monotonic ramp: $row")
        assertTrue(row.count { it in 20..235 } >= 8, "a soft edge, not a step: $row")
    }
}
