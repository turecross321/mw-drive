package ture.mwdrive.spotify

import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.EnvironmentalReverb
import android.media.audiofx.Visualizer
import android.util.Log
import ture.mwdrive.audio.FxTelemetry
import kotlin.math.abs

/**
 * DynamicsProcessing attached to another app's audio session (Spotify's): pre-EQ that reproduces our
 * filter chain's frequency response, input gain for ducking, and a limiter. Main thread only.
 */
class SpotifyEffect {
    private var dp: DynamicsProcessing? = null
    private var verb: EnvironmentalReverb? = null   // insert reverb on the same session (optional: may be refused)
    private var appliedVerb = Int.MIN_VALUE         // reverb level written, mB
    private var viz: Visualizer? = null
    var session: Int = -1; private set
    val attached get() = dp != null

    private val edges = SpotifyEq.bandEdges()
    val centers = SpotifyEq.bandCenters(edges)
    // per channel (0 = left, 1 = right): corners tilt and dull one side
    private val applied = Array(2) { FloatArray(edges.size) { Float.NaN } }
    private val appliedInput = FloatArray(2) { Float.NaN }   // what's written (includes the stutter gate)
    private val glidedInput = FloatArray(2) { Float.NaN }    // the smoothly stepped part
    private var hasMbc = false
    private var appliedPressure = Float.NaN

    /** Returns null on success, else a short reason. */
    fun attach(sessionId: Int, withVisualizer: Boolean): String? {
        release()
        return try {
            // with a 3-band compressor for the full-throttle "pressure"; some devices may refuse it -> without
            val d = runCatching { DynamicsProcessing(PRIORITY, sessionId, config(withMbc = true)) }
                .onSuccess { hasMbc = true }
                .getOrElse { Log.w(TAG, "no multiband compressor here: ${it.message}"); hasMbc = false; DynamicsProcessing(PRIORITY, sessionId, config(withMbc = false)) }
            d.enabled = true
            dp = d; session = sessionId
            applied.forEach { it.fill(Float.NaN) }; appliedInput.fill(Float.NaN); glidedInput.fill(Float.NaN); appliedPressure = Float.NaN
            attachReverb(sessionId)
            if (withVisualizer) attachVisualizer(sessionId)
            null
        } catch (e: Throwable) {
            Log.w(TAG, "attach $sessionId failed", e)
            release()
            e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
        }
    }

