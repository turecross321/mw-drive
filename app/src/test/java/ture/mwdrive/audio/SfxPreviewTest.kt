package ture.mwdrive.audio

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertTrue

/** Writes every impact sound (both styles) to app/build/sfx-preview/ as WAV, to listen to at a desk. */
class SfxPreviewTest {
    @Test fun writePreviews() {
        val sr = 48000
        val dir = File("build/sfx-preview").apply { mkdirs() }
        for (style in SfxSynth.Style.entries) {
            for (s in SfxSynth.Sound.entries) wav(File(dir, "${style.name.lowercase()}-${s.name.lowercase()}.wav"), SfxSynth.render(s, sr, style), sr)
            // the turbo loop, swept up and down like a pull, as a 3 s clip
            val loop = SfxSynth.turboLoop(sr, style)
            val n = sr * 3
            val out = FloatArray(n * 2)
            var pos = 0.0
            for (i in 0 until n) {
                val t = i.toDouble() / n
                val spool = if (t < 0.7) t / 0.7 else 1 - (t - 0.7) / 0.3 * 0.9
                pos = (pos + 0.55 + 1.1 * spool) % (loop.size / 2)
                val v = loop[2 * pos.toInt()] * (spool * spool).toFloat() * 0.8f
                out[2 * i] = v; out[2 * i + 1] = loop[2 * pos.toInt() + 1] * (spool * spool).toFloat() * 0.8f
            }
            wav(File(dir, "${style.name.lowercase()}-turbo.wav"), out, sr)
        }
        println("previews in ${dir.absolutePath}")
        assertTrue(dir.listFiles()!!.size >= 20)
    }

    private fun wav(f: File, pcm: FloatArray, sr: Int) {
        val data = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (x in pcm) data.putShort((x.coerceIn(-1f, 1f) * 32767).toInt().toShort())
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size * 2).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(sr).putInt(sr * 4).putShort(4).putShort(16)
        h.put("data".toByteArray()).putInt(pcm.size * 2)
        f.writeBytes(h.array() + data.array())
    }
}
