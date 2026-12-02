package ture.mwdrive.spotify

import android.content.ComponentName
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import ture.mwdrive.DriveState
import ture.mwdrive.NowPlaying
import ture.mwdrive.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Notification access is what lets an app see other apps' media sessions. We only use it to find
 * Spotify's MediaController: track info -> DriveState.nowPlaying, DriveState.transport -> Spotify.
 * Notifications themselves are ignored.
 */
class SpotifyListener : NotificationListenerService() {
    private var scope: CoroutineScope? = null
    private var controller: MediaController? = null
    private val main = Handler(Looper.getMainLooper())
    private val component by lazy { ComponentName(this, SpotifyListener::class.java) }
    private val msm by lazy { getSystemService(MediaSessionManager::class.java) }

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { pick(it) }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish()
        override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
        override fun onSessionDestroyed() { controller = null; publish() }
    }

    override fun onListenerConnected() {
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope = sc
        runCatching {
            msm.addOnActiveSessionsChangedListener(sessionsChanged, component, main)
            pick(msm.getActiveSessions(component))
        }
        sc.launch {
            DriveState.transport.collect { t ->
                val c = controller ?: return@collect
                when (t) {
                    Transport.PLAY_PAUSE ->
                        if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause() else c.transportControls.play()
                    Transport.NEXT -> c.transportControls.skipToNext()
                    Transport.PREVIOUS -> c.transportControls.skipToPrevious()
                }
            }
        }
    }

    override fun onListenerDisconnected() {
        runCatching { msm.removeOnActiveSessionsChangedListener(sessionsChanged) }
        controller?.unregisterCallback(callback); controller = null
        scope?.cancel(); scope = null
    }

    private fun pick(list: List<MediaController>?) {
        val c = list?.firstOrNull { it.packageName == SpotifySessions.SPOTIFY }
        if (c?.sessionToken == controller?.sessionToken) return
        controller?.unregisterCallback(callback)
        controller = c
        c?.registerCallback(callback, main)
        publish()
    }

    private var artTitle: String? = null
    private var artFrom: Bitmap? = null   // the session's bitmap our [art] was made from
    private var art: Bitmap? = null

    private fun publish() {
        val c = controller
        val md = c?.metadata
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
        if (title != artTitle) { artTitle = title; artFrom = null; art = null }
        // Spotify often sends a placeholder (a grey disc) first and the real cover a moment later for the SAME
        // song: always take the newest picture, not just the first one per title. No picture in an update keeps
        // the one we have.
        val src = md?.let { rawCover(it) }
        if (src != null && src !== artFrom) { artFrom = src; art = scaled(src) ?: art }
        DriveState.nowPlaying.value = NowPlaying(
            title = title ?: if (c == null) "Open Spotify and play something" else "Spotify",
            artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "",
            playing = c?.playbackState?.state == PlaybackState.STATE_PLAYING,
            app = "Spotify",
            art = art,
        )
    }

    private fun rawCover(md: MediaMetadata): Bitmap? =
        md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)

    /** Our own copy, at most [MAX_ART] px (the session's bitmap isn't ours to keep). */
    private fun scaled(b: Bitmap): Bitmap? = runCatching {
        if (b.isRecycled) return null
        val big = maxOf(b.width, b.height)
        if (big <= MAX_ART) return b.copy(if (b.config == Bitmap.Config.HARDWARE) Bitmap.Config.ARGB_8888 else (b.config ?: Bitmap.Config.ARGB_8888), false)
        val k = MAX_ART.toFloat() / big
        Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true)
    }.getOrNull()

    private companion object { const val MAX_ART = 512 }
}
