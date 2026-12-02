package ture.mwdrive.setup

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.OkioFilePrivateKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import okio.Path.Companion.toOkioPath
import ture.mwdrive.R
import ture.mwdrive.spotify.SpotifyListener
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * One-time setup without a PC. Android's Wireless debugging is an adb server on the phone itself; this pairs with
 * it like a PC would (6-digit pairing code, typed into this service's notification) and then runs, as the shell
 * user, the same commands the README tells you to run from a PC:
 *   pm grant <pkg> android.permission.DUMP          (find Spotify's audio session)
 *   cmd notification allow_listener <listener>      (Spotify track info)
 *   pm grant <pkg> android.permission.RECORD_AUDIO  (visualizer)
 * Grants survive reboots and updates; only uninstalling loses them.
 *
 * The ports are found over mDNS (adbd advertises _adb-tls-pairing while the pairing dialog is open, and
 * _adb-tls-connect while Wireless debugging is on); only services on this phone's own addresses are used.
 */
class SelfSetupService : Service() {

    companion object {
        private const val TAG = "SelfSetup"
        private const val ACTION_START = "ture.mwdrive.setup.START"
        private const val ACTION_CODE = "ture.mwdrive.setup.CODE"
        private const val ACTION_CANCEL = "ture.mwdrive.setup.CANCEL"
        private const val KEY_CODE = "code"
        private const val CHANNEL = "setup"
        private const val NOTIF = 7
        private const val PAIRING = "_adb-tls-pairing._tcp"
        private const val CONNECT = "_adb-tls-connect._tcp"

        private val _status = MutableStateFlow<String?>(null)
        /** Progress for the setup card; null when nothing is going on. */
        val status: StateFlow<String?> = _status

        fun developerOptionsOn(ctx: Context) =
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1

        /** Starts listening for the pairing code, then opens Wireless debugging. Call from a foreground Activity. */
        fun begin(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, SelfSetupService::class.java).setAction(ACTION_START))
            openWirelessDebugging(ctx)
        }

        fun openWirelessDebugging(ctx: Context) {
            val i = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")   // scrolls to + highlights it
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { ctx.startActivity(i) }
        }

        fun openAboutPhone(ctx: Context) {
            runCatching { ctx.startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var nsd: NsdManager? = null
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    private val pairPort = MutableStateFlow<Int?>(null)
    private val connectPort = MutableStateFlow<Int?>(null)
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    @Volatile private var resolving = false
    private var work: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "One-time setup", NotificationManager.IMPORTANCE_HIGH))
        KadbCert.configure(OkioFilePrivateKeyStore(File(filesDir, "adbkey").toOkioPath()))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CODE -> {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)?.toString()
                    ?.filter { it.isDigit() }.orEmpty()
                if (code.length == 6) onCode(code) else post("That wasn't a 6-digit code. Try again.", ask = true, alert = true)
            }
            ACTION_CANCEL -> finish(null)
            else -> start()
        }
        return START_NOT_STICKY
    }

    private fun start() {
        val n = notification(
            "Turn on Wireless debugging, tap \"Pair device with pairing code\", then type the code here.",
            ask = true, alert = false,
        )
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIF, n)
        _status.value = "Waiting for the pairing code (enter it in the MW Drive notification)…"
        if (listeners.isEmpty()) {
            nsd = getSystemService(NsdManager::class.java)
            discover(PAIRING, pairPort)
            discover(CONNECT, connectPort)
        }
        // pop the notification up again the moment the pairing dialog is open, so the code can go straight in
        scope.launch {
            pairPort.first { it != null }
            if (work == null) post("Pairing code on screen? Type it here.", ask = true, alert = true)
        }
    }

    private fun onCode(code: String) {
        if (work?.isActive == true) return
        post("Pairing…", ask = false, alert = false)
        work = scope.launch {
            try {
                val pp = withTimeoutOrNull(8_000) { pairPort.first { it != null } }
                    ?: return@launch fail("Couldn't find the pairing dialog. Keep \"Pair device with pairing code\" open, then enter the code.")
                Kadb.pair("127.0.0.1", pp, code, "MW Drive")
                post("Paired. Granting access…", ask = false, alert = false)
                val cp = withTimeoutOrNull(15_000) { connectPort.first { it != null } }
                    ?: return@launch fail("Paired, but Wireless debugging isn't reachable. Make sure it's on, then try again.")
                Kadb.create("127.0.0.1", cp, connectTimeout = 5_000, socketTimeout = 15_000).use { adb ->
                    val pkg = packageName
                    val cmds = listOf(
                        "pm grant $pkg android.permission.DUMP",
                        "cmd notification allow_listener $pkg/${SpotifyListener::class.java.name}",
                        "pm grant $pkg android.permission.RECORD_AUDIO",
                    )
                    for (c in cmds) {
                        val r = adb.shell(c)
                        Log.i(TAG, "$c -> ${r.exitCode} ${r.allOutput.trim()}")
                    }
                }
                if (checkSelfPermission(Manifest.permission.DUMP) == PackageManager.PERMISSION_GRANTED) {
                    finish("Done! MW Drive can now reach Spotify. You can turn Wireless debugging off again.")
                } else fail("Connected, but the grant didn't stick. Try again.")
            } catch (e: Throwable) {
                Log.w(TAG, "setup failed", e)
                fail(
                    if (e.javaClass.simpleName.contains("Pair")) "Wrong or expired code. Tap \"Pair device with pairing code\" again and enter the new code."
                    else "Setup failed (${e.message ?: e.javaClass.simpleName}). Try again."
                )
            } finally {
                work = null
            }
        }
    }

    private fun fail(msg: String) {
        _status.value = msg
        post(msg, ask = true, alert = true)
    }

    private fun finish(msg: String?) {
        _status.value = msg
        stopListening()
        if (msg != null) {
            stopForeground(STOP_FOREGROUND_DETACH)
            getSystemService(NotificationManager::class.java).notify(NOTIF, notification(msg, ask = false, alert = false, done = true))
        } else stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopListening()
        scope.cancel()
        super.onDestroy()
    }

    // --- notification with a reply field for the code

    private fun post(text: String, ask: Boolean, alert: Boolean) {
        if (!ask) _status.value = text
        getSystemService(NotificationManager::class.java).notify(NOTIF, notification(text, ask, alert))
    }

    private fun notification(text: String, ask: Boolean, alert: Boolean, done: Boolean = false): Notification {
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(if (done) "MW Drive is set up" else "MW Drive setup")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(!alert)
            .setOngoing(!done)
            .setAutoCancel(done)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (ask) {
            val reply = PendingIntent.getService(
                this, 1, Intent(this, SelfSetupService::class.java).setAction(ACTION_CODE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,   // mutable: RemoteInput fills it
            )
            b.addAction(
                Notification.Action.Builder(null, "Enter pairing code", reply)
                    .addRemoteInput(RemoteInput.Builder(KEY_CODE).setLabel("6-digit code").build())
                    .build()
            )
        }
        if (!done) {
            val cancel = PendingIntent.getService(
                this, 2, Intent(this, SelfSetupService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE,
            )
            b.addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
        }
        return b.build()
    }

    // --- mDNS: find this phone's adbd ports

    private fun discover(type: String, into: MutableStateFlow<Int?>) {
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { resolveQueue.add(info); resolveNext(into, type) }
            override fun onServiceLost(info: NsdServiceInfo) {
                if (type == PAIRING) into.value = null   // dialog closed; a new one gets a new port
            }
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { Log.w(TAG, "discovery $type failed $errorCode") }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        listeners += l
        nsd?.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l)
    }

    /** NsdManager resolves one service at a time, so found services are queued. */
    @Suppress("DEPRECATION")
    private fun resolveNext(into: MutableStateFlow<Int?>, type: String) {
        synchronized(resolveQueue) {
            if (resolving) return
            val next = resolveQueue.poll() ?: return
            resolving = true
            nsd?.resolveService(next, object : NsdManager.ResolveListener {
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val host = info.host
                    val own = host != null && isOwnAddress(host)
                    Log.d(TAG, "resolved ${info.serviceType} ${info.serviceName} $host:${info.port} own=$own")
                    if (own) {
                        if (info.serviceType.contains("pairing")) pairPort.value = info.port else connectPort.value = info.port
                    }
                    done()
                }
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) resolveQueue.add(info)
                    done()
                }
                private fun done() {
                    synchronized(resolveQueue) { resolving = false }
                    resolveNext(into, type)
                }
            })
        }
    }

    private fun isOwnAddress(a: InetAddress): Boolean = a.isLoopbackAddress || runCatching {
        NetworkInterface.getNetworkInterfaces().toList().any { ni -> ni.inetAddresses.toList().any { it == a } }
    }.getOrDefault(false)

    private fun stopListening() {
        listeners.forEach { runCatching { nsd?.stopServiceDiscovery(it) } }
        listeners.clear()
    }
}
