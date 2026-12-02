package ture.mwdrive.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import ture.mwdrive.audio.SfxSynth.Sound

/**
 * Plays the impact sounds on top of whatever music is playing (they can't be mixed into Spotify's stream).
 * One pre-loaded static AudioTrack per sound at the device's native rate in low-latency mode, so a
 * trigger starts in a few ms. No audio focus is requested, so Spotify isn't ducked or paused.
 * Construct off the main thread (rendering takes ~100 ms).
 */
class SfxPlayer(ctx: Context, val style: SfxSynth.Style = SfxSynth.Style.SCIFI) {
    private val sr = (ctx.getSystemService(AudioManager::class.java)
        ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull()) ?: 48000
    private val tracks: Map<Sound, AudioTrack> = Sound.entries.mapNotNull { s ->
        runCatching { s to build(SfxSynth.render(s, sr, style)) }
            .onFailure { Log.w(TAG, "sfx $s unavailable", it) }.getOrNull()
    }.toMap()
    private val lastPlay = HashMap<Sound, Long>()

    /** Plays [s] at [volume] 0..1 unless it played within its cooldown. Safe from any thread. */
    @Synchronized
    fun play(s: Sound, volume: Float) {
        val t = tracks[s] ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - (lastPlay[s] ?: 0L) < cooldownMs(s)) return
        lastPlay[s] = now
        runCatching {
            if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.stop()
            t.reloadStaticData()
            t.setVolume(volume.coerceIn(0f, 1f)); volumes[s] = volume.coerceIn(0f, 1f)
            t.play()
        }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val volumes = HashMap<Sound, Float>()

    /** Fades [s] out over ~[ms] ms and stops it (no click). */
    fun fadeOut(s: Sound, ms: Long = 180) {
        val t = tracks[s] ?: return
        val start = synchronized(this) { volumes[s] ?: 1f }
        val steps = 9
        for (k in 1..steps) main.postDelayed({
            runCatching {
                if (k == steps) t.pause() else t.setVolume(start * (1f - k.toFloat() / steps))
            }
        }, ms * k / steps)
    }

    // --- turbo: one looping whistle; its pitch follows the spool through the playback rate
    private val turbo: AudioTrack? = runCatching {
        val pcm = SfxSynth.turboLoop(sr, style)
        // not low-latency: a fast track may refuse playback-rate changes, and a whistle doesn't need it
        build(pcm, lowLatency = false).also { it.setLoopPoints(0, pcm.size / 2, -1) }
    }.onFailure { Log.w(TAG, "turbo unavailable", it) }.getOrNull()
    private var turboOn = false

    /** [spool] 0..1, [volume] 0..1. Call often (~30-60 Hz); stops itself at zero. */
    @Synchronized
    fun turbo(spool: Float, volume: Float) {
        val t = turbo ?: return
        runCatching {
            val v = (volume * spool * spool).coerceIn(0f, 1f)
            if (v < 0.003f) { if (turboOn) { t.pause(); turboOn = false }; return }
            t.playbackRate = (sr * (0.55f + 1.1f * spool)).toInt()
            t.setVolume(v)
            if (!turboOn) { t.play(); turboOn = true }
        }
    }

    @Synchronized
    fun release() { tracks.values.forEach { runCatching { it.release() } }; runCatching { turbo?.release() } }

    private fun build(pcm: FloatArray, lowLatency: Boolean = true): AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
        )
        .setAudioFormat(
            AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sr)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build(),
        )
        .setTransferMode(AudioTrack.MODE_STATIC)
        .setPerformanceMode(if (lowLatency) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE)
        .setBufferSizeInBytes(pcm.size * 4)
        .build().also { it.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING) }

    companion object {
        private const val TAG = "SfxPlayer"
        fun cooldownMs(s: Sound): Long = when (s) {
            Sound.SHIFT -> 300
            Sound.LAUNCH -> 1200
            Sound.BRAKE -> 2000
            Sound.NITRO -> 5000
            Sound.RISER -> 800
            Sound.BLOWOFF -> 900
            Sound.SWOOSH -> 1500
            Sound.CRACKLE -> 700
            Sound.THUD -> 350
        }
    }
}
