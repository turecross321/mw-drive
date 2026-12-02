package ture.mwdrive.car

import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.car.app.AppManager
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.core.graphics.drawable.IconCompat
import androidx.car.app.model.Header
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ture.mwdrive.DriveEngine
import ture.mwdrive.DriveState
import ture.mwdrive.VizStyle
import ture.mwdrive.audio.SpeedVolume
import ture.mwdrive.Transport
import ture.mwdrive.spotify.SpotifyAccess
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * MW Drive on Android Auto: dashboard for Spotify driving (FX visualizer, OBD status, now playing).
 * Navigation category so the visualizer can also go full screen (NavigationTemplate). We never call
 * NavigationManager.navigationStarted(), so we never take navigation focus from Maps/Waze.
 */
class FxCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator {
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable) return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        return HostValidator.Builder(applicationContext)
            .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
            .build()
    }

    override fun onCreateSession(): Session = FxSession()
}

/** Which layout the dashboard uses; read by the renderer, remembered for the app's lifetime. */
object DashLayout {
    @Volatile var fullScreen = false

    /** Set by the full-screen screen; called (on the main thread) when the visualizer is tapped. */
    @Volatile var onSurfaceTap: (() -> Unit)? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun surfaceTapped() { main.post { onSurfaceTap?.invoke() } }
}

class FxSession : Session() {
    private var renderer: FxRenderer? = null
    private var engineHeld = false
    private var serviceStarted = false
    private val hasSurface get() = carContext.carAppApiLevel >= DashPanelScreen.MAP_MIN_API
    private val screens get() = carContext.getCarService(androidx.car.app.ScreenManager::class.java)

    /**
     * Opens STOPPED: nothing runs (no OBD, effects or visualizer) until Play is pressed. Play starts everything and
     * goes straight to the full-screen visualizer; Stop (or Back) comes back here and shuts it all down.
     */
    override fun onCreateScreen(intent: Intent): Screen {
        // Navigation-category apps may register a callback; we only ever answer "stop" (we never navigate).
        runCatching {
            carContext.getCarService(NavigationManager::class.java).setNavigationManagerCallback(object : NavigationManagerCallback {
                override fun onStopNavigation() = Unit
            })
        }
        // track info / effect access can be granted while the car screen is open: keep checking, so the
        // missing-setup warnings go away on their own
        lifecycleScope.launch { while (true) { SpotifyAccess.checkAccess(carContext); delay(3000) } }
        // Stop pressed (here, on the phone or in the notification). Android Auto doesn't let an app close its own
        // screen (finishCarApp() just gets the app relaunched), so we go back to the stopped home screen instead.
        lifecycleScope.launch { DriveState.stopRequests.collect { stop() } }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = halt()
        })
        DashLayout.fullScreen = false
        return StoppedScreen(carContext, onPlay = { play() }, onShown = { halt() })
    }

    /** Play: start everything and show the visualizer full screen (the music itself isn't touched). */
    private fun play() {
        if (screens.top !is StoppedScreen) return
        start()
        if (hasSurface) {
            DashLayout.fullScreen = true
            screens.push(DashFullScreen(carContext))
        } else {
            screens.push(DashPanelScreen(carContext, serviceStarted))   // old hosts: no surface, just the info pane
        }
    }

    private fun stop() {
        screens.popToRoot()   // back to the stopped screen (its onShown halts everything too)
        halt()
    }

    /** OBD + the FX brain, the Spotify effect service and the visualizer. */
    private fun start() {
        if (!engineHeld) { DriveEngine.acquire(carContext); engineHeld = true }
        // the Spotify effect service; Android may refuse a foreground-service start from here
        serviceStarted = runCatching { SpotifyAccess.startService(carContext) }.isSuccess
        if (renderer == null && hasSurface) {
            val r = FxRenderer(carContext)
            renderer = r
            carContext.getCarService(AppManager::class.java).setSurfaceCallback(r)
        }
    }

    /** Releases everything start() took. */
    private fun halt() {
        DashLayout.fullScreen = false
        renderer?.let { r ->
            if (hasSurface) runCatching { carContext.getCarService(AppManager::class.java).setSurfaceCallback(null) }
            r.release()
        }
        renderer = null
        if (engineHeld) {
            DriveEngine.release(); engineHeld = false
            // what Play started goes off too (Back from the visualizer must stop the effects like Stop does)
            DriveState.demo.value = false
            runCatching { carContext.stopService(Intent(carContext, ture.mwdrive.spotify.SpotifyFxService::class.java)) }
        }
    }
}

/**
 * Home screen, shown on opening and after Stop: the song and a Play button. Nothing runs while it's showing
 * ([onShown] fires whenever it comes back on top, e.g. Back from the visualizer, and stops everything).
 */
