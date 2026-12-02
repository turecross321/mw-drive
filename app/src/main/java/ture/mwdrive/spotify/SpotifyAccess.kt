package ture.mwdrive.spotify

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import ture.mwdrive.DriveState

/** UI-side helpers for the Spotify source: switching, permissions, setup checks. */
object SpotifyAccess {
    fun isSpotifyInstalled(ctx: Context) = SpotifySessions.spotifyUid(ctx) != null

    fun hasNotificationAccess(ctx: Context) =
        NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

    /** Updates DriveState.trackInfoAccess and .effectAccess (cheap; call on resume / periodically). */
    fun checkAccess(ctx: Context) {
        DriveState.trackInfoAccess.value = runCatching { hasNotificationAccess(ctx) }.getOrDefault(true)
        DriveState.effectAccess.value = runCatching { hasDump(ctx) }.getOrDefault(true)
    }

    fun openNotificationAccessSettings(ctx: Context) {
        val intent = if (Build.VERSION.SDK_INT >= 30) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(ctx, SpotifyListener::class.java).flattenToString())
        } else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** DUMP can't be requested at runtime; the in-app setup grants it over Wireless debugging, or a PC with [DUMP_GRANT_COMMAND]. */
    fun hasDump(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED

    const val DUMP_GRANT_COMMAND = "adb shell pm grant ture.mwdrive android.permission.DUMP"

    /** Optional: lets the car visualizer show Spotify's spectrum (android.media.audiofx.Visualizer). */
    fun hasRecordAudio(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Switch source; call from a foreground Activity (starting the foreground service needs that). */

    /** Call from MainActivity.onStart too, so the service comes back after the app was killed. */
    fun startService(ctx: Context) {
        ContextCompat.startForegroundService(ctx, Intent(ctx, SpotifyFxService::class.java))
    }

    /**
     * Stop button: nothing keeps running in the background afterwards. Ends the demo, stops the effect service
     * (and with it the OBD connection, once nothing else holds the engine) and closes the Android Auto screen.
     * Opening MW Drive again starts it back up.
     */
    fun stopAll(ctx: Context) {
        DriveState.demo.value = false
        DriveState.stopRequests.tryEmit(Unit)
        ctx.stopService(Intent(ctx, SpotifyFxService::class.java))
    }
}
