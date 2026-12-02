package ture.mwdrive.audio

/**
 * Follows the song's kick drum from Spotify's waveform snapshots (bass energy per snapshot, ~20 a second) and
 * predicts when the next beat lands, so an effect can wait for it. Pure; thread-safe enough for one writer
 * (the visualizer callback) and readers that only call [msToNextBeat].
 */
class BeatTracker {
    private var mean = 0f
    private var prev = 0f
    @Volatile private var lastOnsetNs = 0L
    @Volatile private var periodMs = 0f
    private val intervals = FloatArray(8)
    private var nIntervals = 0
    private var head = 0

    /** Bass energy of one snapshot (any unit, consistent) at time [tNs]. */
    fun feed(energy: Float, tNs: Long) {
        mean = if (mean == 0f) energy else mean + (energy - mean) * 0.05f
        val rising = energy > prev
        prev = energy
        val sinceMs = (tNs - lastOnsetNs) / 1e6f
        if (energy > mean * 1.45f && energy > 1e-4f && rising && (lastOnsetNs == 0L || sinceMs > 260f)) {
            if (lastOnsetNs != 0L) addInterval(fold(sinceMs))
            lastOnsetNs = tNs
        }
    }

    /** Fold an interval into the 300..1000 ms beat range (onsets can skip beats or catch off-beats). */
    private fun fold(ms: Float): Float {
        var m = ms
        while (m > 1000f) m /= 2f
        while (m < 300f) m *= 2f
        return m
    }

    private fun addInterval(ms: Float) {
        intervals[head] = ms; head = (head + 1) % intervals.size
        if (nIntervals < intervals.size) nIntervals++
        if (nIntervals >= 3) {
            val sorted = intervals.copyOf(nIntervals).sorted()
            periodMs = sorted[nIntervals / 2]
        }
    }

    /** Ms until the next predicted beat, or null when the beat isn't known (no steady kick, or it went quiet). */
    fun msToNextBeat(nowNs: Long): Float? {
        val p = periodMs
        val last = lastOnsetNs
        if (p <= 0f || last == 0L) return null
        val since = (nowNs - last) / 1e6f
        if (since > p * 4f) return null
        return p - (since % p)
    }

    val bpm: Float get() = if (periodMs > 0f) 60000f / periodMs else 0f
}