class StoppedScreen(carContext: CarContext, private val onPlay: () -> Unit, private val onShown: () -> Unit) : Screen(carContext) {
    private var shown = current()

    init {
        watch({ current() }) { c -> if (c != shown) { shown = c; invalidate() } }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = onShown()
        })
    }

    private fun current() = DriveState.nowPlaying.value.let {
        DashText.nowPlaying(it.title, it.artist, DriveState.trackInfoAccess.value) to DashText.homeStatus(DriveState.effectAccess.value)
    }

    override fun onGetTemplate(): Template {
        val pane = Pane.Builder()
            .addRow(Row.Builder().setTitle(shown.first.first).addText(shown.first.second).build())
            .addRow(Row.Builder().setTitle(shown.second.first).addText(shown.second.second).build())
            .addAction(
                // starts MW Drive, not the music: Spotify keeps doing whatever it was doing
                Action.Builder().setTitle("Play")
                    .setFlags(Action.FLAG_PRIMARY).setBackgroundColor(CarColor.createCustom(0xFFFF8A1F.toInt(), 0xFFFF8A1F.toInt()))
                    .setOnClickListener { onPlay() }.build(),
            )
            .build()
        if (carContext.carAppApiLevel < DashPanelScreen.MAP_MIN_API) {
            @Suppress("DEPRECATION")
            return PaneTemplate.Builder(pane).setTitle(TITLE).build()
        }
        return PaneTemplate.Builder(pane).setHeader(Header.Builder().setTitle(TITLE).build()).build()
    }

    private companion object { const val TITLE = "MW Drive" }
}

/** Shown text; equality drives refreshes (max once per second, only when something changed). */
private data class DashContent(
    val song: Pair<String, String>,
    val playing: Boolean,
    val state: String,
    val spotify: String,
    val obd: Pair<String, String>,
    val demo: Boolean,
)

private fun dashContent(serviceStarted: Boolean): DashContent {
    val np = DriveState.nowPlaying.value
    val fx = DriveState.fx.value
    val car = DriveState.car.value
    val music = if (!serviceStarted && DriveState.spotifyStatus.value.let { it.isBlank() || it == "Not set up" })
        "Open MW Drive on your phone once" else DashText.musicLine(DriveState.spotifyStatus.value)
    // rounded so the pane doesn't refresh every second while driving
    val speed = (fx.speedKmh / 5f).toInt() * 5f
    return DashContent(
        song = DashText.nowPlaying(np.title, np.artist, DriveState.trackInfoAccess.value),
        playing = np.playing,
        state = DashText.friendlyState(fx.mix.label),
        spotify = music,
        obd = DashText.carRow(fx.source, car.connected, DriveState.obdStatus.value, speed),
        demo = DriveState.demo.value,
    )
}

/** Watches the shared state and calls [refresh] at most once per second when the selected content changes. */
private fun <T> Screen.watch(select: () -> T, refresh: (T) -> Unit) {
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            combine(
                DriveState.fx, DriveState.nowPlaying, DriveState.car, DriveState.obdStatus, DriveState.spotifyStatus,
            ) { _, _, _, _, _ -> Unit }
                .combine(DriveState.demo) { _, _ -> Unit }
                .combine(DriveState.trackInfoAccess) { _, _ -> Unit }
                .combine(DriveState.effectAccess) { _, _ -> Unit }
                .combine(DriveState.settings) { _, _ -> select() }
                .distinctUntilChanged()
                .conflate()
                .collect { c ->
                    refresh(c)
                    delay(1000)
                }
        }
    }
}

private fun icon(ctx: CarContext, res: Int) = CarIcon.Builder(IconCompat.createWithResource(ctx, res)).build()

/** Stops everything (effects, OBD, demo) so nothing keeps running in the background; back to the stopped screen. */
private fun stopAction(ctx: CarContext) = Action.Builder()
    .setTitle("Stop")
    .setOnClickListener { SpotifyAccess.stopAll(ctx) }
    .build()

/** Cycles the visualizer look (VizStyle) and saves it like the phone app's setting does. */
private fun nextStyle(ctx: CarContext) {
    val s = DriveState.settings.value.let { it.copy(vizStyle = VizStyle.next(it.vizStyle)) }
    DriveState.settings.value = s
    DriveState.saveVolumes(ctx, s)
}

private fun demoAction(on: Boolean) = Action.Builder()
    .setTitle(if (on) "Stop demo" else "Demo")
    .setOnClickListener { DriveState.demo.value = !DriveState.demo.value }
    .build()

/**
 * Info pane for older Android Auto hosts that can't give the app a drawing surface (no visualizer there).
 * Fixed row count and titles so invalidate() is a refresh.
 */
class DashPanelScreen(carContext: CarContext, private val serviceStarted: Boolean) : Screen(carContext) {
    private var content = dashContent(serviceStarted)

