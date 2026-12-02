package ture.mwdrive.ui

import ture.mwdrive.demo.SimCar
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ture.mwdrive.DriveState
import ture.mwdrive.audio.SpeedVolume
import kotlin.math.cos
import kotlin.math.sin

private val Accent = Color(0xFFFF8A1F)
private val Dim = Color(0xFF9AA0AA)
private val Track = Color(0xFF2A2D34)
private val Red = Color(0xFFE5383B)
private val Clutch = Color(0xFF5EC8FF)

private data class Dash(val kmh: Float = 0f, val rpm: Float = 850f, val gear: Int = 1, val gas: Float = 0f, val brake: Float = 0f, val auto: Boolean = true, val clutch: Boolean = false)

/** Full-screen test drive: pedals, paddles, gauges. Feeds DriveState.sim at ~30 Hz. */
@Composable
fun DriveScreen(nowTitle: String, nowArtist: String, playing: Boolean, onPlayPause: () -> Unit, onSkip: () -> Unit, onExit: () -> Unit) {
    val car = remember { SimCar() }
    var dash by remember { mutableStateOf(Dash()) }
    var shiftsSeen by remember { mutableIntStateOf(0) }
    val haptics = LocalHapticFeedback.current
    val fx by DriveState.fx.collectAsStateWithLifecycle()

    DisposableEffect(Unit) {
        DriveState.sim.value = DriveState.sim.value.copy(enabled = true, speedKmh = 0f, throttlePct = 0f, rpm = 850f)
        onDispose { DriveState.sim.value = DriveState.sim.value.copy(enabled = false, speedKmh = 0f, throttlePct = 0f) }
    }
    LaunchedEffect(Unit) {
        var last = withFrameNanos { it }
        var sincePublish = 0.0
        while (true) {
            withFrameNanos { now ->
                val dt = ((now - last) / 1e9).coerceIn(0.0, 0.05); last = now
                car.step(dt)
                sincePublish += dt
                if (sincePublish >= 0.033) {   // ~30 Hz to the engine (was 10 Hz)
                    sincePublish = 0.0
                    DriveState.sim.value = DriveState.sim.value.copy(
                        enabled = true, speedKmh = car.kmh.toFloat(), throttlePct = car.throttle.toFloat(), rpm = car.rpm.toFloat(),
                    )
                }
                if (car.shifts != shiftsSeen) { shiftsSeen = car.shifts; haptics.performHapticFeedback(HapticFeedbackType.LongPress) }
                dash = Dash(car.kmh.toFloat(), car.rpm.toFloat(), car.gear, car.throttle.toFloat(), car.brake.toFloat(), car.auto, car.clutchIn)
            }
        }
    }

    CompositionLocalProvider(LocalContentColor provides Color.White) {
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onExit) { Text("Exit") }
            Column(Modifier.weight(1f)) {
                Text(nowTitle, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1)
                if (nowArtist.isNotEmpty()) Text(nowArtist.uppercase(), color = Accent, fontSize = 11.sp, letterSpacing = 2.sp, maxLines = 1)
            }
            OutlinedButton(onClick = onPlayPause) { Text(if (playing) "❚❚" else "▶") }
            OutlinedButton(onClick = onSkip) { Text("⏭") }
        }

        // volume by speed: calibrate right here at the simulated speed (saved like the setting on the main screen)
        val settings by DriveState.settings.collectAsStateWithLifecycle()
        if (settings.speedVolume) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val db = SpeedVolume.dbAt(settings.speedCurve, dash.kmh)
            Text("Volume at ${dash.kmh.toInt()} km/h: ${if (db >= 0.05f) "+" else ""}${"%.1f".format(db)} dB", Modifier.weight(1f), fontSize = 13.sp)
            OutlinedButton(onClick = { DriveState.settings.value = settings.copy(speedCurve = SpeedVolume.nudge(settings.speedCurve, dash.kmh, -1f)) }) { Text("Quieter") }
            OutlinedButton(onClick = { DriveState.settings.value = settings.copy(speedCurve = SpeedVolume.nudge(settings.speedCurve, dash.kmh, 1f)) }) { Text("Louder") }
        }

        // FX state banner
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFF1A1C21)).padding(12.dp)) {
            Text(fx.mix.label.uppercase(), color = Accent, fontWeight = FontWeight.Black, fontSize = 24.sp)
            Text("clutch ${if (fx.mix.clutchIn) "IN (detected)" else "out"}" + (if (fx.mix.blip > 0.05f) " · blip ${(fx.mix.blip * 100).toInt()}%" else ""),
                color = if (fx.mix.clutchIn) Clutch else Dim, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Text("low-pass ${fx.mix.cutoffHz.toInt()} Hz · Q ${"%.1f".format(fx.mix.resonance)} · high-pass ${fx.mix.highpassHz.toInt()} Hz · width ${"%.2f".format(fx.mix.width)}", color = Dim, fontSize = 11.sp)
            Spacer(Modifier.height(6.dp))
            Bar(fx.mix.boost, Brush.horizontalGradient(listOf(Accent, Red)))
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Gauge(dash.rpm / 1000f, 8f, redFrom = 6.8f, big = "%.1f".format(dash.rpm / 1000f), small = "×1000 RPM", modifier = Modifier.weight(1f))
            Gauge(dash.kmh, 260f, redFrom = null, big = dash.kmh.toInt().toString(), small = "KM/H", modifier = Modifier.weight(1f))
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Paddle("−", Modifier.weight(1f)) { car.auto = false; if (car.clutchIn) car.selectGear(car.gear - 1) else car.shiftDown() }
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                Text(dash.gear.toString(), fontSize = 54.sp, fontWeight = FontWeight.Black, color = if (dash.rpm > 6300) Red else Color.White)
                val modeLabel = if (dash.auto) "AUTO" else "MANUAL"
                Text(modeLabel, color = Accent, fontSize = 12.sp, letterSpacing = 2.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).border(1.dp, Accent, RoundedCornerShape(6.dp))
                        .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(); car.auto = !car.auto } }.padding(horizontal = 10.dp, vertical = 4.dp))
            }
            Paddle("+", Modifier.weight(1f)) { car.auto = false; if (car.clutchIn) car.selectGear(car.gear + 1) else car.shiftUp() }
        }

        Spacer(Modifier.weight(1f))
        Text("Press lower on a pedal to push harder. Floor the gas to kick in; stamp the brake at speed for a hit. " +
            "Rev match: hold CLUTCH, blip the gas, tap −, let go.", color = Dim, fontSize = 11.sp)
        Row(Modifier.fillMaxWidth().height(250.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
            // clutch: held = down (engine free of the wheels: blips rev it, −/+ change gear instantly); MANUAL while used
            Pedal("CLUTCH", if (dash.clutch) 1f else 0f, Clutch, Modifier.weight(0.9f).fillMaxHeight(0.72f)) { lvl ->
                val down = lvl > 0f
                if (down) car.auto = false
                car.clutchIn = down
            }
            Pedal("BRAKE", dash.brake, Red, Modifier.weight(1.1f).fillMaxHeight(0.72f)) { car.brakeTarget = it.toDouble() }
            Pedal("GAS", dash.gas, Accent, Modifier.weight(1f).fillMaxHeight()) { car.gasTarget = it.toDouble() }
        }
    }
    }
}

