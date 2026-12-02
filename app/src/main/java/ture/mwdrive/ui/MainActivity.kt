package ture.mwdrive.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ture.mwdrive.DriveState
import ture.mwdrive.VizStyle
import ture.mwdrive.audio.SpeedVolume
import ture.mwdrive.car.DashText
import androidx.compose.foundation.layout.width
import ture.mwdrive.FxSettings
import ture.mwdrive.Transport
import ture.mwdrive.setup.SelfSetupService
import ture.mwdrive.spotify.SpotifyAccess
import kotlin.math.log10

class MainActivity : ComponentActivity() {
    private var showDrive by mutableStateOf(false)
    private var showSetup by mutableStateOf(false)
    private var btDevices by mutableStateOf<List<Pair<String, String>>>(emptyList())
    /** Bumped on resume / permission results so the setup checklist re-reads the system state. */
    private var setupTick by mutableIntStateOf(0)

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        setupTick++
        loadBondedDevices()
        SpotifyAccess.startService(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DriveState.init(this)
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.RECORD_AUDIO)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) permissions.launch(wanted.toTypedArray()) else loadBondedDevices()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Color(0xFF101114), surface = Color(0xFF1A1C21))) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()) { Screen() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        SpotifyAccess.startService(this)
    }

    override fun onResume() {
        super.onResume()
        SpotifyAccess.checkAccess(this)
        setupTick++
    }

    private fun openSpotify() {
        packageManager.getLaunchIntentForPackage(SPOTIFY_PACKAGE)?.let { startActivity(it) }
    }

    @SuppressLint("MissingPermission")
    private fun loadBondedDevices() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        btDevices = adapter.bondedDevices.map { (it.name ?: it.address) to it.address }
            .sortedByDescending { it.first.contains("OBD", ignoreCase = true) }
        if (DriveState.obdAddress.value == null) {
            btDevices.firstOrNull { it.first.contains("OBDLink", ignoreCase = true) }?.let { DriveState.setObdAddress(this, it.second) }
        }
    }

    @Composable
    private fun Screen() {
        val fx by DriveState.fx.collectAsStateWithLifecycle()
        val car by DriveState.car.collectAsStateWithLifecycle()
        val obdStatus by DriveState.obdStatus.collectAsStateWithLifecycle()
        val obdAddr by DriveState.obdAddress.collectAsStateWithLifecycle()
        val sim by DriveState.sim.collectAsStateWithLifecycle()
        val settings by DriveState.settings.collectAsStateWithLifecycle()
        LaunchedEffect(settings) { DriveState.saveVolumes(this@MainActivity, settings) }
        val now by DriveState.nowPlaying.collectAsStateWithLifecycle()
        val trackAccess by DriveState.trackInfoAccess.collectAsStateWithLifecycle()
        val spotifyStatus by DriveState.spotifyStatus.collectAsStateWithLifecycle()
        val demo by DriveState.demo.collectAsStateWithLifecycle()
        val setupStatus by SelfSetupService.status.collectAsStateWithLifecycle()
        if (showDrive) {
            BackHandler { showDrive = false }
            DriveScreen(
                now.title, now.artist, now.playing,
                onPlayPause = { DriveState.transport.tryEmit(Transport.PLAY_PAUSE) },
                onSkip = { DriveState.transport.tryEmit(Transport.NEXT) },
                onExit = { showDrive = false },
            )
            return
        }

        if (setupTick < 0) return   // reading setupTick makes the checks below re-run on resume
        val checks = listOf(
            Check("Spotify installed", SpotifyAccess.isSpotifyInstalled(this), "Install Spotify from the Play Store."),
            Check("Track info access", SpotifyAccess.hasNotificationAccess(this), "Turn on MW Drive under notification access.", "Open settings") {
                SpotifyAccess.openNotificationAccessSettings(this)
            },
            effectAccessCheck(setupStatus),
            Check("Visualizer audio (optional)", SpotifyAccess.hasRecordAudio(this), "Lets the Android Auto spectrum see Spotify's audio. Nothing is recorded.", "Allow") {
                permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            },
        )
        val allOk = checks.all { it.ok }

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("MW DRIVE", color = Accent, fontWeight = FontWeight.Black, fontSize = 26.sp)

            Section("Spotify setup") {
                if (allOk && !showSetup) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("✓ All set", color = Ok, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        TextButton(onClick = { showSetup = true }) { Text("Details") }
                    }
                } else {
                    checks.forEach { CheckRow(it) }
                    if (allOk) TextButton(onClick = { showSetup = false }) { Text("Hide") }
                }
                Text(spotifyStatus, color = Dim, fontSize = 12.sp)
            }

            Section("Now playing · Spotify") {
                if (!trackAccess) {
                    Text(ture.mwdrive.car.DashText.NO_ACCESS.first, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                    Text("Track info access is off, so MW Drive can't see Spotify (even when it's playing). Turn it on in the Spotify setup card above.",
                        color = Dim, fontSize = 13.sp)
                } else
                Text(now.title, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                if (trackAccess && now.artist.isNotEmpty()) Text(now.artist.uppercase(), color = Accent, fontSize = 13.sp, letterSpacing = 2.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { DriveState.transport.tryEmit(Transport.PLAY_PAUSE) }) { Text(if (now.playing) "Pause" else "Play") }
                    OutlinedButton(onClick = { openSpotify() }, modifier = Modifier.weight(1f)) { Text("Open Spotify") }
                }
                OutlinedButton(
                    onClick = { SpotifyAccess.stopAll(this@MainActivity); finishAndRemoveTask() },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Stop MW Drive (stops running in the background)") }
            }

            Section("Music FX") {
                Text(fx.mix.label.uppercase(), color = Accent, fontWeight = FontWeight.Black, fontSize = 22.sp)
                Text("Source: ${fx.source} · ${fx.speedKmh.toInt()} km/h · ${fx.rpm.toInt()} rpm · throttle ${(fx.throttlePct * 100).toInt()}%" +
                    (if (settings.manualGearbox) " · clutch ${if (fx.mix.clutchIn) "IN" else "out"}" else "") +
                    (if (fx.obdHz > 0) " · ${"%.1f".format(fx.obdHz)} Hz" else ""), color = Dim, fontSize = 12.sp)
                Meter("Boost ${(fx.mix.boost * 100).toInt()}%", fx.mix.boost)
                Meter("Low-pass ${fx.mix.cutoffHz.toInt()} Hz", ((log10(fx.mix.cutoffHz) - log10(300f)) / (log10(20000f) - log10(300f))).coerceIn(0f, 1f))
                Meter("Volume ${"%.2f".format(fx.mix.gain)}", (fx.mix.gain / 1.4f).coerceIn(0f, 1f))
                Meter("Reverb ${(fx.mix.reverb * 100).toInt()}% (accelerating)", fx.mix.reverb.coerceIn(0f, 1f))
                Meter("Bass +${"%.1f".format(fx.mix.bassDb)} · presence +${"%.1f".format(fx.mix.presenceDb)} · air +${"%.1f".format(fx.mix.airDb)} dB", fx.mix.bassDb / 5f)
                Meter("Width ${"%.2f".format(fx.mix.width)} · drive ${"%.2f".format(fx.mix.drive)} (not applied on Spotify)", (fx.mix.width - 1f) / 0.45f)
            }

            Section("Car (OBDLink MX)") {
                Text(obdStatus, fontWeight = FontWeight.Bold)
                if (car.connected) Text("${car.speedKmh.toInt()} km/h · ${car.rpm.toInt()} rpm · throttle ${car.throttleRaw.toInt()}%", color = Dim)
                if (btDevices.isEmpty()) Text("No paired Bluetooth devices. Pair the OBDLink MX in Android settings first.", color = Dim, fontSize = 12.sp)
                btDevices.forEach { (name, addr) ->
                    val selected = addr == obdAddr
                    OutlinedButton(onClick = { DriveState.setObdAddress(this@MainActivity, if (selected) null else addr) }, modifier = Modifier.fillMaxWidth()) {
                        Text((if (selected) "● " else "○ ") + name, color = if (selected) Accent else Color.White)
                    }
                }
            }

            Section("Effects") {
                Toggle("Muffled when stopped, opens as you pull away", settings.stoppedMuffle) { DriveState.settings.value = settings.copy(stoppedMuffle = it) }
                Toggle("Crash-cam hit on hard braking", settings.brakeHit) { DriveState.settings.value = settings.copy(brakeHit = it) }
                Toggle("Full-throttle boost (bass, width, drive, builds with revs)", settings.throttleBoost) { DriveState.settings.value = settings.copy(throttleBoost = it) }
                Toggle("Kick-in riser + whoosh when you floor it", settings.kickIn) { DriveState.settings.value = settings.copy(kickIn = it) }
                Toggle("Manual gearbox (lift to shift)", settings.manualGearbox) { DriveState.settings.value = settings.copy(manualGearbox = it) }
                Toggle("Rev sweep at full throttle (a boost that climbs with RPM)", settings.throttleFilter) { DriveState.settings.value = settings.copy(throttleFilter = it) }
                Text("Sweep amount ${(settings.filterAmount * 100).toInt()}%", color = Dim, fontSize = 12.sp)
                Slider(settings.filterAmount, { DriveState.settings.value = settings.copy(filterAmount = it) })
                Text("Music level ${signedDb(settings.musicLevelDb)}", color = Dim, fontSize = 12.sp)
                Slider(settings.musicLevelDb, { DriveState.settings.value = settings.copy(musicLevelDb = it) }, valueRange = -12f..6f)
                Toggle("Reverb on the music while accelerating", settings.accelReverb) { DriveState.settings.value = settings.copy(accelReverb = it) }
                if (settings.accelReverb) {
                    Text("Reverb on a hard pull ${(settings.accelReverbAmount * 100).toInt()}%", color = Dim, fontSize = 12.sp)
                    Slider(settings.accelReverbAmount, { DriveState.settings.value = settings.copy(accelReverbAmount = it) })
                }
                Toggle("Impact sounds (shift, launch, brake, nitro)", settings.sfx) { DriveState.settings.value = settings.copy(sfx = it) }
                if (settings.sfx) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(true to "Sci-fi", false to "Cinematic").forEach { (sci, name) ->
                            val on = settings.sciFiSounds == sci
                            if (on) Button(onClick = {}, modifier = Modifier.weight(1f)) { Text(name) }
                            else OutlinedButton(onClick = { DriveState.settings.value = settings.copy(sciFiSounds = sci) }, modifier = Modifier.weight(1f)) { Text(name) }
                        }
                    }
                    Text("Impact sound volume ${(settings.sfxVolume * 100).toInt()}%", color = Dim, fontSize = 12.sp)
                    Slider(settings.sfxVolume, { DriveState.settings.value = settings.copy(sfxVolume = it) })
                }
                Text("Car screen style", color = Dim, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VizStyle.NAMES.forEachIndexed { i, name ->
                        if (settings.vizStyle == i) Button(onClick = {}, modifier = Modifier.weight(1f)) { Text(name) }
                        else OutlinedButton(onClick = { DriveState.settings.value = settings.copy(vizStyle = i) }, modifier = Modifier.weight(1f)) { Text(name) }
                    }
                }
                Toggle("Camera shake on the car screen (launch, brake, shift)", settings.cameraShake) { DriveState.settings.value = settings.copy(cameraShake = it) }
                Text("Fully open at ${settings.openSpeedKmh.toInt()} km/h", color = Dim, fontSize = 12.sp)
                Slider(settings.openSpeedKmh, { DriveState.settings.value = settings.copy(openSpeedKmh = it) }, valueRange = 10f..60f)
                Text("Hard-brake threshold ${settings.brakeThreshold.toInt()} km/h per second", color = Dim, fontSize = 12.sp)
                Slider(settings.brakeThreshold, { DriveState.settings.value = settings.copy(brakeThreshold = it) }, valueRange = 8f..30f)
            }

            Section("Volume by speed") {
                SpeedVolumeCard(settings, if (DashText.hasDriveData(fx.source)) fx.speedKmh else null)
            }

            Section("Immersion") {
                fun set(f: (FxSettings) -> FxSettings) { DriveState.settings.value = f(settings) }
                Toggle("Corners tilt the music (outside speaker louder, inside duller)", settings.cornerPan) { v -> set { it.copy(cornerPan = v) } }
                if (settings.cornerPan) {
                    Text("Corner tilt up to ${"%.1f".format(settings.cornerPanDb)} dB (needs the phone mounted; learns which way is forward as you drive)", color = Dim, fontSize = 12.sp)
                    Slider(settings.cornerPanDb, { v -> set { it.copy(cornerPanDb = v) } }, valueRange = 0f..8f)
                }
                Toggle("Rev-limiter stutter (the music chops when you bounce off the limiter)", settings.limiterStutter) { v -> set { it.copy(limiterStutter = v) } }
                if (settings.limiterStutter) {
                    Text("Chop depth ${(settings.stutterDepth * 100).toInt()}%", color = Dim, fontSize = 12.sp)
                    Slider(settings.stutterDepth, { v -> set { it.copy(stutterDepth = v) } })
                    Text("Your limiter: ${settings.limiterRpm.toInt()} rpm", color = Dim, fontSize = 12.sp)
                    Slider(settings.limiterRpm, { v -> set { it.copy(limiterRpm = (v / 50f).toInt() * 50f) } }, valueRange = 4500f..9000f)
                }
                Toggle("Full-throttle pressure (denser, pumping bass)", settings.pressure) { v -> set { it.copy(pressure = v) } }
                if (settings.pressure) {
                    Text("Pressure ${(settings.pressureAmount * 100).toInt()}%", color = Dim, fontSize = 12.sp)
                    Slider(settings.pressureAmount, { v -> set { it.copy(pressureAmount = v) } })
                }
                Toggle("Bumps and potholes (a dull thud)", settings.bumpThud) { v -> set { it.copy(bumpThud = v) } }
                Toggle("Exhaust crackle when you lift off from high revs", settings.crackle) { v -> set { it.copy(crackle = v) } }
                Toggle("Turbo spool whistle", settings.turbo) { v -> set { it.copy(turbo = v) } }
                if (settings.turbo) {
                    Text("Turbo volume ${(settings.turboVolume * 100).toInt()}%", color = Dim, fontSize = 12.sp)
                    Slider(settings.turboVolume, { v -> set { it.copy(turboVolume = v) } })
                }
                Text("Crackle, thud, turbo and the kick-in boom play as impact sounds: they follow the impact sound switch and volume above.", color = Dim, fontSize = 12.sp)
            }

            Section("Visualizer (without Android Auto)") {
                Text("The car-screen visualizer full screen on this device, at 60 fps: for a phone on the dash or an " +
                    "Android head unit that runs normal apps (it also has its own \"MW Drive Visualizer\" icon).", color = Dim, fontSize = 12.sp)
                Button(onClick = { startActivity(android.content.Intent(this@MainActivity, VisualizerActivity::class.java)) },
                    modifier = Modifier.fillMaxWidth()) { Text("Open visualizer") }
            }

            Section("Test drive (no car needed)") {
                Toggle("Demo drive (loops a scripted drive)", demo) { DriveState.demo.value = it }
                Text("Watch the effects and the Android Auto dashboard while parked: launch, shifts, hard brake, stop. " +
                    "Switches itself off if the car really moves.", color = Dim, fontSize = 12.sp)
                Text("Pedals, paddle shifters and gauges driving a simulated car. Overrides OBD and the demo while open.", color = Dim, fontSize = 12.sp)
                Button(onClick = { showDrive = true }, modifier = Modifier.fillMaxWidth()) { Text("Start test drive") }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    /**
     * Effect access (DUMP): set up on the phone itself through Wireless debugging. Needs Developer options
     * (tap Build number 7 times) and Wi-Fi; the code goes into MW Drive's notification, so notifications must be on.
     */
    private fun effectAccessCheck(setupStatus: String?): Check {
        val ok = SpotifyAccess.hasDump(this)
        val notifOk = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return when {
            ok || setupStatus != null && !ok && setupStatus.startsWith("Waiting") -> Check(
                "Effect access", ok, setupStatus ?: "", "Open Wireless debugging",
            ) { SelfSetupService.openWirelessDebugging(this) }
            !SelfSetupService.developerOptionsOn(this) -> Check(
                "Effect access", false,
                "One-time setup, no PC needed. First turn on Developer options: in About phone, tap \"Build number\" 7 times, then come back here.",
                "About phone",
            ) { SelfSetupService.openAboutPhone(this) }
            !notifOk -> Check("Effect access", false, "Allow MW Drive's notifications first: the pairing code is typed into one.", "Allow") {
                permissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
            else -> Check(
                "Effect access", false,
                setupStatus ?: ("One-time setup, no PC needed (on Wi-Fi): tap Set up, turn on Wireless debugging, tap " +
                    "\"Pair device with pairing code\" and type the code into the MW Drive notification."),
                "Set up",
            ) { SelfSetupService.begin(this) }
        }
    }

    private class Check(val label: String, val ok: Boolean, val hint: String, val action: String? = null, val onFix: (() -> Unit)? = null)

    @Composable
    private fun CheckRow(c: Check) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (c.ok) "✓" else "✗", color = if (c.ok) Ok else Bad, fontWeight = FontWeight.Black, fontSize = 18.sp)
                Text(c.label, Modifier.weight(1f).padding(start = 10.dp), fontSize = 14.sp)
                if (!c.ok && c.onFix != null) TextButton(onClick = c.onFix) { Text(c.action ?: "Fix") }
            }
            if (!c.ok) Text(
                c.hint, color = Dim, fontSize = 12.sp, modifier = Modifier.padding(start = 28.dp),
                fontFamily = if (c.hint.contains("adb ")) FontFamily.Monospace else FontFamily.Default,
            )
        }
    }

    /**
     * Calibrate how loud the music is at each speed: a slider per speed point, or (driving / test drive) nudge
     * it right where you are with Louder / Quieter here. The curve is drawn with a marker at the current speed.
     */
    @Composable
    private fun SpeedVolumeCard(settings: FxSettings, speedKmh: Float?) {
        fun set(c: List<Float>) { DriveState.settings.value = settings.copy(speedCurve = c) }
        val curve = settings.speedCurve
        Toggle("Change the volume with speed (road noise)", settings.speedVolume) { DriveState.settings.value = settings.copy(speedVolume = it) }
        if (!settings.speedVolume) return
        Text("How much louder (or quieter) the music is at each speed, on top of the music level. Calibrate it while " +
            "driving, or in the test drive (it has the same buttons): when it's too quiet or too loud at a speed, tap " +
            "Louder / Quieter there.", color = Dim, fontSize = 12.sp)
        SpeedCurveGraph(curve, speedKmh)
        if (speedKmh != null) {
            Text("Now: ${speedKmh.toInt()} km/h → ${signedDb(SpeedVolume.dbAt(curve, speedKmh))}", fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { set(SpeedVolume.nudge(curve, speedKmh, -1f)) }, modifier = Modifier.weight(1f)) { Text("Quieter here") }
                Button(onClick = { set(SpeedVolume.nudge(curve, speedKmh, 1f)) }, modifier = Modifier.weight(1f)) { Text("Louder here") }
            }
        } else {
            Text("Drive (or start the demo) to calibrate at your current speed, or use the test drive's buttons.", color = Dim, fontSize = 12.sp)
        }
        SpeedVolume.SPEEDS.forEachIndexed { i, v ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${v.toInt()} km/h", Modifier.width(64.dp), fontSize = 12.sp, color = Dim)
                Slider(curve[i], { db -> set(curve.toMutableList().also { it[i] = Math.round(db * 2f) / 2f }) },
                    valueRange = SpeedVolume.MIN_DB..SpeedVolume.MAX_DB, modifier = Modifier.weight(1f))
                Text(signedDb(curve[i]), Modifier.width(58.dp), fontSize = 12.sp)
            }
        }
        TextButton(onClick = { set(SpeedVolume.DEFAULT) }) { Text("Reset to default") }
    }

    /** The curve: dB (up) against speed (across), with the current speed marked. */
    @Composable
    private fun SpeedCurveGraph(curve: List<Float>, speedKmh: Float?) {
        androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(110.dp)) {
            val maxV = SpeedVolume.SPEEDS.last()
            fun x(v: Float) = v / maxV * size.width
            fun y(db: Float) = size.height * (1f - (db - SpeedVolume.MIN_DB) / (SpeedVolume.MAX_DB - SpeedVolume.MIN_DB))
            drawLine(Color(0xFF2A2D34), androidx.compose.ui.geometry.Offset(0f, y(0f)), androidx.compose.ui.geometry.Offset(size.width, y(0f)), 2f)
            val path = androidx.compose.ui.graphics.Path()
            SpeedVolume.SPEEDS.forEachIndexed { i, v -> if (i == 0) path.moveTo(x(v), y(curve[i])) else path.lineTo(x(v), y(curve[i])) }
            drawPath(path, Accent, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 5f))
            SpeedVolume.SPEEDS.forEachIndexed { i, v -> drawCircle(Accent, 7f, androidx.compose.ui.geometry.Offset(x(v), y(curve[i]))) }
            if (speedKmh != null) {
                val sx = x(speedKmh.coerceIn(0f, maxV))
                drawLine(Color.White, androidx.compose.ui.geometry.Offset(sx, 0f), androidx.compose.ui.geometry.Offset(sx, size.height), 2f)
                drawCircle(Color.White, 9f, androidx.compose.ui.geometry.Offset(sx, y(SpeedVolume.dbAt(curve, speedKmh))))
            }
        }
    }

    @Composable
    private fun Section(title: String, content: @Composable () -> Unit) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title.uppercase(), color = Dim, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.Bold)
                content()
            }
        }
    }

    @Composable
    private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), fontSize = 14.sp)
            Switch(value, onChange)
        }
    }

    @Composable
    private fun Meter(label: String, frac: Float) {
        Column {
            Text(label, fontSize = 12.sp, color = Dim)
            Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xFF2A2D34))) {
                Box(Modifier.fillMaxWidth(frac.coerceIn(0f, 1f)).height(8.dp).background(Accent))
            }
        }
    }

    private companion object {
        val Accent = Color(0xFFFF8A1F)
        val Dim = Color(0xFF9AA0AA)
        val Ok = Color(0xFF4ADE80)
        val Bad = Color(0xFFE5383B)
        const val SPOTIFY_PACKAGE = "com.spotify.music"
    }
}

private fun signedDb(db: Float): String = (if (db >= 0.05f) "+" else "") + "%.1f dB".format(db)