    init {
        watch({ dashContent(serviceStarted) }) { c -> if (c != content) { content = c; invalidate() } }
    }

    override fun onGetTemplate(): Template {
        val c = content
        val pane = Pane.Builder()
            .addRow(Row.Builder().setTitle(c.song.first).addText(c.song.second).build())
            .addRow(Row.Builder().setTitle(c.state).addText(c.spotify).build())
            .addRow(Row.Builder().setTitle(c.obd.first).addText(c.obd.second).build())
            .addAction(
                Action.Builder().setTitle(if (c.playing) "Pause" else "Play")
                    .setFlags(Action.FLAG_PRIMARY).setBackgroundColor(CarColor.createCustom(0xFFFF8A1F.toInt(), 0xFFFF8A1F.toInt()))
                    .setOnClickListener { DriveState.transport.tryEmit(Transport.PLAY_PAUSE) }.build(),
            )
            .addAction(stopAction(carContext))
            .build()
        @Suppress("DEPRECATION")
        return PaneTemplate.Builder(pane).setTitle(if (c.demo) "MW Drive · DEMO" else "MW Drive").build()
    }

    companion object { const val MAP_MIN_API = 7 }
}

/**
 * Volume-by-speed calibration in the car: the current speed and its level, the points around it, and
 * Quieter / Louder buttons that change the volume at exactly this speed (saved, same as the phone app's card).
 * Shown as a pane beside the visualizer; Back returns to full screen.
 */
class VolumeScreen(carContext: CarContext) : Screen(carContext) {
    private data class View(val kmh: Int, val db: String, val near: String, val on: Boolean)

    private var view = current()

    init {
        watch({ current() }) { v -> if (v != view) { view = v; invalidate() } }
        // the pane takes part of the screen: lay the visualizer out in the visible part, full screen again after
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { DashLayout.fullScreen = false }
            override fun onStop(owner: LifecycleOwner) { DashLayout.fullScreen = true }
        })
    }

    private fun speed() = DriveState.fx.value.let { if (DashText.hasDriveData(it.source)) it.speedKmh.coerceAtLeast(0f) else 0f }

    private fun current(): View {
        val s = DriveState.settings.value
        val v = speed()
        val sp = SpeedVolume.SPEEDS
        // the calibration points on either side of the current speed
        val hi = sp.indexOfFirst { it > v }.let { if (it < 0) sp.lastIndex else it }
        val lo = (hi - 1).coerceAtLeast(0)
        val near = listOf(lo, hi).distinct().joinToString("  ·  ") { "${sp[it].toInt()} km/h ${db(s.speedCurve[it])}" }
        return View(v.toInt(), db(SpeedVolume.dbAt(s.speedCurve, v)), near, s.speedVolume)
    }

    private var resetArmedAt = 0L

    /** Reset to the default curve: the first tap arms it ("Tap again"), a second within 3 s does it. */
    private fun reset() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - resetArmedAt > RESET_WINDOW_MS) {
            resetArmedAt = now; invalidate()
            lifecycleScope.launch { delay(RESET_WINDOW_MS); if (resetArmedAt != 0L && android.os.SystemClock.elapsedRealtime() - resetArmedAt >= RESET_WINDOW_MS) { resetArmedAt = 0L; invalidate() } }
            return
        }
        resetArmedAt = 0L
        val next = DriveState.settings.value.copy(speedCurve = SpeedVolume.DEFAULT)
        DriveState.settings.value = next
        DriveState.saveVolumes(carContext, next)
        view = current(); invalidate()
    }

    private fun nudge(d: Float) {
        val s = DriveState.settings.value
        val next = s.copy(speedCurve = SpeedVolume.nudge(s.speedCurve, speed(), d), speedVolume = true)
        DriveState.settings.value = next
        DriveState.saveVolumes(carContext, next)
        view = current(); invalidate()
    }

    override fun onGetTemplate(): Template {
        val v = view
        val pane = Pane.Builder()
            .addRow(Row.Builder().setTitle("${v.kmh} km/h: ${v.db}").addText(if (v.on) "Volume at this speed" else "Volume by speed is off (a tap turns it on)").build())
            .addRow(Row.Builder().setTitle("Around here").addText(v.near).build())
            .addRow(Row.Builder().setTitle("Too quiet or too loud?").addText("Tap at the speed you mean; other speeds stay as they are").build())
            .addAction(Action.Builder().setTitle("Quieter").setOnClickListener { nudge(-1f) }.build())
            .addAction(
                Action.Builder().setTitle("Louder")
                    .setFlags(Action.FLAG_PRIMARY).setBackgroundColor(CarColor.createCustom(0xFFFF8A1F.toInt(), 0xFFFF8A1F.toInt()))
                    .setOnClickListener { nudge(1f) }.build(),
            )
            .build()
        val header = Header.Builder().setTitle("Volume by speed").setStartHeaderAction(Action.BACK).build()
        val content = PaneTemplate.Builder(pane).setHeader(header).build()
        return androidx.car.app.navigation.model.MapWithContentTemplate.Builder().setContentTemplate(content)
            .setActionStrip(
                ActionStrip.Builder()
                    .addAction(Action.Builder().setTitle(if (resetArmedAt != 0L) "Tap again to reset" else "Reset")
                        .setOnClickListener { reset() }.build())
                    .addAction(stopAction(carContext))
                    .build(),
            ).build()
    }

    private companion object { const val RESET_WINDOW_MS = 3000L }

    private fun db(x: Float) = (if (x >= 0.05f) "+" else "") + "%.1f dB".format(x)
}

