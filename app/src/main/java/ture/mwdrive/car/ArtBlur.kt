package ture.mwdrive.car

/**
 * Heavy blur for the album-art background: the cover is shrunk to a tiny square first (that alone removes all
 * detail), then box-blurred a few times (three passes approximate a Gaussian), and finally drawn stretched with
 * bilinear filtering. Runs once per song, on ~64x64 pixels, so it costs nothing per frame.
 */
object ArtBlur {
    const val SIZE = 64

    /** In-place separable box blur of ARGB pixels, [passes] times with radius [r]. Edges clamp. */
    fun boxBlur(px: IntArray, w: Int, h: Int, r: Int, passes: Int = 3) {
        val tmp = IntArray(px.size)
        repeat(passes) {
            pass(px, tmp, w, h, r, horizontal = true)
            pass(tmp, px, w, h, r, horizontal = false)
        }
    }

    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val n = 2 * r + 1
        for (line in 0 until lines) {
            fun at(i: Int): Int {
                val k = i.coerceIn(0, len - 1)
                return src[if (horizontal) line * w + k else k * w + line]
            }
            var a = 0; var rr = 0; var g = 0; var b = 0
            for (i in -r..r) { val c = at(i); a += c ushr 24; rr += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255 }
            for (i in 0 until len) {
                dst[if (horizontal) line * w + i else i * w + line] = ((a / n) shl 24) or ((rr / n) shl 16) or ((g / n) shl 8) or (b / n)
                val out = at(i - r); val inn = at(i + r + 1)
                a += (inn ushr 24) - (out ushr 24)
                rr += ((inn shr 16) and 255) - ((out shr 16) and 255)
                g += ((inn shr 8) and 255) - ((out shr 8) and 255)
                b += (inn and 255) - (out and 255)
            }
        }
    }
}
