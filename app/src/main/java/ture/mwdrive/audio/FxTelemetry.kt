package ture.mwdrive.audio

/**
 * What the audio processor is doing right now, for visualizers: the smoothed chain parameters
 * (exactly what you hear) and a ring buffer of the processed mono signal.
 * Written by the audio thread, read by renderers; plain volatile fields are good enough for display.
 */
object FxTelemetry {
    const val SIZE = 8192
    const val MASK = SIZE - 1
    val ring = FloatArray(SIZE)
    @Volatile var writePos = 0L
    @Volatile var lastWriteNanos = 0L
    /** The song's kick drum (fed from Spotify's waveform), for effects that wait for the beat. */
    val beats = BeatTracker()
    /** Last capture that actually had sound in it (not silence). */
    @Volatile var lastSoundNanos = 0L
    @Volatile var sampleRate = 44100

    @Volatile var cutoff = 20000.0
    @Volatile var q = 0.9
    @Volatile var hpHz = 20.0
    @Volatile var bassDb = 0.0
    @Volatile var presenceDb = 0.0
    @Volatile var airDb = 0.0
    @Volatile var gain = 1.0
    @Volatile var wet = 0.0
    @Volatile var width = 1.0
    @Volatile var drive = 0.0

    /** Magnitude response (dB) of the current chain at [freqs]. */
    fun responseDb(freqs: DoubleArray, out: FloatArray) {
        val sr = sampleRate
        val hp = Biquad().apply { highpass(hpHz, 0.707, sr) }
        val ls = Biquad().apply { lowShelf(110.0, bassDb, sr) }
        val pk = Biquad().apply { peaking(3200.0, 0.8, presenceDb, sr) }
        val hs = Biquad().apply { highShelf(9000.0, airDb, sr) }
        val lp = Biquad().apply { lowpass(cutoff.coerceAtMost(sr * 0.45), q, sr) }
        val qComp = 1.0 / (1.0 + 0.25 * (q - 0.9).coerceAtLeast(0.0))
        for (i in freqs.indices) {
            val f = freqs[i]
            val m = hp.magnitude(f, sr) * ls.magnitude(f, sr) * pk.magnitude(f, sr) * hs.magnitude(f, sr) *
                lp.magnitude(f, sr) * qComp * gain
            out[i] = (20 * kotlin.math.log10(m.coerceAtLeast(1e-6))).toFloat()
        }
    }
}