@Composable
private fun Pedal(label: String, level: Float, color: Color, modifier: Modifier, onLevel: (Float) -> Unit) {
    Box(
        modifier.clip(RoundedCornerShape(14.dp)).background(Color(0xFF1A1C21)).border(2.dp, color.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
            .pointerInput(Unit) {
                fun at(y: Float) = (0.3f + 0.7f * (y / size.height)).coerceIn(0.3f, 1f)
                awaitEachGesture {
                    val down = awaitFirstDown()
                    onLevel(at(down.position.y))
                    while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        onLevel(at(c.position.y)); c.consume()
                    }
                    onLevel(0f)
                }
            },
    ) {
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(level).background(color.copy(alpha = 0.35f)))
        PedalGrip()
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, fontWeight = FontWeight.Black, letterSpacing = 3.sp, fontSize = 16.sp)
            Text("${(level * 100).toInt()}%", color = Dim, fontSize = 12.sp)
        }
    }
}

@Composable
private fun BoxScope.PedalGrip() {
    Canvas(Modifier.matchParentSize().padding(horizontal = 18.dp, vertical = 14.dp)) {
        val n = 9
        for (i in 0 until n) {
            val y = size.height * (i + 0.5f) / n
            drawLine(Color.White.copy(alpha = 0.07f), Offset(0f, y), Offset(size.width, y), strokeWidth = 6f, cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun Paddle(text: String, modifier: Modifier, onTap: () -> Unit) {
    Button(onClick = onTap, modifier = modifier.height(64.dp), shape = RoundedCornerShape(12.dp)) { Text(text, fontSize = 28.sp, fontWeight = FontWeight.Black, color = Color(0xFF101114)) }
}

@Composable
private fun Bar(frac: Float, brush: Brush) {
    Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Track)) {
        Box(Modifier.fillMaxWidth(frac.coerceIn(0f, 1f)).height(8.dp).background(brush))
    }
}

@Composable
private fun Gauge(value: Float, max: Float, redFrom: Float?, big: String, small: String, modifier: Modifier) {
    Box(modifier.aspectRatio(1f), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.minDimension * 0.07f
            val inset = w / 2 + 4f
            val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
            val tl = Offset(inset, inset)
            drawArc(Track, 135f, 270f, false, tl, arcSize, style = Stroke(w, cap = StrokeCap.Round))
            redFrom?.let { drawArc(Red.copy(alpha = 0.7f), 135f + 270f * it / max, 270f * (1 - it / max), false, tl, arcSize, style = Stroke(w)) }
            val frac = (value / max).coerceIn(0f, 1f)
            drawArc(Accent, 135f, 270f * frac, false, tl, arcSize, style = Stroke(w, cap = StrokeCap.Round))
            // ticks
            val c = center; val r = arcSize.width / 2
            val ticks = if (max <= 10f) max.toInt() else (max / 20f).toInt()
            for (i in 0..ticks) {
                val a = Math.toRadians((135.0 + 270.0 * i / ticks))
                val o = Offset(c.x + (r - w) * cos(a).toFloat(), c.y + (r - w) * sin(a).toFloat())
                val ii = Offset(c.x + (r - w * 1.8f) * cos(a).toFloat(), c.y + (r - w * 1.8f) * sin(a).toFloat())
                drawLine(Dim.copy(alpha = 0.6f), ii, o, strokeWidth = 3f)
            }
            val a = Math.toRadians(135.0 + 270.0 * frac)
            drawLine(Color.White, c, Offset(c.x + r * 0.78f * cos(a).toFloat(), c.y + r * 0.78f * sin(a).toFloat()), strokeWidth = 6f, cap = StrokeCap.Round)
            drawCircle(Color.White, radius = w * 0.6f, center = c)
        }
        Column(Modifier.padding(top = 70.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(big, fontSize = 26.sp, fontWeight = FontWeight.Black)
            Text(small, fontSize = 10.sp, color = Dim, letterSpacing = 1.sp)
        }
    }
}