    private fun config(withMbc: Boolean): DynamicsProcessing.Config {
        val cfg = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
            true, edges.size, withMbc, if (withMbc) MBC_EDGES.size else 0, false, 0, true,
        ).setPreferredFrameDuration(10f).build()
        for (b in edges.indices) cfg.setPreEqBandAllChannelsTo(b, DynamicsProcessing.EqBand(true, edges[b], 0f))
        if (withMbc) for (b in MBC_EDGES.indices) cfg.setMbcBandAllChannelsTo(b, mbcBand(b, 0f))
        cfg.setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 10f, -1.5f, 0f))
        return cfg
    }

    /**
     * Full-throttle "pressure" ([p] 0..1): the lows (< 150 Hz) get squeezed hard and made up, the mids a little,
     * so the bass gets denser and pumps like a club system pushed hard. p = 0 is transparent (ratio 1).
     */
    private fun mbcBand(b: Int, p: Float): DynamicsProcessing.MbcBand {
        val (ratio, threshold, makeup) = when (b) {
            0 -> Triple(1f + 4f * p, -6f - 20f * p, 5f * p)
            1 -> Triple(1f + 1.5f * p, -6f - 10f * p, 1.5f * p)
            else -> Triple(1f, 0f, 0f)
        }
        return DynamicsProcessing.MbcBand(true, MBC_EDGES[b], 4f, 140f, ratio, threshold, 6f, -90f, 1f, 0f, makeup)
    }

    /**
     * Glides the band gains and input gain toward their targets. Each call moves a band at most
     * MAX_STEP_DB (called ~40-60x/s, so ~100 dB/s): big jumps like the launch choke become fast glides
     * instead of audible steps. Returns false if control was lost.
     */
    fun apply(gainsDb: FloatArray, inputDb: Float, p: ChainParams = ChainParams(), gateDb: Float = 0f): Boolean {
        val d = dp ?: return false
        return try {
            if (!d.hasControl()) return false
            // corners: + pan = right louder; the inside (quieter) side also loses some top end
            val pan = p.panDb.toFloat()
            val inside = if (pan > 0f) 0 else 1
            val dull = kotlin.math.abs(pan) * 0.75f
            for (ch in 0..1) {
                val a = applied[ch]
                for (b in gainsDb.indices) {
                    var target = gainsDb[b]
                    if (ch == inside && dull > 0.05f) target -= dull * ((centers[b] - 1500.0) / 4500.0).coerceIn(0.0, 1.0).toFloat()
                    val cur = a[b]
                    val next = if (cur.isNaN()) target else cur + (target - cur).coerceIn(-MAX_STEP_DB, MAX_STEP_DB)
                    if (cur.isNaN() || abs(next - cur) > 0.1f) {
                        d.setPreEqBandByChannelIndex(ch, b, DynamicsProcessing.EqBand(true, edges[b], next))
                        a[b] = next
                    }
                }
                val tIn = inputDb + (if (ch == 1) pan / 2f else -pan / 2f)
                val g = glidedInput[ch]
                glidedInput[ch] = if (g.isNaN()) tIn else g + (tIn - g).coerceIn(-MAX_STEP_DB / 2, MAX_STEP_DB / 2)
                // the stutter gate goes straight on top: it has to switch hard to sound like a limiter
                val write = glidedInput[ch] + gateDb
                if (appliedInput[ch].isNaN() || abs(write - appliedInput[ch]) > 0.05f) {
                    d.setInputGainbyChannel(ch, write); appliedInput[ch] = write
                }
            }
            applyReverb(p.reverb.toFloat())
            if (hasMbc) {
                val pr = p.pressure.toFloat()
                if (appliedPressure.isNaN() || abs(pr - appliedPressure) > 0.03f) {
                    for (b in MBC_EDGES.indices) d.setMbcBandAllChannelsTo(b, mbcBand(b, pr))
                    appliedPressure = pr
                }
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "apply failed", e); false
        }
    }

    /**
     * Android's environmental reverb as an INSERT effect on Spotify's session: the dry music passes through and the
     * reverb is added on top, so silent = level -9000 mB. A big, slightly dark hall (2.8 s) that blooms behind the
     * music on a hard pull.
     */
    private fun attachReverb(sessionId: Int) {
        runCatching { verb?.release() }; verb = null; appliedVerb = Int.MIN_VALUE
        verb = runCatching {
            EnvironmentalReverb(PRIORITY, sessionId).apply {
                roomLevel = 0; roomHFLevel = -600
                decayTime = 2800; decayHFRatio = 700
                reflectionsLevel = SILENT_MB; reflectionsDelay = 20
                reverbLevel = SILENT_MB; reverbDelay = 40
                diffusion = 1000; density = 1000
                enabled = true
            }
        }.onFailure { Log.w(TAG, "no reverb on session $sessionId: ${it.message}") }.getOrNull()
        if (verb != null) Log.i(TAG, "reverb on session $sessionId")
    }

    /** [amount] 0..1: 0 = no reverb at all; 1 = a huge tail, as loud as the music (60 %: about -4.5 dB). */
    private fun applyReverb(amount: Float) {
        val v = verb ?: return
        val mb = if (amount < 0.01f) SILENT_MB.toInt() else (-2000f + 2000f * kotlin.math.sqrt(amount.coerceIn(0f, 1f))).toInt()
        if (appliedVerb != Int.MIN_VALUE && abs(mb - appliedVerb) < 40 && !(mb == SILENT_MB.toInt() && appliedVerb != mb)) return
        runCatching {
            v.reverbLevel = mb.toShort()
            v.reflectionsLevel = (if (mb == SILENT_MB.toInt()) SILENT_MB.toInt() else mb - 400).toShort()
            appliedVerb = mb
        }.onFailure { Log.w(TAG, "reverb write failed: ${it.message}"); runCatching { v.release() }; verb = null }
    }

    fun release() {
        runCatching { verb?.enabled = false }; runCatching { verb?.release() }; verb = null; appliedVerb = Int.MIN_VALUE
        runCatching { viz?.enabled = false }; runCatching { viz?.release() }; viz = null; vizSession = -1
        runCatching { dp?.enabled = false }; runCatching { dp?.release() }; dp = null
        session = -1
    }

    /** Feeds FxTelemetry's ring with Spotify's waveform so the car visualizer's spectrum works (needs RECORD_AUDIO). */
    /** Session the visualizer is attached to (-1 = none). */
    var vizSession = -1
        private set

    /**
     * Visualizer on Spotify's own session. Android sometimes refuses it for a few seconds (error -3, e.g.
     * while a previous process's visualizer is being cleaned up), so the service calls [retryVisualizer].
     * The output mix (session 0) is not used: Spotify's audio is silent there.
     */
    private fun attachVisualizer(sessionId: Int) { tryVisualizer(sessionId) }

    /** Call periodically: re-attaches the visualizer to the current session if it isn't on it yet. */
    fun retryVisualizer() {
        if (dp != null && session > 0 && vizSession != session) tryVisualizer(session)
    }

    private fun tryVisualizer(sessionId: Int): Boolean {
        var v: Visualizer? = null
        try {
            v = Visualizer(sessionId)
            // the engine can come up already enabled (shared with another instance); capture size needs it off
            if (v.enabled) v.enabled = false
            v.captureSize = Visualizer.getCaptureSizeRange()[1].coerceAtMost(1024)
            v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(vz: Visualizer, waveform: ByteArray, samplingRate: Int) {
                    val t = FxTelemetry
                    val pos = t.writePos
                    for (i in waveform.indices) t.ring[(pos + i).toInt() and FxTelemetry.MASK] = ((waveform[i].toInt() and 0xFF) - 128) / 128f
                    t.writePos = pos + waveform.size
                    t.lastWriteNanos = System.nanoTime()
                    var peak = 0; for (b in waveform) peak = maxOf(peak, kotlin.math.abs((b.toInt() and 0xFF) - 128))
                    // kick drum: energy below ~120 Hz in this snapshot -> beat tracker
                    val srHz = samplingRate / 1000f
                    val a = if (srHz > 0f) (1f - kotlin.math.exp(-2f * Math.PI.toFloat() * 120f / srHz)) else 0.015f
                    var lp = 0f; var e = 0f
                    for (b in waveform) { val x = ((b.toInt() and 0xFF) - 128) / 128f; lp += (x - lp) * a; e += lp * lp }
                    t.beats.feed(e / waveform.size, t.lastWriteNanos)
                    if (peak > 2) t.lastSoundNanos = t.lastWriteNanos
                    if (System.nanoTime() - lastVizLog > 10_000_000_000L) { lastVizLog = System.nanoTime(); Log.d(TAG, "viz session=$sessionId peak=$peak/128") }
                }
                override fun onFftDataCapture(vz: Visualizer, fft: ByteArray, samplingRate: Int) {}
            }, Visualizer.getMaxCaptureRate(), true, false)
            v.enabled = true
            runCatching { viz?.release() }
            viz = v; vizSession = sessionId
            Log.i(TAG, "visualizer on session $sessionId")
            return true
        } catch (e: Throwable) {
            runCatching { v?.release() }   // don't leak a half-built instance: it blocks the next attempt
            Log.w(TAG, "visualizer unavailable on session $sessionId: ${e.message}")
            return false
        }
    }

    @Volatile private var lastVizLog = 0L

    private companion object {
        const val TAG = "SpotifyEffect"
        const val MAX_STEP_DB = 2.5f
        const val PRIORITY = 10000
        const val SILENT_MB: Short = -9000   // reverb level that means "off"
        val MBC_EDGES = floatArrayOf(150f, 2500f, 20000f)   // compressor bands: lows, mids, highs
    }
}