/**
 * Full-screen layout: the visualizer fills the surface (NavigationTemplate, navigation apps only).
 * The buttons hide after a few seconds (or right away with the Hide button), leaving the round "•••" button; it,
 * or a tap anywhere on the visualizer,
 * brings them back (the PAN action in the map strip is what makes the host send surface taps).
 */
class DashFullScreen(carContext: CarContext) : Screen(carContext) {
    private data class Bits(val playing: Boolean, val demo: Boolean)

    private var bits = current()
    private var controlsShown = true
    private var hideJob: kotlinx.coroutines.Job? = null

    init {
        watch({ current() }) { b -> if (b != bits) { bits = b; if (controlsShown) invalidate() } }
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { DashLayout.onSurfaceTap = onTap; scheduleHide() }
            override fun onStop(owner: LifecycleOwner) { if (DashLayout.onSurfaceTap === onTap) DashLayout.onSurfaceTap = null; hideJob?.cancel() }
        })
    }

    private val onTap: () -> Unit = { showControls() }

    private fun current() = Bits(DriveState.nowPlaying.value.playing, DriveState.demo.value)

    private fun showControls() {
        if (!controlsShown) { controlsShown = true; invalidate() }
        scheduleHide()
    }

    private fun hideControls() {
        hideJob?.cancel()
        if (controlsShown) { controlsShown = false; invalidate() }
    }

    private fun scheduleHide() {
        hideJob?.cancel()
        hideJob = lifecycleScope.launch {
            delay(HIDE_AFTER_MS)
            controlsShown = false
            invalidate()
        }
    }

    /** Wraps a button so using it also keeps the controls up a little longer. */
    private fun keepAlive(action: () -> Unit): () -> Unit = { action(); scheduleHide() }

    override fun onGetTemplate(): Template {
        val b = bits
        val strip = ActionStrip.Builder()
        if (controlsShown) {
            strip.addAction(stopAction(carContext))   // also leaves full screen: back to the stopped home screen
            strip.addAction(
                Action.Builder().setTitle(if (b.demo) "Stop demo" else "Demo")
                    .setOnClickListener(keepAlive { DriveState.demo.value = !DriveState.demo.value }).build(),
            )
            strip.addAction(
                Action.Builder().setTitle(if (b.playing) "Pause" else "Play")
                    .setOnClickListener(keepAlive { DriveState.transport.tryEmit(Transport.PLAY_PAUSE) }).build(),
            )
            // volume-by-speed calibration, next to the visualizer
            strip.addAction(
                Action.Builder().setTitle("Volume")
                    .setOnClickListener { hideJob?.cancel(); screenManager.push(VolumeScreen(carContext)) }.build(),
            )
        } else {
            // compact round icon button (a text title makes the host draw a wide pill); the frame wraps around
            // it (FxRenderer.notchAround). A tap anywhere on the visualizer works too (SurfaceCallback.onClick).
            strip.addAction(
                Action.Builder()
                    .setIcon(icon(carContext, ture.mwdrive.R.drawable.ic_more))
                    .setOnClickListener { showControls() }.build(),
            )
        }
        // a PAN button in the map strip is what makes the host send touches on the surface (SurfaceCallback.onClick).
        // The main strip is full (max 4), so "Hide" and the style button live here, next to it, while the controls are up.
        val map = ActionStrip.Builder().addAction(Action.PAN)
        if (controlsShown) {
            map.addAction(
                Action.Builder().setIcon(icon(carContext, ture.mwdrive.R.drawable.ic_hide))
                    .setOnClickListener { hideControls() }.build(),
            )
            // style: cycles Classic / Trap / Orb (the visualizer flashes the new name)
            map.addAction(
                Action.Builder().setIcon(icon(carContext, ture.mwdrive.R.drawable.ic_style))
                    .setOnClickListener(keepAlive { nextStyle(carContext) }).build(),
            )
        }
        return NavigationTemplate.Builder().setActionStrip(strip.build()).setMapActionStrip(map.build()).build()
    }

    private companion object {
        const val HIDE_AFTER_MS = 4000L
    }
}
