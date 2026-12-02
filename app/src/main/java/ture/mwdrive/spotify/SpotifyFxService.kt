package ture.mwdrive.spotify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.audiofx.AudioEffect
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import ture.mwdrive.DriveEngine
import ture.mwdrive.DriveState
import ture.mwdrive.R
import ture.mwdrive.audio.FxTelemetry
import ture.mwdrive.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps the drive engine running while Spotify is the music source and applies the effects to Spotify's
 * audio session with DynamicsProcessing. Started from the phone UI when the user picks Spotify; stops
 * itself when the source changes back.
 */
class SpotifyFxService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val effect = SpotifyEffect()
    private val smoother = ParamSmoother()
    private var sessionSource = ""
    private var triedGlobal = false

    private val receiver = SpotifySessionReceiver()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DriveEngine.acquire(this)
        goForeground()
        ContextCompat.registerReceiver(
            this, receiver,
            IntentFilter().apply {
                addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        scope.launch { applyLoop() }
        scope.launch { sessionLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            SpotifyAccess.stopAll(this)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { unregisterReceiver(receiver) }
        effect.release()
        resetTelemetry()
        DriveState.spotifyStatus.value = "Off"
        DriveEngine.release()
        super.onDestroy()
    }

    /**
     * ~60 Hz: smooth the brain's Mix, publish it for the visualizer, and push it into Spotify's EQ at most
     * every [APPLY_MS] (each band write is a call into the audio server, so writes are capped and only
     * bands that moved are sent). Impact sounds are played by DriveEngine, with or without Spotify.
     */
    private suspend fun applyLoop() {
        var last = SystemClock.elapsedRealtimeNanos()
        var lastApply = 0L
        val gains = FloatArray(effect.centers.size)
        var chopPh = 0.0
        var lastGate = 0f
        while (scope.isActive) {
            delay(16)
            val now = SystemClock.elapsedRealtimeNanos()
            val dt = (now - last) / 1e9; last = now
            val mix = DriveState.fx.value.mix
            val p = smoother.step(mix, dt)
            publishTelemetry(p)
            val nowMs = now / 1_000_000
            // rev limiter: chop the music ~14 times a second (a hard gate, so it sounds like ignition cut)
            chopPh = (chopPh + dt * STUTTER_HZ) % 1.0
            val gate = if (p.stutter > 0.01 && chopPh > 0.5) (-STUTTER_DB * p.stutter).toFloat() else 0f
            // the gate needs every frame while it's on (a 24 ms cap would smear the chop)
            if (effect.attached && (nowMs - lastApply >= APPLY_MS || gate != lastGate)) {
                lastApply = nowMs; lastGate = gate
                SpotifyEq.gainsDb(p, effect.centers, gains)
                if (!effect.apply(gains, SpotifyEq.inputGainDb(p), p, gate)) {
                    DriveState.spotifyStatus.value = "Lost control of Spotify's audio (another equalizer app?) — retrying"
                    effect.release()
                }
            }
        }
    }

    /** Every 3 s: find Spotify's current session (it changes between tracks) and (re)attach. */
    private suspend fun sessionLoop() {
        val uid = SpotifySessions.spotifyUid(this)
        while (scope.isActive) {
            if (uid == null) {
                DriveState.spotifyStatus.value = "Spotify isn't installed (or not visible to MW Drive)"
            } else {
                val (session, how) = findSession(uid)
                when {
                    session != null && session != effect.session -> attach(session, how)
                    session == null && !effect.attached -> noSession()
                    effect.attached && effect.session > 0 -> {
                        if (hasRecordAudio()) effect.retryVisualizer()
                        DriveState.spotifyStatus.value = "Active on Spotify (session ${effect.session}, $sessionSource)"
                    }
                }
            }
            delay(3000)
        }
    }

    private suspend fun findSession(uid: Int): Pair<Int?, String> {
        SpotifySessions.broadcastSession?.let { return it to "via broadcast" }
        if (!hasDump()) return null to ""
        val dump = withContext(Dispatchers.IO) { SpotifySessions.readAudioDump() } ?: return null to ""
        if ("Permission Denial" in dump && "AudioPlaybackConfiguration" !in dump) return null to ""
        return AudioDumpParser.findSession(dump, uid) to "via audio dump"
    }

    private fun attach(session: Int, how: String) {
        val err = effect.attach(session, withVisualizer = hasRecordAudio())
        sessionSource = how
        DriveState.spotifyStatus.value = if (err == null) "Active on Spotify (session $session, $how)" else "Couldn't attach to session $session: $err"
    }

    private fun noSession() {
        if (!hasDump() && !triedGlobal) {
            // Last resort: the global output mix. Deprecated; many phones ignore effects on session 0.
            triedGlobal = true
            val err = effect.attach(0, withVisualizer = false)
            if (err == null) {
                sessionSource = "global output"
                DriveState.spotifyStatus.value = "Using the global output (may have no effect on this phone). For reliable results run the one-time setup above."
                return
            }
        }
        DriveState.spotifyStatus.value = if (hasDump()) "Waiting for Spotify to play…"
        else "Can't see Spotify's audio session yet. Run the one-time setup above."
    }

    private fun publishTelemetry(p: ChainParams) {
        val t = FxTelemetry
        t.cutoff = p.cutoff; t.q = p.q; t.hpHz = p.hpHz; t.bassDb = p.bassDb; t.presenceDb = p.presenceDb; t.airDb = p.airDb
        t.gain = p.gain; t.wet = p.reverb; t.width = 1.0; t.drive = 0.0   // reverb (accelerating) yes; no width/drive on Spotify's stream
    }

    private fun resetTelemetry() = publishTelemetry(ChainParams())

    private fun hasDump() = checkSelfPermission(Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED
    private fun hasRecordAudio() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Spotify effects", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, SpotifyFxService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("MW Drive")
            .setContentText("Drive effects on Spotify")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        // connectedDevice (OBD adapter) needs BLUETOOTH_CONNECT granted; otherwise fall back to mediaPlayback.
        val bt = Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        val type = if (bt) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        ServiceCompat.startForeground(this, NOTIFICATION_ID, n, type)
    }

    companion object {
        private const val ACTION_STOP = "ture.mwdrive.STOP"
        private const val CHANNEL = "spotify_fx"
        private const val NOTIFICATION_ID = 42
        private const val APPLY_MS = 24L
        private const val STUTTER_HZ = 14.0
        private const val STUTTER_DB = 16.0
    }
}
