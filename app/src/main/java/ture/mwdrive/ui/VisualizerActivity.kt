package ture.mwdrive.ui

import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.car.app.SurfaceContainer
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ture.mwdrive.DriveEngine
import ture.mwdrive.DriveState
import ture.mwdrive.R
import ture.mwdrive.Transport
import ture.mwdrive.VizStyle
import ture.mwdrive.audio.SpeedVolume
import ture.mwdrive.car.DashText
import ture.mwdrive.car.FxRenderer
import ture.mwdrive.spotify.SpotifyAccess

/**
 * The dashboard visualizer full screen inside the app, without Android Auto: for a phone on the dash or an
 * Android head unit that runs normal apps (e.g. a Hizpo). Same renderer as the car screen, at 60 fps (Android
 * Auto caps its stream at 30). Screen stays on; system bars hidden.
 *
 * Same buttons as the Android Auto dashboard: Stop (stops everything and closes), Demo, music Pause/Play and
 * Volume (the volume-by-speed calibration panel), plus Hide and Style. They fold into a round "•••" button after
 * a few seconds; it or a tap anywhere on the visualizer brings them back.
 */
class VisualizerActivity : ComponentActivity() {
    private lateinit var renderer: FxRenderer
    private var container: SurfaceContainer? = null
    private var surfaceW = 0
    private var surfaceH = 0

