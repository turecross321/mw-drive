package ture.mwdrive.spotify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.audiofx.AudioEffect
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * Where Spotify's audio session id comes from:
 *  1. OPEN/CLOSE_AUDIO_EFFECT_CONTROL_SESSION broadcasts (on recent Pixels these are delivered only to
 *     com.android.musicfx, so this often stays empty — kept because other phones/ROMs do deliver them).
 *  2. The AudioService dump (`dumpsys audio`), which lists every player with uid + sessionId. Needs the
 *     DUMP permission, granted once from a PC: adb shell pm grant ture.mwdrive android.permission.DUMP
 */
object SpotifySessions {
    const val SPOTIFY = "com.spotify.music"

    @Volatile var broadcastSession: Int? = null

    fun onBroadcast(intent: Intent) {
        if (intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME) != SPOTIFY) return
        val s = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, AudioEffect.ERROR_BAD_VALUE)
        if (s <= 0) return
        when (intent.action) {
            AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> broadcastSession = s
            AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> if (broadcastSession == s) broadcastSession = null
        }
    }

    fun spotifyUid(ctx: Context): Int? = runCatching { ctx.packageManager.getPackageUid(SPOTIFY, 0) }.getOrNull()

    /** Reads `dumpsys audio` in-process (binder dump of the "audio" service), falling back to exec. Blocking. */
    fun readAudioDump(): String? {
        val viaBinder = runCatching {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, "audio") as IBinder
            val pipe = ParcelFileDescriptor.createPipe()
            pipe[1].use { w -> binder.dumpAsync(w.fileDescriptor, arrayOf()) }
            ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).bufferedReader().use { it.readText() }
        }.onFailure { Log.d("SpotifySessions", "binder dump failed: $it") }.getOrNull()
        if (viaBinder != null && "AudioPlaybackConfiguration" in viaBinder) return viaBinder
        val viaExec = runCatching {
            val p = ProcessBuilder("dumpsys", "audio").redirectErrorStream(true).start()
            p.inputStream.bufferedReader().use { it.readText() }.also { p.waitFor() }
        }.getOrNull()
        return viaExec?.takeIf { "AudioPlaybackConfiguration" in it } ?: viaBinder ?: viaExec
    }
}

/** Manifest receiver for the effect-control-session broadcasts (allowlisted implicit broadcasts). */
class SpotifySessionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = SpotifySessions.onBroadcast(intent)
}