    // controls state (shared by the surface's touch listener and the Compose overlay)
    private var controlsShown by mutableStateOf(true)
    private var volumeOpen by mutableStateOf(false)
    private var poke by mutableIntStateOf(0)            // bumps restart the auto-hide timer

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DriveState.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setShowWhenLocked(true)   // a dash-mounted phone locks itself; the visualizer shows over the lock screen like a nav app
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        renderer = FxRenderer(this, FxRenderer.APP_FPS)
        // Stop pressed somewhere else (notification, Android Auto): close like our own Stop does
        lifecycleScope.launch { DriveState.stopRequests.collect { finish() } }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = ACCENT)) {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    AndroidView(factory = { ctx -> visualizerSurface(ctx) }, modifier = Modifier.fillMaxSize())
                    Controls()
                    if (volumeOpen) VolumePanel(Modifier.align(Alignment.CenterEnd))
                }
            }
        }
    }

    private fun visualizerSurface(ctx: android.content.Context) = SurfaceView(ctx).apply {
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                val c = SurfaceContainer(holder.surface, width, height, resources.displayMetrics.densityDpi)
                container = c; surfaceW = width; surfaceH = height
                renderer.onSurfaceAvailable(c)
                updateVisibleArea()
                renderer.onStableAreaChanged(Rect(0, 0, width, height))
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                container?.let { renderer.onSurfaceDestroyed(it) }
                container = null
            }
        })
        setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) showControls()
            true
        }
    }

    /** With the volume panel open the visualizer lays out beside it (like Android Auto's pane), else full. */
    private fun updateVisibleArea() {
        if (surfaceW == 0) return
        val panel = if (volumeOpen) (PANEL_DP * resources.displayMetrics.density).toInt().coerceAtMost(surfaceW / 2) else 0
        renderer.onVisibleAreaChanged(Rect(0, 0, surfaceW - panel, surfaceH))
    }

    private fun showControls() { controlsShown = true; poke++ }

    private fun openVolume(open: Boolean) { volumeOpen = open; updateVisibleArea(); showControls() }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Controls() {
        val demo by DriveState.demo.collectAsStateWithLifecycle()
        val now by DriveState.nowPlaying.collectAsStateWithLifecycle()
        // fold the controls away after a few seconds (not while the volume panel is open)
        LaunchedEffect(poke, volumeOpen) {
            if (!volumeOpen) { delay(HIDE_AFTER_MS); controlsShown = false }
        }
        Box(Modifier.fillMaxSize().padding(16.dp)) {
            if (!controlsShown) {
                IconButton(
                    onClick = { showControls() },
                    modifier = Modifier.size(56.dp),
                    colors = IconButtonDefaults.iconButtonColors(containerColor = PILL, contentColor = Color.White),
                ) { Icon(painterResource(R.drawable.ic_more), contentDescription = "Show controls") }
                return@Box
            }
            // wraps onto a second row when the screen is narrow (a phone in portrait)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.align(Alignment.TopStart).padding(end = 64.dp)) {
                Pill("Stop", strong = true) { SpotifyAccess.stopAll(this@VisualizerActivity); finish() }
                Pill(if (demo) "Stop demo" else "Demo") { DriveState.demo.value = !demo; showControls() }
                Pill(if (now.playing) "Pause" else "Play") { DriveState.transport.tryEmit(Transport.PLAY_PAUSE); showControls() }
                Pill("Volume") { openVolume(!volumeOpen) }
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.align(Alignment.BottomEnd)) {
                RoundIcon(R.drawable.ic_style, "Style") {
                    val s = DriveState.settings.value.let { it.copy(vizStyle = VizStyle.next(it.vizStyle)) }
                    DriveState.settings.value = s; DriveState.saveVolumes(this@VisualizerActivity, s); showControls()
                }
                RoundIcon(R.drawable.ic_hide, "Hide controls") { openVolume(false); controlsShown = false }
            }
        }
    }

    /** Volume-by-speed calibration, the same as Android Auto's Volume screen. */
    @Composable
    private fun VolumePanel(modifier: Modifier) {
        val settings by DriveState.settings.collectAsStateWithLifecycle()
        val fx by DriveState.fx.collectAsStateWithLifecycle()
        var resetArmedAt by remember { mutableLongStateOf(0L) }
        val speed = if (DashText.hasDriveData(fx.source)) fx.speedKmh.coerceAtLeast(0f) else 0f
        val curve = settings.speedCurve
        val sp = SpeedVolume.SPEEDS
        val hi = sp.indexOfFirst { it > speed }.let { if (it < 0) sp.lastIndex else it }
        val near = listOf((hi - 1).coerceAtLeast(0), hi).distinct().joinToString("  ·  ") { "${sp[it].toInt()} km/h ${db(curve[it])}" }
        fun save(next: ture.mwdrive.FxSettings) { DriveState.settings.value = next; DriveState.saveVolumes(this@VisualizerActivity, next) }
        LaunchedEffect(resetArmedAt) { if (resetArmedAt != 0L) { delay(RESET_WINDOW_MS); resetArmedAt = 0L } }

        Column(
            // PANEL_DP wide, or most of the screen on a narrow (portrait) phone
            modifier.fillMaxHeight().width(minOf(PANEL_DP.toFloat(), androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp * 0.88f).dp).background(Color(0xEE15161B)).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Volume by speed", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Color.White)
                OutlinedButton(onClick = { openVolume(false) }) { Text("Back") }
            }
            Text("${speed.toInt()} km/h: ${db(SpeedVolume.dbAt(curve, speed))}", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
            Text(if (settings.speedVolume) "Volume at this speed" else "Volume by speed is off (a tap turns it on)", fontSize = 13.sp, color = DIM)
            Text("Around here", fontSize = 13.sp, color = Color.White, fontWeight = FontWeight.Bold)
            Text(near, fontSize = 13.sp, color = DIM)
            Text("Too quiet or too loud? Tap at the speed you mean; other speeds stay as they are.", fontSize = 13.sp, color = DIM)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { save(settings.copy(speedCurve = SpeedVolume.nudge(curve, speed, -1f), speedVolume = true)) },
                    modifier = Modifier.weight(1f)) { Text("Quieter") }
                Button(onClick = { save(settings.copy(speedCurve = SpeedVolume.nudge(curve, speed, 1f), speedVolume = true)) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = ACCENT, contentColor = Color.Black)) { Text("Louder", fontWeight = FontWeight.Bold) }
            }
            // reset needs a second tap within 3 s, like in the car
            OutlinedButton(onClick = {
                val t = SystemClock.elapsedRealtime()
                if (resetArmedAt == 0L || t - resetArmedAt > RESET_WINDOW_MS) resetArmedAt = t
                else { resetArmedAt = 0L; save(settings.copy(speedCurve = SpeedVolume.DEFAULT)) }
            }, modifier = Modifier.fillMaxWidth()) { Text(if (resetArmedAt != 0L) "Tap again to reset" else "Reset") }
        }
    }

    @Composable
    private fun Pill(label: String, strong: Boolean = false, onClick: () -> Unit) {
        Button(
            onClick = onClick, shape = RoundedCornerShape(28.dp),
            colors = ButtonDefaults.buttonColors(containerColor = if (strong) ACCENT else PILL, contentColor = if (strong) Color.Black else Color.White),
        ) { Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) }
    }

    @Composable
    private fun RoundIcon(res: Int, description: String, onClick: () -> Unit) {
        IconButton(
            onClick = onClick, modifier = Modifier.size(52.dp).clip(CircleShape),
            colors = IconButtonDefaults.iconButtonColors(containerColor = PILL, contentColor = Color.White),
        ) { Icon(painterResource(res), contentDescription = description) }
    }

    override fun onStart() {
        super.onStart()
        SpotifyAccess.checkAccess(this)   // missing setup shows on the visualizer
        DriveEngine.acquire(this)
        SpotifyAccess.startService(this)   // the effects keep shaping Spotify while the visualizer is up
    }

    override fun onStop() {
        DriveEngine.release()
        super.onStop()
    }

    override fun onDestroy() {
        renderer.release()
        super.onDestroy()
    }

    private companion object {
        const val HIDE_AFTER_MS = 4000L
        const val RESET_WINDOW_MS = 3000L
        const val PANEL_DP = 340
        val ACCENT = Color(0xFFFF8A1F)
        val PILL = Color(0xCC1E2026)
        val DIM = Color(0xFFAAAFBE)

        fun db(x: Float) = (if (x >= 0.05f) "+" else "") + "%.1f dB".format(x)
    }
}
