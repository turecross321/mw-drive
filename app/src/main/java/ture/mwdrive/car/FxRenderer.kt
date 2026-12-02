package ture.mwdrive.car

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import ture.mwdrive.DriveState
import ture.mwdrive.FxDebug
import ture.mwdrive.VizStyle
import ture.mwdrive.audio.FxTelemetry
import ture.mwdrive.audio.Spectrum
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The MW Drive dashboard on the Android Auto surface, drawn on its own thread. No technical text: big friendly
 * words, pictures for the pedals / engine / G-force, and an NCS-style song visualizer in the middle (album cover,
 * rainbow spectrum ring, multicolour particles).
 *
 * Safety (Android Auto driver-distraction rules): the full show (ring dancing to the beat, bass pulses, bursts,
 * fast colour cycling, dense particles) only runs when the car is stopped (OBD / test drive / demo says
 * < 3 km/h). While moving it stays colourful but smooth: slow colour drift, heavily smoothed ring, no beat sync,
 * fewer particles. The two cross-fade over ~1 s. Frames follow the display vsync (GPU) for even motion.
 */
/**
 * [targetFps]: Android Auto streams the car screen at 30 fps, so that's the default; the in-app visualizer
 * (a phone or an Android head unit drawing its own screen) runs at 60.
 */
class FxRenderer(context: Context, targetFps: Int = CAR_FPS) : SurfaceCallback {
    // Frame rate: [targetFps] when the phone keeps up; when frames take too long (a hot, throttled phone) it drops to
    // CAR_FPS so motion stays even instead of stuttering, and climbs back when there's room again.
    private val fullBudgetNs = 1e9f / targetFps
    private val slowBudgetNs = 1e9f / minOf(targetFps, CAR_FPS)
    private var frameBudgetNs = fullBudgetNs
    private var drawAvgNs = 0f
    private val lock = Any()
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private val visible = Rect()
    // display priority (like Android's own render thread): the scheduler keeps it on the fast cores, else frames crawl
    private val thread = HandlerThread("mw-fx-render", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private var running = false

    // Android's Visualizer delivers separate 1024-sample snapshots (~20/s), not a continuous stream: analyse
    // exactly the latest snapshot (n = 1024, no delay) so two unrelated snapshots are never spliced together.
    private val spectrum = Spectrum(n = 1024, fMin = 60.0)
    private val ring = RingBands(64)
    private val particles = ParticleField(capacity = 400)
    private val g = GForce()
    private val shake = CameraShake()
    private var stoppedMode = false
    private var lastFrameNs = 0L
    private var hue = 0f
    private var shownTint = FxColors.ORANGE
    // G-force moves the whole visualizer on a spring (overshoots a little, then settles)
    private var leanX = 0f
    private var leanY = 0f
    private var leanVx = 0f
    private var leanVy = 0f
    private var lastFx: FxDebug? = null

    // --- sensors (lateral G estimate); callbacks run on the render thread
    private val sensors = context.getSystemService(SensorManager::class.java)
    private var sensorsOn = false
    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            when (e.sensor.type) {
                Sensor.TYPE_GRAVITY -> g.onGravity(e.values[0], e.values[1], e.values[2])
                Sensor.TYPE_LINEAR_ACCELERATION -> g.onLinearAccel(e.values[0], e.values[1], e.values[2])
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    // Frames are driven by the phone's vsync (Choreographer on the render thread) so they're evenly spaced, but
    // only every Nth vsync is drawn: Android Auto streams the car screen at CAR_FPS (30; the Pixel's panel runs at
    // 90), so drawing faster is invisible and only costs GPU and battery. N is measured, not assumed (60/90/120 Hz).
    private var choreographer: android.view.Choreographer? = null
    private var vsyncs = 0
    private var lastVsyncNs = 0L
    private var vsyncNs = 11_111_111f   // measured refresh interval (EMA)
    private val frame = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            choreographer?.postFrameCallback(this)
            if (lastVsyncNs != 0L) {
                val d = (frameTimeNanos - lastVsyncNs).toFloat()
                if (d in 4e6f..60e6f) vsyncNs += (d - vsyncNs) * 0.05f
            }
            lastVsyncNs = frameTimeNanos
            // whole refreshes per frame, never fewer frames than the target (90 Hz + 60 target = every refresh)
            val every = (frameBudgetNs / vsyncNs + 0.1f).toInt().coerceAtLeast(1)
            if (vsyncs++ % every != 0) return
            draw()
        }
    }

    private fun startFrames() {
        if (running) return
        running = true
        val ch = choreographer ?: android.view.Choreographer.getInstance().also { choreographer = it }
        ch.postFrameCallback(frame)
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        // the same surface again (a SurfaceView reports every size change): just take the new size. Probing it
        // again would fail, because our own GPU canvas is already connected to it.
        val same = synchronized(lock) { surface != null && surface === surfaceContainer.surface }
        synchronized(lock) {
            surface = surfaceContainer.surface
            if (!same) gpu = false   // until this surface has been probed (a frame could run before the probe below)
            width = surfaceContainer.width; height = surfaceContainer.height
            if (visible.isEmpty) visible.set(0, 0, width, height)
        }
        if (same) return
        handler.post {
            // decide once per surface: GPU when the surface is provably free, else the CPU (see SurfaceProbe)
            val s = synchronized(lock) { surface }
            gpu = s != null && runCatching { SurfaceProbe.gpuUsable(s) }.getOrDefault(false)
            android.util.Log.i("FxRenderer", "drawing with the ${if (gpu) "GPU" else "CPU"}")
            startSensors()
            startFrames()
        }
    }

    /** True: draw with the GPU canvas, everything at full resolution. False: CPU canvas + half-res glow layer. */
    @Volatile private var gpu = false

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        android.util.Log.d("FxLayout", "visible $visibleArea surface ${width}x$height full=${DashLayout.fullScreen}")
        synchronized(lock) { visible.set(visibleArea); visibleReported = true }
    }

    /** The host has told us a visible area (until then [visible] is just the whole surface, a guess). */
    private var visibleReported = false

    override fun onStableAreaChanged(stableArea: Rect) {
        android.util.Log.d("FxLayout", "stable $stableArea surface ${width}x$height full=${DashLayout.fullScreen}")
    }

    private val shownArea = RectF()
    private val targetArea = RectF()
    private var lastAreaNs = 0L

    /**
     * Where to lay out. Panel mode: the visible area (clear of the info pane). Full screen: the visible area too,
     * because in split screen the rest of the surface sits under another app's card; only a thin margin the
     * host keeps reserving for the (hidden) button column is reclaimed. Changes glide instead of jumping.
     */
    private fun layoutArea(): RectF {
        val w = width.toFloat(); val h = height.toFloat()
        val v = RectF(visible)
        if (v.isEmpty) v.set(0f, 0f, w, h)
        if (DashLayout.fullScreen) {
            val mx = w * RECLAIM; val my = h * RECLAIM
            if (v.left in 0.5f..mx) v.left = 0f
            if (w - v.right in 0.5f..mx) v.right = w
            if (v.top in 0.5f..my) v.top = 0f
            if (h - v.bottom in 0.5f..my) v.bottom = h
            keepWidest(v)
        }
        targetArea.set(v)
        val now = System.nanoTime()
        if (shownArea.isEmpty || lastAreaNs == 0L) shownArea.set(v)
        else {
            val k = 1f - exp(-((now - lastAreaNs) / 1e9f) / 0.09f)
            shownArea.set(
                shownArea.left + (v.left - shownArea.left) * k, shownArea.top + (v.top - shownArea.top) * k,
                shownArea.right + (v.right - shownArea.right) * k, shownArea.bottom + (v.bottom - shownArea.bottom) * k,
            )
            if (kotlin.math.abs(shownArea.left - v.left) + kotlin.math.abs(shownArea.right - v.right) +
                kotlin.math.abs(shownArea.top - v.top) + kotlin.math.abs(shownArea.bottom - v.bottom) < 2f) shownArea.set(v)
        }
        lastAreaNs = now
        return RectF(shownArea)
    }

    /**
     * Full screen keeps one size: showing the buttons makes the host report a smaller visible area (in split screen
     * the button column on the right can't be reclaimed above, since beyond it is another app's card), so the widest
     * area reported for this surface size is kept. A big shrink is a real layout change and is followed.
     */
    private fun keepWidest(v: RectF) {
        if (!visibleReported) return
        val key = width.toLong() * 100_000L + height
        val seen = WIDEST[key]
        val shrink = if (seen == null) 0f else maxOf(seen.width() - v.width(), seen.height() - v.height())
        if (seen == null || shrink > maxOf(width, height) * BIG_SHRINK) { WIDEST[key] = RectF(v); return }
        seen.union(v)
        v.set(seen)
    }

    /** A tap on the visualizer brings the hidden full-screen controls back. */
    override fun onClick(x: Float, y: Float) { android.util.Log.d("FxTouch", "click $x,$y"); DashLayout.surfaceTapped() }
    override fun onScroll(distanceX: Float, distanceY: Float) { android.util.Log.d("FxTouch", "scroll"); DashLayout.surfaceTapped() }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        synchronized(lock) { surface = null }
        handler.post { running = false; choreographer?.removeFrameCallback(frame); stopSensors() }
    }

    fun release() {
        synchronized(lock) { surface = null }
        handler.removeCallbacksAndMessages(null)
        running = false
        stopSensors()
        thread.quitSafely()
    }

    private fun startSensors() {
        val sm = sensors ?: return
        if (sensorsOn) return
        val lin = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) ?: return
        sm.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME, handler) }
        sm.registerListener(sensorListener, lin, SensorManager.SENSOR_DELAY_GAME, handler)
        sensorsOn = true
    }

    private fun stopSensors() {
        if (!sensorsOn) return
        runCatching { sensors?.unregisterListener(sensorListener) }
        sensorsOn = false
    }

    // When the app process is killed while drawing (e.g. a reinstall while Android Auto is open), the car host
    // keeps the dead process attached to the surface and every lockCanvas() fails with "already connected".
    // The app can't undo that (re-registering or swapping templates gets the same surface back): switching to
    // another app in Android Auto and back fixes it. Logged once so it's easy to spot.
    private var lockFails = 0

    // per-section timing (logged with FxPerf): where a frame's time goes
    private val secSum = LongArray(SEC_NAMES.size)
    private var secT = 0L
    private fun sec(i: Int) { val t = System.nanoTime(); secSum[i] += t - secT; secT = t }

    private fun lockFailed(e: Throwable) {
        if (lockFails++ == 0) android.util.Log.w("FxRenderer", "lockCanvas failed (stale car surface? switch apps in Android Auto and back): $e")
    }

    private fun draw() {
        synchronized(lock) {
            val s = surface ?: return
            if (!s.isValid) return
            // GPU canvas only after SurfaceProbe proved the surface free: lockHardwareCanvas() aborts the
            // whole process on a stale surface, lockCanvas() just throws.
            val t0 = System.nanoTime()
            val c = runCatching { if (gpu) s.lockHardwareCanvas() else s.lockCanvas(null) }.onFailure { lockFailed(it) }.getOrNull() ?: return
            lockFails = 0
            val area = layoutArea()
            secT = t0
            try { render(c, area) } finally { sec(6); runCatching { s.unlockCanvasAndPost(c) } }
            sec(7)
            val t1 = System.nanoTime()
            drawAvgNs += ((t1 - t0) - drawAvgNs) * 0.05f
            if (frameBudgetNs == fullBudgetNs && drawAvgNs > fullBudgetNs * 0.8f && fullBudgetNs < slowBudgetNs) {
                frameBudgetNs = slowBudgetNs; android.util.Log.i("FxPerf", "frames too slow (${"%.1f".format(drawAvgNs / 1e6)} ms): ${CAR_FPS} fps")
            } else if (frameBudgetNs == slowBudgetNs && drawAvgNs < fullBudgetNs * 0.45f && fullBudgetNs < slowBudgetNs) {
                frameBudgetNs = fullBudgetNs; android.util.Log.i("FxPerf", "room again (${"%.1f".format(drawAvgNs / 1e6)} ms): full rate")
            }
            perfNs += t1 - t0; perfN++
            if (perfMax < t1 - t0) perfMax = t1 - t0
            if (perfPrev != 0L) {
                val gap = t0 - perfPrev
                if (gap > perfGapMax) perfGapMax = gap
                if (gap > frameBudgetNs * 1.5f) perfJank++   // a frame came round more than half a frame late
            }
            perfPrev = t0
            if (perfLast == 0L) perfLast = t0
            if (t0 - perfLast > 3_000_000_000L) {
                android.util.Log.d("FxPerf", "${if (gpu) "GPU" else "CPU"} ${width}x$height " +
                    "${"%.1f".format(perfN / ((t0 - perfLast) / 1e9))} fps, draw avg ${"%.1f".format(perfNs / perfN / 1e6)} max ${"%.1f".format(perfMax / 1e6)} ms, " +
                    "worst gap ${"%.1f".format(perfGapMax / 1e6)} ms, $perfJank slow frames | " +
                    SEC_NAMES.indices.joinToString(" ") { "${SEC_NAMES[it]} ${"%.1f".format(secSum[it] / perfN.coerceAtLeast(1) / 1e6)}" })
                secSum.fill(0)
                perfLast = t0; perfNs = 0; perfN = 0; perfMax = 0; perfGapMax = 0; perfJank = 0
            }
        }
    }

    private fun render(c: Canvas, area: RectF) {
        val fx = DriveState.fx.value
        val mix = fx.mix
        val tel = FxTelemetry
        val car = DriveState.car.value
        val live = DashText.hasDriveData(fx.source)
        stoppedMode = live && fx.speedKmh < 3f

        // --- timing
        val nowNs = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0.033f else ((nowNs - lastFrameNs) / 1e9f).coerceIn(0f, 0.1f)
        lastFrameNs = nowNs

        // --- G-force (speed derivative + phone sensors)
        if (fx !== lastFx) { lastFx = fx; if (live) g.onSpeed(fx.speedKmh, SystemClock.elapsedRealtimeNanos() / 1e9) }
        g.step(dt, live)

        // --- music
        // go by the sound itself, not Spotify's reported state: Spotify can sit on "buffering" for minutes
        // while its audio plays fine, and that left the ring frozen
        val hasAudio = nowNs - tel.lastSoundNanos < 300_000_000L
        spectrum.update(tel.ring, tel.writePos, 0, tel.sampleRate, hasAudio)
        val full = particles.full
        ring.update(spectrum.bandsDb, hasAudio, full, dt)
        val energy = if (hasAudio) ParticleField.energyOf(spectrum.bands) else AudioEnergy()
        trackSong(dt)
        trackPalette(dt)

        // --- colours: rainbow that drifts slowly while moving, faster (and jumps on beats) when stopped
        hue = (hue + dt * (8f + 40f * full) + particles.pulse * 25f * full) % 360f
        shownTint = FxColors.lerp(shownTint, FxColors.stateTint(mix.label), 0.2f)

        val braking = mix.label.contains("brake", ignoreCase = true)
        val inputs = FieldInputs(
            throttle = if (live) fx.throttlePct else 0f,
            speedKmh = if (live) fx.speedKmh * VIS_SPEED else 0f,   // looks: on the 300 km/h scale
            rpmNorm = if (live) ((fx.rpm - 800f) / 5800f).coerceIn(0f, 1f) else 0f,
            braking = braking,
            shifting = mix.gearEvents != lastGearEvents,   // one-frame pulse per gear change -> shockwave
            stopped = stoppedMode,
        )

        // --- layout
        val w = area.width(); val h = area.height()
        if (w < 80 || h < 80) { c.drawColor(bgColor()); return }
        val pad = min(w, h) * 0.04f
        val a = RectF(area.left + pad, area.top + pad, area.right - pad, area.bottom - pad)
        val titleSize = (a.height() * 0.085f).coerceIn(22f, 72f)
        val vizTop = a.top + titleSize * 0.4f
        val newStyle = DriveState.settings.value.vizStyle
        if (newStyle != style && styleSeen) styleLabelT = 0f
        styleSeen = true
        style = newStyle
        // Orb on a wide screen: cover tile + song on the left, the orb on the right (like the NCS layout)
        val orbWide = style == VizStyle.ORB && a.width() > a.height() * 1.25f
        val vizBottom = if (orbWide) a.bottom - titleSize * 0.4f else a.bottom - titleSize * 1.9f
        val rr = (if (orbWide) min(a.width() * 0.34f, vizBottom - vizTop) * 0.45f
            else min(a.width(), vizBottom - vizTop) * 0.24f).coerceAtLeast(20f)

        // G-force pushes the visualizer around like it has weight: back when you speed up, forward when
        // you brake, sideways in corners. Spring + damping so it swings and settles instead of sliding.
        val tx = (g.lateral / GForce.MAX_G).coerceIn(-1.5f, 1.5f) * rr * 0.9f
        val ty = (g.longitudinal / GForce.MAX_G).coerceIn(-1.5f, 1.5f) * rr * 0.9f
        val stiff = 60f; val damp = 9f
        leanVx += ((tx - leanX) * stiff - leanVx * damp) * dt; leanX += leanVx * dt
        leanVy += ((ty - leanY) * stiff - leanVy * damp) * dt; leanY += leanVy * dt
        // full screen: centre on the whole screen (the hidden-controls button doesn't count)
        val centreX = if (orbWide) a.left + a.width() * 0.65f else a.centerX()
        // camera shake on launch / hard brake / gear change / nitro (visualizer only: the HUD stays steady)
        if (lastLaunchEvents < 0) { lastLaunchEvents = mix.launchEvents; lastBrakeEvents = mix.brakeEvents; lastNitroEvents = mix.nitroEvents }
        if (mix.launchEvents != lastLaunchEvents) { shake.add(CameraShake.LAUNCH); orbHit(1f) }
        if (mix.brakeEvents != lastBrakeEvents) { shake.add(CameraShake.BRAKE); orbHit(0.7f) }
        if (mix.nitroEvents != lastNitroEvents) { shake.add(CameraShake.NITRO); orbHit(0.8f) }
        if (inputs.shifting) { shake.add(CameraShake.SHIFT); orbHit(0.6f) }
        if (braking) shake.hold(CameraShake.BRAKE_HOLD)
        lastLaunchEvents = mix.launchEvents; lastBrakeEvents = mix.brakeEvents; lastNitroEvents = mix.nitroEvents
        shake.step(dt, moving = !stoppedMode, enabled = DriveState.settings.value.cameraShake)
        val shakeScale = min(w, h)
        // revving: how hard (0..1), a fine engine tremble, and a "pop" when you lift off.
        // Standing still the revs alone say it; driving it's revs x pedal (or a rev-match blip), so it builds as
        // you rev up and stays quiet while cruising off the gas.
        val revNow = when {
            !live -> 0f
            fx.speedKmh < 3f -> ((fx.rpm - 1100f) / 3600f).coerceIn(0f, 1f)
            else -> ((fx.rpm - 1500f) / 4500f).coerceIn(0f, 1f) *
                maxOf(fx.throttlePct, mix.blip).coerceIn(0f, 1f).let { sqrt(it) }
        }
        revStill += (revNow - revStill) * (1f - exp(-dt / (if (revNow > revStill) 0.06f else 0.18f)))
        revPeak = maxOf(revPeak * exp(-dt / 0.35f), revNow)
        if (revPeak > 0.45f && revPeak - revNow > 0.3f && popAge > 0.5f) {
            popAge = 0f; revPeak = revNow; coverV += 1.4f; shake.add(CameraShake.SHIFT * 0.7f); orbHit(0.6f)
            android.util.Log.d("FxGear", "rev pop")
        }
        popAge += dt
        revPh = (revPh + dt * (1.2f + 7f * revStill)) % 1f   // engine pulse rings: faster with the revs
        val tremble = revStill * revStill * min(w, h) * (if (stoppedMode) 0.006f else 0.003f)   // calmer while moving
        val tSec = nowNs / 1e9f
        val vcx = centreX + leanX + shake.x * shakeScale + tremble * (sin(tSec * 57f) + 0.6f * sin(tSec * 91f)) / 1.6f
        val vcy = (vizTop + vizBottom) / 2f + leanY + shake.y * shakeScale + tremble * (sin(tSec * 63f + 1f) + 0.6f * sin(tSec * 101f)) / 1.6f
        // squash & stretch with G: pushed back = taller, braking = wider, corners = lean
        val squash = (leanY / (rr * 0.9f)).coerceIn(-1f, 1f) * 0.12f

        particles.cx = (vcx - area.left) / w
        particles.cy = (vcy - area.top) / h
        // Trap: the logo thumps hard with the bass (stopped only, like all beat sync)
        val bassPunch = if (style == VizStyle.TRAP) 0.3f else 0.16f
        val coverTarget = 1f + 0.10f * (if (live) fx.throttlePct.coerceIn(0f, 1f) else 0f) + 0.12f * mix.boost + energy.bass * bassPunch * full +
            0.1f * revStill
        if (mix.launchEvents != lastLaunchPunch) { coverV += 2.2f; lastLaunchPunch = mix.launchEvents }
        if (inputs.shifting) coverV += 1.3f
        // gearbox: clutch in -> the frame disengages; blip -> heads flare; downshift -> implosion that lands on the record
        clutchV += ((if (live && mix.clutchIn) 1f else 0f) - clutchV) * (1f - exp(-dt / 0.08f))
        slipPh += dt * (1f + 3f * revShown)
        blipV += ((if (live) mix.blip else 0f) - blipV) * (1f - exp(-dt / 0.05f))
        val blipNow = blipV > 0.3f
        if (blipNow && !lastBlipPunch) coverV += 0.8f
        lastBlipPunch = blipNow
        if (lastDownEvents < 0) lastDownEvents = mix.downshiftEvents
        if (mix.downshiftEvents != lastDownEvents) {
            lastDownEvents = mix.downshiftEvents; downAge = 0f; downLanded = false; linePunch = maxOf(linePunch, 0.7f)
            android.util.Log.d("FxGear", "downshift at ${fx.speedKmh.toInt()} km/h ${fx.rpm.toInt()} rpm")
        }
        if (mix.clutchIn != lastClutchLogged) { lastClutchLogged = mix.clutchIn; android.util.Log.d("FxGear", "clutch ${if (mix.clutchIn) "in" else "out"}") }
        downAge += dt
        if (!downLanded && downAge >= DOWN_COLLAPSE) { downLanded = true; coverV += 1.6f; shake.add(CameraShake.SHIFT); orbHit(0.8f) }
        coverV += ((coverTarget - coverS) * 120f - coverV * 11f) * dt
        coverS = (coverS + coverV * dt).coerceIn(0.8f, 1.45f)
        val rs = rr * coverS   // everything round in the middle scales together
        val orb = style == VizStyle.ORB
        val ringR = if (orb) rs * ORB_SCALE else rs   // what the event rings (shockwave, revs, implosion) hug
        particles.ringRx = ringR * 1.15f / w
        particles.ringRy = ringR * 1.15f / h
        particles.baseHue = hue
        particles.step(dt, inputs, if (full > 0f) energy.scaled(full) else AudioEnergy())
        lastGearEvents = mix.gearEvents

        // --- instruments: gas = liquid across the whole width (springy, sloshes, tilts in corners),
        // engine = the frame around the screen, speed = the background (warmth, glow, warp tunnel) + giant numbers
        val thr = if (live) fx.throttlePct.coerceIn(0f, 1f) else 0f
        gasV += ((thr - gasLvl) * 90f - gasV * 12f) * dt
        gasLvl = (gasLvl + gasV * dt).coerceIn(-0.05f, 1.1f)
        wavePh += dt * (1.5f + 3f * thr)
        // speed: swells roll past and a choppy surface builds on top (they travel backwards, as if you're
        // driving through it); faster = bigger, quicker, choppier, and whitecaps start flying off the crests
        val seaK = (spdShown / SPEED_FULL).coerceIn(0f, 1.2f)
        swellPh += dt * (0.5f + 4.5f * seaK)
        chopPh += dt * (2f + 12f * seaK)
        seaV = seaK
        // a blip on an otherwise steady pedal sends a wave out across the liquid from under the record
        thrBase += (thr - thrBase) * (1f - exp(-dt / 0.8f))
        val thrRateNow = if (dt > 0f) (thr - lastThrFx) / dt else 0f
        lastThrFx = thr
        thrRateS += (thrRateNow - thrRateS) * (1f - exp(-dt / 0.05f))
        pulseCool -= dt
        val jab = thr - thrBase
        val blipEdge = live && mix.blip > 0.3f && !lastBlipPulse
        lastBlipPulse = live && mix.blip > 0.3f
        if (pulseCool <= 0f && ((live && jab > 0.1f && thrRateS > 1.2f) || blipEdge)) {
            val size = if (blipEdge) maxOf(0.6f, mix.blip) else (jab / 0.35f).coerceIn(0.3f, 1f)
            addPulse((vcx - area.left) / w, size)
            pulseCool = 0.3f
        }
        for (i in 0 until pulseN) pulseAge[i] += dt
        val rpmN = if (live) ((fx.rpm - 800f) / 5800f).coerceIn(0f, 1f) else 0f
        revShown += (rpmN - revShown) * (1f - exp(-dt / 0.06f))
        // every speed look (background, tunnel, speed lines, record spin, sea, orb) runs on a "visual speed":
        // 300 km/h looks the way 130 used to, so ordinary speeds stay calm and it keeps building beyond
        val spd = if (live) fx.speedKmh.coerceAtLeast(0f) * VIS_SPEED else 0f
        spdShown += (spd - spdShown) * (1f - exp(-dt / 0.4f))
        // the cover spins like a record while music plays, faster the faster you drive (6 rpm parked ->
        // 30 rpm at 130 km/h); paused = it stops. Spotify's own state can be stuck on "buffering" while it
        // plays, so real sound counts as playing too.
        val spinning = DriveState.nowPlaying.value.playing || hasAudio
        // curved so town speeds stay calm and the motorway really spins it up
        val sp = (spdShown / SPEED_FULL).coerceIn(0f, 1.2f)
        val rpmTarget = if (spinning) DISC_RPM + (DISC_RPM_MAX - DISC_RPM) * sp * sqrt(sp) else 0f
        discRpm += (rpmTarget - discRpm) * (1f - exp(-dt / (if (spinning) 0.5f else 0.25f)))
        if (!spinning && discRpm < 0.2f) discRpm = 0f
        discAngle = (discAngle + discRpm * 6f * dt) % 360f
        discBlurDeg = discRpm * 6f * dt * SHUTTER
        tunnelPh = (tunnelPh + dt * (0.1f + spdShown / 60f)) % 1f
        tunnelBlur = dt * (0.1f + spdShown / 60f) * SHUTTER
        // speed lines kick in from ~40 km/h and are thick at 130; launch / boost add a burst
        val lineK = ((spdShown - 40f) / (SPEED_FULL - 40f)).coerceIn(0f, 1f)
        linePunch = maxOf(linePunch * exp(-dt / 0.35f), mix.boost * 0.6f)
        if (mix.launchEvents != lastLaunchLines) { linePunch = 1f; lastLaunchLines = mix.launchEvents }
        speedLines.step(dt, lineK, if (lineK > 0f || spdShown > 15f) linePunch else 0f)
        brakeV += ((if (braking) 1f else 0f) - brakeV) * (1f - exp(-dt / 0.12f))
        buildLiquid(area, gasLvl, -(leanX / (rr * 0.9f)).coerceIn(-1f, 1f) * h * 0.06f)

        // --- soft layers (background, glow, particles, shockwave, ring) at HALF resolution, then scaled up:
        // software drawing (needed to avoid the HWUI abort) is fill-rate bound, and glows look the same upscaled.
        // CPU: soft layers at half resolution in a bitmap, scaled up (fill-rate bound). GPU: straight onto the screen.
        val lc = if (gpu) c else layerCanvas(c.width, c.height)
        // background = the album cover, heavily blurred and darkened (crossfades on a song change); speed warms
        // it: at a standstill it's dark, faster lets more of the cover and its colour through
        val sk = (spdShown / SPEED_FULL).coerceIn(0f, 1f)
        sec(0)
        lc.drawColor(bgColor())
        trackBgArt(dt)
        // the whole surface, not just the layout area: in panel mode the margins beside it show too
        bgRect.set(0f, 0f, width.toFloat(), height.toFloat())
        if (bgPrev != null && bgFade < 1f) drawBgArt(lc, bgRect, bgPrev!!, 1f)
        bgArt?.let { drawBgArt(lc, bgRect, it, if (bgPrev != null) bgFade else 1f) }
        lc.drawColor(FxColors.alpha(FxColors.lerp(bgColor(), palAt(0f), 0.3f * sk), (190 - 55 * sk).toInt()))
        val glowCol = FxColors.lerp(palAt(0f), bgColor(), 0.35f - 0.25f * sk)
        fill.shader = RadialGradient(vcx, vcy, rs * (4f + 3f * sk), FxColors.alpha(glowCol, (70 + 60 * sk + 60 * particles.pulse * full).toInt()), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        lc.drawRect(area, fill)
        fill.shader = null
        drawTunnel(lc, area, vcx, vcy, sk)
        drawSpeedLines(lc, area, vcx, vcy, ringR)
        buildFrame(area, frameWidth(area))
        lc.save(); lc.clipPath(frameInner)
        drawLiquid(lc, thr, mix.boost)
        lc.restore()
        drawBrakeVignette(lc, area)
        sec(1)
        drawParticles(lc, area)
        sec(2)
        val tilt = (leanX / (rr * 0.9f)).coerceIn(-1f, 1f) * 8f + shake.rotDeg
        lc.save()
        lc.rotate(tilt, vcx, vcy)
        lc.scale(1f - squash, 1f + squash, vcx, vcy)
        drawShockwave(lc, vcx, vcy, ringR)
        drawRevStill(lc, vcx, vcy, ringR)
        drawImplosion(lc, area, vcx, vcy, ringR)
        sec(3)
        when (style) {
            VizStyle.TRAP -> drawTrapRings(lc, vcx, vcy, rs)
            VizStyle.ORB -> drawOrb(lc, vcx, vcy, ringR, dt)
            else -> drawRing(lc, vcx, vcy, rs)
        }
        lc.restore()
        sec(4)
        if (!gpu) c.drawBitmap(layer!!, null, layerDst.apply { set(0f, 0f, c.width.toFloat(), c.height.toFloat()) }, bmp)

        // --- sharp parts at full resolution: cover (same lean), song text, title, HUD
        // the record: in the Orb it spins in the middle of the ring
        c.save()
        c.rotate(tilt, vcx, vcy)
        c.scale(1f - squash, 1f + squash, vcx, vcy)
        drawCover(c, vcx, vcy, if (orb) ringR * ORB_DISC else rs)
        c.restore()
        if (orbWide) {
            // wide Orb: the song sits big on the left, where NCS puts its logo
            val big = titleSize * 1.5f
            songCol.set(a.left, a.top, a.left + a.width() * 0.46f, a.bottom)
            drawSong(c, songCol, a.left + a.width() * 0.23f, (vizTop + vizBottom) / 2f, big)
        } else drawSong(c, a, vcx, vcy + rr * (if (orb) 2.45f else 2.25f), titleSize)

        drawStyleLabel(c, a, dt)
        if (!DriveState.effectAccess.value) drawSetupWarning(c, a)

        // --- rev frame around everything (doesn't shake)
        drawFrame(c, area, revShown, braking)
        sec(5)
    }

    // ---------------------------------------------------------------- visualizer pieces

    private fun drawParticles(c: Canvas, area: RectF) {
        val p = particles
        val w = area.width(); val h = area.height()
        val scale = min(w, h)
        glow.blendMode = BlendMode.PLUS
        glow.style = Paint.Style.FILL
        val beat = 1f + p.pulse * 0.6f
        for (i in 0 until p.capacity) {
            if (!p.alive[i]) continue
            val al = p.alpha(i)
            if (al < 0.02f) continue
            val px = area.left + p.x[i] * w; val py = area.top + p.y[i] * h
            val r = p.size[i] * scale * beat
            val col = palAt(p.hue[i] / 360f, 0f).let { if (style == VizStyle.TRAP) FxColors.lerp(it, Color.WHITE, 0.8f) else it }
            val sp = sqrt(p.vx[i] * p.vx[i] + p.vy[i] * p.vy[i])
            if (sp > 0.25f) {
                val len = (sp * 0.09f).coerceAtMost(0.12f)
                glow.style = Paint.Style.STROKE; glow.strokeCap = Paint.Cap.ROUND
                glow.strokeWidth = r * 1.2f; glow.color = FxColors.alpha(col, (al * 150).toInt())
                c.drawLine(px, py, px - p.vx[i] / sp * len * w, py - p.vy[i] / sp * len * h, glow)
                glow.style = Paint.Style.FILL
            } else {
                glow.color = FxColors.alpha(col, (al * 30).toInt()); c.drawCircle(px, py, r * 3.2f, glow)
                glow.color = FxColors.alpha(col, (al * 80).toInt()); c.drawCircle(px, py, r * 1.7f, glow)
            }
            glow.color = FxColors.alpha(FxColors.lerp(col, Color.WHITE, 0.55f), (al * 230).toInt())
            c.drawCircle(px, py, r * 0.7f, glow)
        }
        glow.blendMode = null
    }

    /** Rainbow ring that flies out on a gear shift. */
    private fun drawShockwave(c: Canvas, x: Float, y: Float, rr: Float) {
        val age = particles.ringAge
        if (age >= ParticleField.RING_LIFE) return
        val t = age / ParticleField.RING_LIFE
        line.shader = SweepGradient(x, y, palGradient().copyOf(), null)
        line.alpha = ((1f - t) * 220).toInt()
        line.strokeWidth = rr * 0.12f * (1f - t) + 2f
        c.drawCircle(x, y, rr * (1.2f + 2.6f * t), line)
        line.shader = null; line.alpha = 255
    }

    /**
     * DOWNSHIFT: the reverse of the upshift shockwave. A palette ring falls in from beyond the screen edges and
     * lands on the record (where the punch + shake fire), leaving a short flash.
     */
    private fun drawImplosion(c: Canvas, area: RectF, x: Float, y: Float, rr: Float) {
        if (downAge > DOWN_COLLAPSE + 0.25f) return
        val far = maxOf(hypot(area.left - x, area.top - y), hypot(area.right - x, area.bottom - y),
            hypot(area.right - x, area.top - y), hypot(area.left - x, area.bottom - y))
        line.shader = SweepGradient(x, y, palGradient().copyOf(), null)
        if (downAge < DOWN_COLLAPSE) {
            val t = downAge / DOWN_COLLAPSE
            val e = t * t                                     // accelerates inward, like it's being pulled in
            val r = far * 1.05f + (rr * 1.15f - far * 1.05f) * e
            line.blendMode = BlendMode.PLUS
            for (k in 0..2) {                                 // a trail of three: reads as fast motion
                val rk = r + (far - r) * 0.06f * k
                line.alpha = ((60 + 170 * t) / (k + 1)).toInt()
                line.strokeWidth = rr * (0.05f + 0.1f * t) / (k + 1) + 2f
                c.drawCircle(x, y, rk, line)
            }
        } else {
            val f = (downAge - DOWN_COLLAPSE) / 0.25f         // landed: flash ring hugging the record
            line.blendMode = BlendMode.PLUS
            line.alpha = ((1f - f) * 230).toInt()
            line.strokeWidth = rr * 0.22f * (1f - f) + 2f
            c.drawCircle(x, y, rr * (1.12f + 0.08f * f), line)
        }
        line.shader = null; line.alpha = 255; line.blendMode = null
    }

    private var revStill = 0f
    private var revPeak = 0f
    private var revPh = 0f
    private var popAge = 9f

    /**
     * REVVING (standing still, or revving up / blipping while driving): heat builds behind the record, pressure
     * rings pulse out of it in the cover's colours (faster with the revs, like the engine's beat), and lifting off
     * after a big rev gives a white-hot pop (on a manual upshift too: a backfire).
     */
    private fun drawRevStill(c: Canvas, x: Float, y: Float, rr: Float) {
        if (revStill > 0.02f) {
            fill.shader = RadialGradient(x, y, rr * (2f + 1.6f * revStill),
                intArrayOf(FxColors.alpha(FxColors.lerp(palAt(0.1f), Color.WHITE, 0.25f * revStill), (150 * revStill).toInt()), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP)
            fill.blendMode = BlendMode.PLUS
            c.drawCircle(x, y, rr * (2f + 1.6f * revStill), fill)
            fill.shader = null; fill.blendMode = null
            line.blendMode = BlendMode.PLUS
            for (k in 0 until 3) {
                val f = (revPh + k / 3f) % 1f
                line.shader = null
                line.color = FxColors.alpha(palAt(f * 0.5f + 0.2f), ((1f - f) * 170 * revStill).toInt())
                line.strokeWidth = rr * (0.05f + 0.07f * revStill) * (1f - f) + 1.5f
                c.drawCircle(x, y, rr * (1.15f + (1.2f + 1.4f * revStill) * f), line)
            }
            line.blendMode = null
        }
        if (popAge < 0.3f) {
            val t = popAge / 0.3f
            line.shader = null; line.blendMode = BlendMode.PLUS
            line.color = FxColors.alpha(FxColors.lerp(palAt(0f), Color.WHITE, 0.7f), ((1f - t) * 240).toInt())
            line.strokeWidth = rr * 0.3f * (1f - t) + 2f
            c.drawCircle(x, y, rr * (1.1f + 0.9f * t), line)
            line.blendMode = null
        }
    }

    /** NCS-style circular spectrum: 64 mirrored bars, each its own colour, with a glow pass. */
    private fun drawRing(c: Canvas, x: Float, y: Float, rr: Float) {
        val n = ring.bars
        val r0 = rr * 1.12f
        val barW = (2 * PI * r0 / n).toFloat() * 0.55f
        line.shader = null
        line.blendMode = BlendMode.PLUS
        for (pass in 0..1) {
            line.strokeWidth = if (pass == 0) barW * 2.6f else barW
            for (i in 0 until n) {
                val ang = (PI / 2 + 2 * PI * i / n).toFloat()
                val len = rr * (0.06f + ring.values[i].coerceIn(0f, 1.2f))
                val cs = cos(ang); val sn = sin(ang)
                val col = palAt(i.toFloat() / n)
                line.color = if (pass == 0) FxColors.alpha(col, 55) else col
                c.drawLine(x + cs * r0, y + sn * r0, x + cs * (r0 + len), y + sn * (r0 + len), line)
            }
        }
        line.blendMode = null
    }

    // ---------------------------------------------------------------- styles (VizStyle)
    private var style = VizStyle.CLASSIC
    private var styleSeen = false      // the first frame's style isn't a "change"
    private var styleLabelT = 9f       // seconds since the style was switched

    /** Missing effect access: a steady banner at the top (the music effects can't run until setup is done). */
    private fun drawSetupWarning(c: Canvas, a: RectF) {
        val (head, hint) = DashText.NO_EFFECT_ACCESS
        val size = (a.height() * 0.042f).coerceIn(16f, 34f)
        val maxChars = (a.width() / (size * 0.5f)).toInt().coerceIn(16, 80)
        val line1 = DashText.shorten(head, maxChars); val line2 = DashText.shorten(hint, maxChars + 8)
        text.textAlign = Paint.Align.CENTER; text.typeface = BOLD; text.textSize = size
        val w1 = text.measureText(line1)
        text.typeface = Typeface.DEFAULT; text.textSize = size * 0.75f
        val tw = maxOf(w1, text.measureText(line2))
        val top = a.top + size * 0.4f
        val box = RectF(a.centerX() - tw / 2f - size * 0.7f, top, a.centerX() + tw / 2f + size * 0.7f, top + size * 2.4f)
        fill.shader = null; fill.color = Color.argb(200, 20, 16, 10)
        c.drawRoundRect(box, size * 0.5f, size * 0.5f, fill)
        line.shader = null; line.color = WARN; line.strokeWidth = maxOf(1.5f, size * 0.08f)
        c.drawRoundRect(box, size * 0.5f, size * 0.5f, line)
        text.typeface = BOLD; text.textSize = size; text.color = WARN
        c.drawText(line1, a.centerX(), top + size * 1.1f, text)
        text.typeface = Typeface.DEFAULT; text.textSize = size * 0.75f; text.color = Color.WHITE
        c.drawText(line2, a.centerX(), top + size * 2.0f, text)
        text.textAlign = Paint.Align.LEFT
    }

    /** After a switch, the new style's name shows near the top for a moment (static text, fades out). */
    private fun drawStyleLabel(c: Canvas, a: RectF, dt: Float) {
        styleLabelT += dt
        if (styleLabelT > STYLE_LABEL_S) return
        val fade = ((STYLE_LABEL_S - styleLabelT) / 0.4f).coerceIn(0f, 1f)
        val size = (a.height() * 0.06f).coerceIn(20f, 56f)
        text.textAlign = Paint.Align.CENTER; text.typeface = BOLD; text.textSize = size
        val label = VizStyle.name(style)
        val tw = text.measureText(label)
        val y = a.top + size * 1.6f
        fill.shader = null; fill.color = Color.argb((150 * fade).toInt(), 0, 0, 0)
        val box = RectF(a.centerX() - tw / 2f - size * 0.6f, y - size * 1.05f, a.centerX() + tw / 2f + size * 0.6f, y + size * 0.4f)
        c.drawRoundRect(box, size * 0.5f, size * 0.5f, fill)
        text.color = Color.WHITE; text.alpha = (255 * fade).toInt()
        c.drawText(label, a.centerX(), y, text)
        text.alpha = 255; text.textAlign = Paint.Align.LEFT
    }
    private val songCol = RectF()
    private val radii = FloatArray(RING_PTS)
    private val radTmp = FloatArray(RING_PTS)
    private val outline = Path()

    /** Ring value at [i] of RING_PTS (interpolated from the 64 mirrored bars; index 0 = bottom). */
    private fun ringAt(vals: FloatArray, i: Int): Float {
        val n = vals.size
        val pos = i.toFloat() * n / RING_PTS
        val a = pos.toInt() % n
        val f = pos - pos.toInt()
        return vals[a] * (1f - f) + vals[(a + 1) % n] * f
    }

    /** Two passes of a 5-tap blur around the closed outline: bars become a smooth blob. */
    private fun smoothRadii() {
        val n = RING_PTS
        repeat(2) {
            for (j in 0 until n) radTmp[j] = (radii[(j + n - 2) % n] + 2f * radii[(j + n - 1) % n] + 3f * radii[j] +
                2f * radii[(j + 1) % n] + radii[(j + 2) % n]) / 9f
            System.arraycopy(radTmp, 0, radii, 0, n)
        }
    }

    /** Closed smooth outline through [radii] around (x, y), starting at the bottom (quads through midpoints). */
    private fun radiiPath(p: Path, x: Float, y: Float) {
        val n = RING_PTS
        for (i in 0 until n) { ptX[i] = x + RING_COS[i] * radii[i]; ptY[i] = y + RING_SIN[i] * radii[i] }
        p.moveTo((ptX[0] + ptX[1]) / 2f, (ptY[0] + ptY[1]) / 2f)
        for (i in 1..n) {
            val a = i % n; val b = (i + 1) % n
            p.quadTo(ptX[a], ptY[a], (ptX[a] + ptX[b]) / 2f, (ptY[a] + ptY[b]) / 2f)
        }
        p.close()
    }
    private val ptX = FloatArray(RING_PTS)
    private val ptY = FloatArray(RING_PTS)

    // --- TRAP: stacked colour blobs behind the record. Each layer is the spectrum a little later and a little
    // bigger than the one inside it, so a kick ripples outward through the colours; the innermost is white.
    private val trapHist = Array(TRAP_LAYERS * 4 + 1) { FloatArray(64) }
    private var trapPos = 0

    private fun drawTrapRings(c: Canvas, x: Float, y: Float, rr: Float) {
        trapPos = (trapPos + 1) % trapHist.size
        val bars = ring.values
        val cur = trapHist[trapPos]
        if (cur.size != bars.size) trapHist[trapPos] = bars.copyOf() else System.arraycopy(bars, 0, cur, 0, bars.size)
        val lag = (1e9f / fullBudgetNs / 15f).roundToInt().coerceIn(1, 4)   // ~65 ms between layers
        val r0 = rr * 1.02f
        for (k in TRAP_LAYERS - 1 downTo 0) {
            val vals = trapHist[(trapPos - k * lag + trapHist.size * 4) % trapHist.size]
            if (vals.size != bars.size) continue
            val grow = 1f + 0.09f * k
            for (i in 0 until RING_PTS) {
                val v = ringAt(vals, i).coerceIn(0f, 1.2f)
                radii[i] = r0 + rr * (0.015f + 0.04f * k + 0.5f * v * v * grow)
            }
            smoothRadii()
            outline.rewind(); radiiPath(outline, x, y)
            if (k == TRAP_LAYERS - 1) {   // soft halo around the whole stack
                line.shader = null; line.blendMode = BlendMode.PLUS
                line.color = FxColors.alpha(palAt(0f), 70); line.strokeWidth = rr * 0.16f
                c.drawPath(outline, line)
                line.blendMode = null
            }
            fill.shader = null
            fill.color = if (k == 0) Color.WHITE
                else FxColors.lerp(palAt((k - 1f) / (TRAP_LAYERS - 1)), Color.WHITE, 0.08f)
            c.drawPath(outline, fill)
        }
    }

    // --- ORB: a ring of twisting white bands that bulge in and out past the circle with the music, a dotted funnel
    // inside (dots pulled toward a wandering focal point) and dotted ribbons that swing through it and spill out.
    // Everything reacts: bass / mids / highs each drive a part, a kick (stopped: full; moving: gentle) punches it,
    // driving events (launch, shift, brake, pop, nitro) send a ripple, speed and revs speed it up, braking freezes
    // it in ice.
    private var meshPh = 0f
    private var tunnelZ = 0f
    private var orbRot = 0f
    private var orbLo = 0f
    private var orbMid = 0f
    private var orbHi = 0f
    private var orbLoSlow = 0f
    private var orbKick = 0f
    private var orbKickCool = 0f
    private var orbHitV = 0f
    private var orbRipT = 9f
    private val dIn = FloatArray(2 * 80)
    private val dOut = FloatArray(2 * 80)
    private val bandIn = FloatArray(RING_PTS)
    private val bandOut = FloatArray(RING_PTS)

    /** A driving event (launch, shift, brake, pop, nitro): the orb bursts out and a ripple runs through the dots. */
    private fun orbHit(k: Float) { orbHitV = maxOf(orbHitV, k); orbRipT = 0f }

    private fun bandLevel(bars: FloatArray, from: Int, to: Int): Float {
        var sum = 0f
        for (i in from until to) sum += bars[i] + bars[bars.size - 1 - i]   // both mirrored halves
        return sum / (2 * (to - from))
    }

    private fun follow(cur: Float, target: Float, dt: Float) =
        cur + (target - cur) * (1f - exp(-dt / (if (target > cur) 0.03f else 0.18f)))

    private fun smoothArr(a: FloatArray) {
        System.arraycopy(a, 0, radii, 0, RING_PTS); smoothRadii(); System.arraycopy(radii, 0, a, 0, RING_PTS)
    }

    /** The cover colour made vivid (the video's inside is a saturated pink / purple, never washed-out white). */
    private fun vivid(col: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(col, hsv)
        hsv[1] = maxOf(hsv[1], 0.6f); hsv[2] = maxOf(hsv[2], 0.9f)
        return Color.HSVToColor(hsv)
    }

    private fun drawOrb(c: Canvas, x: Float, y: Float, r: Float, dt: Float) {
        val bars = ring.values
        val half = bars.size / 2
        // --- what drives it
        orbLo = follow(orbLo, bandLevel(bars, 0, half / 5), dt)
        orbMid = follow(orbMid, bandLevel(bars, half / 3, half * 2 / 3), dt)
        orbHi = follow(orbHi, bandLevel(bars, half * 3 / 4, half), dt)
        orbLoSlow += (orbLo - orbLoSlow) * (1f - exp(-dt / 0.6f))
        orbKickCool -= dt
        if (orbLo - orbLoSlow > 0.12f && orbKickCool <= 0f) { orbKick = 0.35f + 0.65f * particles.full; orbKickCool = 0.18f }
        orbKick *= exp(-dt / 0.22f)
        orbHitV *= exp(-dt / 0.45f)
        orbRipT += dt
        val sk = (spdShown / SPEED_FULL).coerceIn(0f, 1.2f)
        val thr = gasLvl.coerceIn(0f, 1f)
        val rev = revStill
        val br = brakeV
        val calm = 1f - 0.75f * br                                    // braking freezes it
        meshPh += dt * (0.4f + 1.4f * orbMid + 2.2f * sk + 1.2f * rev) * calm
        tunnelZ = (tunnelZ + dt * (0.15f + 0.9f * sk + 0.6f * orbLo + 0.8f * orbKick) * calm) % 1f
        orbRot += dt * (0.15f + 0.8f * orbLo + 0.5f * thr) * calm
        val punch = orbKick + orbHitV                                 // 0..~2
        val accent = FxColors.lerp(vivid(palAt(0.15f)), FxColors.ICE, br)
        val tSec = (System.nanoTime() / 1_000_000L % 600_000L) / 1000f   // wraps every 10 min: keeps the table trig index in range

        // --- halo outside the ring, brighter on the bass
        fill.shader = RadialGradient(x, y, r * 1.5f,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, FxColors.alpha(accent, (110 + 90 * orbLo + 60 * punch).toInt().coerceAtMost(255)), Color.TRANSPARENT),
            floatArrayOf(0f, 0.58f, 0.67f, 1f), Shader.TileMode.CLAMP)
        fill.blendMode = BlendMode.PLUS
        c.drawCircle(x, y, r * 1.5f, fill)
        fill.shader = null; fill.blendMode = null

        // a coloured wash inside the ring, so the dots sit in tinted glass rather than on the bare background
        fill.shader = RadialGradient(x, y, r * 0.95f, intArrayOf(FxColors.alpha(accent, 30), FxColors.alpha(accent, 70)),
            null, Shader.TileMode.CLAMP)
        c.drawCircle(x, y, r * 0.95f, fill)
        fill.shader = null

        val lim = r * 0.93f
        val lim2 = lim * lim
        // ripple from the centre after a driving event: dots pushed out and back in waves
        val ripA = if (orbRipT < 1.2f) r * 0.09f * orbHitV.coerceAtMost(1f) else 0f
        // dots are painted, not added as light: piled up they stay coloured instead of burning out to white
        line.shader = null; line.blendMode = null; line.strokeCap = Paint.Cap.ROUND

        // --- funnel: rings of dots spiralling in from the ring to the record, around a focal point that wanders
        // (and jumps on kicks)
        val rd = r * ORB_DISC * 1.06f
        val fpx = x + r * (0.1f * fsin(meshPh * 0.37f) + 0.05f * punch * fsin(tSec * 23f))
        val fpy = y + r * (0.06f + 0.08f * fcos(meshPh * 0.29f) + 0.05f * punch * fcos(tSec * 19f))
        val rings = 12; val spokes = 52
        for (a in 0 until rings) {
            val f = (a + tunnelZ) / rings
            val d = f * f                                             // perspective: dense near the focal point
            val twist = orbRot + (1f - d) * (1.2f + 2.5f * orbLo)
            var n = 0
            for (j in 0 until spokes) {
                val th = (2 * PI * j / spokes).toFloat() + twist
                val wob = 1f + 0.05f * fsin(th * 3f + meshPh) + 0.03f * rev * fsin(th * 11f + tSec * 40f)
                val ix = fpx + fcos(th) * rd; val iy = fpy + fsin(th) * rd   // inner end: around the record
                var px = ix + (x + fcos(th) * lim * wob - ix) * d
                var py = iy + (y + fsin(th) * lim * wob - iy) * d
                if (ripA > 0f) {
                    val dx = px - x; val dy = py - y; val dist = sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
                    val push = ripA * fsin(dist / r * 10f - orbRipT * 16f) * exp(-orbRipT / 0.45f)
                    px += dx / dist * push; py += dy / dist * push
                }
                val dx = px - x; val dy = py - y
                if (dx * dx + dy * dy > lim2 || n >= dIn.size) continue
                dIn[n++] = px; dIn[n++] = py
            }
            if (n == 0) continue
            line.color = FxColors.alpha(FxColors.lerp(accent, Color.WHITE, 0.05f + 0.15f * orbHi),
                ((25 + 120 * d) * (0.6f + 0.4f * orbHi + 0.3f * punch)).toInt().coerceIn(0, 200))
            line.strokeWidth = r * (0.004f + 0.011f * d) * (1f + 0.8f * orbHi + 0.3f * punch)
            c.drawPoints(dIn, 0, n, line)
        }

        // --- ribbons: highs (top), mids, bass (bottom); they swing past the ring and spill outside it
        val spill = r * (0.06f + 0.3f * maxOf(orbLo, orbMid) + 0.45f * punch + 0.2f * sk)
        val out2 = (r + spill) * (r + spill)
        val rows = 8; val cols = 56
        for (m in 0 until 3) {
            val b = when (m) { 0 -> orbHi; 1 -> orbMid; else -> orbLo }
            val yc = y + r * (m - 1) * 0.34f
            val sp = 1f + 0.35f * m
            val amp = r * (0.08f + 0.4f * b + 0.25f * orbKick + 0.15f * thr) * calm
            val spread = r * (0.18f + 0.25f * b + 0.3f * orbKick + 0.2f * orbHitV)
            val twistF = 1.8f + 1.5f * thr
            for (l in 0 until rows) {
                val lf = l.toFloat() / (rows - 1)
                var nIn = 0; var nOut = 0
                for (i in 0 until cols) {
                    val u = i.toFloat() / (cols - 1) * 2.9f - 1.45f
                    val px = x + u * r
                    var py = yc + amp * fsin(u * 2.3f + meshPh * sp + m * 2.1f) +
                        (lf - 0.5f) * spread * fcos(u * twistF - meshPh * 0.7f + m * 1.3f) +
                        r * 0.015f * rev * fsin(u * 40f + tSec * 50f + l)
                    if (ripA > 0f) py += ripA * fsin(kotlin.math.abs(u) * 10f - orbRipT * 16f) * exp(-orbRipT / 0.45f)
                    val dx = px - x; val dy = py - y
                    val d2 = dx * dx + dy * dy
                    if (d2 <= lim2) { if (nIn < dIn.size) { dIn[nIn++] = px; dIn[nIn++] = py } }
                    else if (d2 <= out2 && nOut < dOut.size) { dOut[nOut++] = px; dOut[nOut++] = py }
                }
                val edge = 1f - kotlin.math.abs(lf - 0.5f) * 1.4f   // the ribbon's middle rows are brightest
                val col = FxColors.lerp(accent, Color.WHITE, 0.1f + 0.3f * edge)
                val alpha = ((45 + 120 * edge) * (0.6f + 0.5f * b + 0.3f * punch)).coerceAtMost(210f)
                line.strokeWidth = r * (0.008f + 0.008f * edge) * (1f + 0.6f * orbHi)
                if (nIn > 0) { line.color = FxColors.alpha(col, alpha.toInt().coerceIn(0, 255)); c.drawPoints(dIn, 0, nIn, line) }
                if (nOut > 0) { line.color = FxColors.alpha(col, (alpha * 0.55f).toInt().coerceIn(0, 255)); c.drawPoints(dOut, 0, nOut, line) }
            }
        }

        // --- the ring: four twisting white bands, each bulging in AND out with its own slice of the spectrum
        line.blendMode = BlendMode.PLUS
        line.color = FxColors.alpha(accent, (90 + 60 * orbLo).toInt()); line.strokeWidth = r * 0.12f
        c.drawCircle(x, y, r, line)                                   // soft glow under the bands
        line.blendMode = null
        for (k in 0 until 4) {
            val dir = if (k % 2 == 0) 1f else -1f
            val rot = orbRot * 0.6f * dir + k * 1.3f
            val off = k * RING_PTS / 7
            for (i in 0 until RING_PTS) {
                val th = (2 * PI * i / RING_PTS).toFloat()
                val v = ringAt(bars, (i + off) % RING_PTS).coerceIn(0f, 1.2f)
                val bulge = r * ((v - 0.3f) * 0.3f * dir + 0.05f * fsin(th * 3f + rot) +
                    0.12f * orbKick * fsin(th * 2f + k) + 0.1f * orbHitV * fsin(th * 3f + k * 2f))
                val centre = r * 0.97f + bulge
                val wdt = r * (0.015f + 0.06f * kotlin.math.abs(fsin(th * 2f + rot * 1.7f + k))) * (1f + 0.6f * v)
                bandOut[i] = centre + wdt / 2f
                bandIn[i] = centre - wdt / 2f
            }
            smoothArr(bandOut); smoothArr(bandIn)
            outline.rewind()
            outline.fillType = Path.FillType.EVEN_ODD   // rewind() resets it: without it each band fills the whole disc
            System.arraycopy(bandOut, 0, radii, 0, RING_PTS); radiiPath(outline, x, y)
            System.arraycopy(bandIn, 0, radii, 0, RING_PTS); radiiPath(outline, x, y)
            fill.shader = null; fill.color = Color.argb(150 + 25 * k, 255, 255, 255)
            c.drawPath(outline, fill)
        }
        outline.fillType = Path.FillType.WINDING
    }



    private var discAngle = 0f
    private var discRpm = 0f
    private var artSrc: Bitmap? = null
    private var artCircle: Bitmap? = null

    /** Album cover in a circle (cached), or a rainbow disc with a note when there's no cover. */
    // ---------------------------------------------------------------- song change: "record swap"
    // The old cover spins away and shrinks, the new one spins in with a small bouncy overshoot, a rainbow
    // ring goes out as it lands and the particles get a push. One-off (~0.9 s), so it's fine while driving.
    private var songKey: String? = null
    private var swapT = 1f            // 0..1 progress, 1 = idle
    private var prevDisc: Bitmap? = null
    private var hadDisc = false
    private var prevSong: Pair<String, String>? = null

    /** Call once per frame before drawing the cover/song. */
    private fun trackSong(dt: Float) {
        val np = DriveState.nowPlaying.value
        val key = np.title + "\u0000" + np.artist
        if (songKey != null && key != songKey && np.title.isNotBlank()) {
            prevDisc = artCircle; hadDisc = true
            prevSong = DashText.nowPlaying(songTitle, songArtist)
            swapT = 0f
        }
        if (key != songKey) { songKey = key; songTitle = np.title; songArtist = np.artist }
        if (swapT < 1f) {
            val before = swapT
            swapT = (swapT + dt / SWAP_SECONDS).coerceAtMost(1f)
            if (before < SWAP_SPLIT && swapT >= SWAP_SPLIT) { swapRingT = 0f; particles.kick(0.35f) }
        }
        if (swapRingT < 1f) swapRingT = (swapRingT + dt / 0.7f).coerceAtMost(1f)
    }
    // ---------------------------------------------------------------- colours from the album cover
    private var palFrom = CoverPalette.RAINBOW
    private var palTo = CoverPalette.RAINBOW
    private var palT = 1f
    private var palSrc: Bitmap? = null
    private val gradBuf = IntArray(9)

    private fun trackPalette(dt: Float) {
        val art = DriveState.nowPlaying.value.art?.takeUnless { it.isRecycled }
        if (art !== palSrc) {
            palSrc = art
            val next = art?.let { coverPalette(it) } ?: CoverPalette.RAINBOW
            palFrom = blendedSnapshot(); palTo = next; palT = 0f
        }
        if (palT < 1f) palT = (palT + dt / 0.9f).coerceAtMost(1f)
    }

    private fun coverPalette(src: Bitmap): CoverPalette.Pal = runCatching {
        val readable = if (src.config == Bitmap.Config.HARDWARE) src.copy(Bitmap.Config.ARGB_8888, false) else src
        val small = Bitmap.createScaledBitmap(readable, 32, 32, true)
        val px = IntArray(32 * 32); small.getPixels(px, 0, 32, 0, 0, 32, 32)
        CoverPalette.fromPixels(px)
    }.getOrDefault(CoverPalette.RAINBOW)

    /** Freezes the current (possibly mid-blend) palette so a new blend starts from what's on screen. */
    private fun blendedSnapshot(): CoverPalette.Pal {
        if (palT >= 1f) return palTo
        val n = maxOf(palFrom.colors.size, palTo.colors.size)
        return CoverPalette.Pal(IntArray(n) { palAt(it.toFloat() / n, 0f) }, bgColor())
    }

    private fun sample(cols: IntArray, t: Float): Int {
        val n = cols.size
        val x = (((t % 1f) + 1f) % 1f) * n
        val i = x.toInt() % n
        return FxColors.lerp(cols[i], cols[(i + 1) % n], x - x.toInt())
    }

    /** Colour at position [t] (0..1, wraps) around the cover palette, shifted by the slow hue drift. */
    private fun palAt(t: Float, drift: Float = hue / 360f): Int {
        val b = sample(palTo.colors, t + drift)
        return if (palT >= 1f) b else FxColors.lerp(sample(palFrom.colors, t + drift), b, palT)
    }

    /** Closed gradient (first == last) of the palette for sweep/linear shaders. */
    private fun palGradient(): IntArray {
        val n = gradBuf.size - 1
        for (i in 0..n) gradBuf[i] = palAt(i.toFloat() / n)
        return gradBuf
    }

    private fun bgColor(): Int = if (palT >= 1f) palTo.bg else FxColors.lerp(palFrom.bg, palTo.bg, palT)

    // half-resolution offscreen layer for the soft/glowy parts
    private var layer: Bitmap? = null
    private var layerC: Canvas? = null
    private val layerDst = RectF()

    private fun layerCanvas(w: Int, h: Int): Canvas {
        val lw = (w / 2).coerceAtLeast(1); val lh = (h / 2).coerceAtLeast(1)
        val cur = layer
        if (cur == null || cur.width != lw || cur.height != lh) {
            cur?.recycle()
            val b = Bitmap.createBitmap(lw, lh, Bitmap.Config.ARGB_8888)
            layer = b
            layerC = Canvas(b).apply { scale(lw.toFloat() / w, lh.toFloat() / h) }
        }
        return layerC!!
    }

    private var lastGearEvents = 0
    private var lastLaunchEvents = -1
    private var lastBrakeEvents = 0
    private var lastNitroEvents = 0
    private var perfNs = 0L
    private var perfN = 0
    private var perfLast = 0L
    private var perfMax = 0L
    private var perfGapMax = 0L
    private var perfJank = 0
    private var perfPrev = 0L
    private var songTitle = ""
    private var songArtist = ""
    private var swapRingT = 1f

    private fun drawCover(c: Canvas, x: Float, y: Float, r: Float) {
        val art = DriveState.nowPlaying.value.art?.takeUnless { it.isRecycled }
        if (art !== artSrc) { artSrc = art; artCircle = art?.let { circleCrop(it) } }
        if (swapT < SWAP_SPLIT) {
            // phase 1: old record spins away (accelerating) and shrinks
            val p = swapT / SWAP_SPLIT
            val e = p * p
            if (hadDisc) drawDisc(c, prevDisc, x, y, r * (1f - e), discAngle + 540f * e)
            return
        }
        if (swapT < 1f) {
            // phase 2: new record spins in, overshoots a little, settles
            val q = (swapT - SWAP_SPLIT) / (1f - SWAP_SPLIT)
            val back = 1f + 2.2f * (q - 1f).let { it * it * it } + 1.2f * (q - 1f).let { it * it }   // easeOutBack
            drawDisc(c, artCircle, x, y, r * back.coerceAtLeast(0f), discAngle - 360f * (1f - q) * (1f - q))
        } else {
            drawDisc(c, artCircle, x, y, r, discAngle)
        }
        if (swapRingT < 1f) {
            val t = swapRingT
            line.shader = SweepGradient(x, y, palGradient().copyOf(), null)
            line.alpha = ((1f - t) * 230).toInt()
            line.strokeWidth = r * 0.18f * (1f - t) + 2f
            c.drawCircle(x, y, r * (1.05f + 1.8f * t), line)
            line.shader = null; line.alpha = 255
        }
    }

    private fun drawDisc(c: Canvas, disc: Bitmap?, x: Float, y: Float, r: Float, degrees: Float) {
        if (r < 1f) return
        c.save()
        c.rotate(degrees, x, y)
        fill.shader = null; fill.color = Color.BLACK
        c.drawCircle(x, y, r * 1.03f, fill)
        if (disc != null) {
            val dst = RectF(x - r, y - r, x + r, y + r)
            // motion blur: n samples spread over the angle turned while the "shutter" was open, averaged
            // (sample k drawn at 1/k opacity over the previous ones = the mean of all k). Slow spin = 1 sample.
            val blur = discBlurDeg
            val n = (blur / 1f).toInt().coerceIn(1, 28)
            if (n == 1) c.drawBitmap(disc, null, dst, bmp)
            else for (k in 0 until n) {
                c.save()
                c.rotate(-blur * k / (n - 1), x, y)
                bmp.alpha = 255 / (k + 1)
                c.drawBitmap(disc, null, dst, bmp)
                c.restore()
            }
            bmp.alpha = 255
        } else {
            fill.shader = SweepGradient(x, y, palGradient().copyOf(), null)
            c.drawCircle(x, y, r, fill)
            fill.shader = null; fill.color = Color.argb(150, 0, 0, 0)
            c.drawCircle(x, y, r * 0.82f, fill)
            text.textAlign = Paint.Align.CENTER; text.typeface = BOLD; text.textSize = r * 0.9f; text.color = Color.WHITE
            c.drawText("♪", x, y + r * 0.32f, text)
            text.textAlign = Paint.Align.LEFT
        }
        // vinyl touches: faint grooves, a label ring and the spindle hole
        line.shader = null; line.strokeWidth = maxOf(1f, r * 0.006f)
        line.color = Color.argb(28, 0, 0, 0)
        for (k in 0 until 5) c.drawCircle(x, y, r * (0.55f + 0.09f * k), line)
        line.color = Color.argb(60, 255, 255, 255); line.strokeWidth = maxOf(1f, r * 0.012f)
        c.drawCircle(x, y, r * 0.2f, line)
        fill.shader = null; fill.color = Color.argb(230, 10, 10, 14)
        c.drawCircle(x, y, r * 0.055f, fill)
        line.color = Color.argb(120, 255, 255, 255); line.strokeWidth = maxOf(1f, r * 0.01f)
        c.drawCircle(x, y, r * 0.055f, line)
        line.color = Color.argb(160, 255, 255, 255); line.strokeWidth = r * 0.04f
        c.drawCircle(x, y, r, line)
        c.restore()
        // a fixed sheen that doesn't turn with the record, so the spin reads even on plain covers
        fill.shader = LinearGradient(x - r, y - r, x + r, y + r,
            intArrayOf(Color.TRANSPARENT, Color.argb(38, 255, 255, 255), Color.TRANSPARENT), floatArrayOf(0.3f, 0.5f, 0.7f), Shader.TileMode.CLAMP)
        c.drawCircle(x, y, r, fill)
        fill.shader = null
    }

    // --- blurred cover background
    private var bgSrc: Bitmap? = null
    private var bgArt: Bitmap? = null
    private var bgPrev: Bitmap? = null
    private var bgFade = 1f
    private val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bgSrcRect = Rect()
    private val bgRect = RectF()

    private fun trackBgArt(dt: Float) {
        val art = DriveState.nowPlaying.value.art?.takeUnless { it.isRecycled }
        if (art !== bgSrc) {
            bgSrc = art
            bgPrev = bgArt
            bgArt = art?.let { blurredCover(it) }
            bgFade = 0f
        }
        if (bgFade < 1f) { bgFade = (bgFade + dt / SWAP_SECONDS).coerceAtMost(1f); if (bgFade >= 1f) bgPrev = null }
    }

    /** Centre-crop the (square) blurred cover to the area's shape and stretch it over the area. */
    private fun drawBgArt(c: Canvas, area: RectF, bmp: Bitmap, alpha: Float) {
        val sw = bmp.width.toFloat(); val sh = bmp.height.toFloat()
        val aspect = area.width() / area.height()
        if (aspect >= sw / sh) {
            val h = sw / aspect
            bgSrcRect.set(0, ((sh - h) / 2f).toInt(), bmp.width, ((sh + h) / 2f).toInt())
        } else {
            val w = sh * aspect
            bgSrcRect.set(((sw - w) / 2f).toInt(), 0, ((sw + w) / 2f).toInt(), bmp.height)
        }
        bgPaint.alpha = (alpha * 255).toInt()
        c.drawBitmap(bmp, bgSrcRect, area, bgPaint)
    }

    private fun blurredCover(src: Bitmap): Bitmap? = runCatching {
        val readable = if (src.config == Bitmap.Config.HARDWARE) src.copy(Bitmap.Config.ARGB_8888, false) else src
        val n = ArtBlur.SIZE
        val small = Bitmap.createScaledBitmap(readable, n, n, true)
        val px = IntArray(n * n)
        small.getPixels(px, 0, n, 0, 0, n, n)
        ArtBlur.boxBlur(px, n, n, r = 4, passes = 3)
        Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
    }.getOrNull()

    private fun circleCrop(src: Bitmap): Bitmap? = runCatching {
        val size = 320
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        // hardware bitmaps can't be read by a software canvas: copy first if needed
        val readable = if (src.config == Bitmap.Config.HARDWARE) src.copy(Bitmap.Config.ARGB_8888, false) else src
        val shader = BitmapShader(readable, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val s = size.toFloat() / min(readable.width, readable.height)
        val m = android.graphics.Matrix().apply {
            setScale(s, s)
            postTranslate((size - readable.width * s) / 2f, (size - readable.height * s) / 2f)
        }
        shader.setLocalMatrix(m)
        p.shader = shader
        cv.drawCircle(size / 2f, size / 2f, size / 2f, p)
        out
    }.getOrNull()

    private fun drawSong(c: Canvas, a: RectF, x: Float, y0: Float, titleSize: Float) {
        val np = DriveState.nowPlaying.value
        var (title, artist) = DashText.nowPlaying(np.title, np.artist, DriveState.trackInfoAccess.value)
        var alpha = 255
        var y = y0
        if (swapT < SWAP_SPLIT) {
            prevSong?.let { title = it.first; artist = it.second }
            alpha = ((1f - swapT / SWAP_SPLIT) * 255).toInt()
        } else if (swapT < 1f) {
            val q = (swapT - SWAP_SPLIT) / (1f - SWAP_SPLIT)
            alpha = (q * 255).toInt()
            y = y0 + titleSize * 0.5f * (1f - q)
        }
        val maxChars = (a.width() / (titleSize * 0.33f)).toInt().coerceIn(12, 48)
        text.textAlign = Paint.Align.CENTER
        text.typeface = BOLD; text.textSize = titleSize * 0.55f; text.color = Color.WHITE; text.alpha = alpha
        c.drawText(DashText.shorten(title, maxChars), x, y, text)
        text.typeface = Typeface.DEFAULT; text.textSize = titleSize * 0.4f; text.color = DIM; text.alpha = alpha
        c.drawText(DashText.shorten(artist, maxChars + 6), x, y + titleSize * 0.6f, text)
        text.alpha = 255
        text.textAlign = Paint.Align.LEFT
    }

    // ---------------------------------------------------------------- instruments (the whole screen is the gauge)
    private var gasLvl = 0f
    private var gasV = 0f
    private var wavePh = 0f
    // throttle-blip wave pulses: where they started (0..1 across), how old, how big
    private val pulseU = FloatArray(6)
    private val pulseAge = FloatArray(6)
    private val pulseAmp = FloatArray(6)
    private var pulseN = 0
    private var thrBase = 0f
    private var lastThrFx = 0f
    private var thrRateS = 0f
    private var pulseCool = 0f
    private var lastBlipPulse = false

    private fun addPulse(u: Float, size: Float) {
        // reuse the oldest slot when full
        var slot = pulseN
        if (pulseN == pulseU.size) { slot = 0; for (i in 1 until pulseN) if (pulseAge[i] > pulseAge[slot]) slot = i } else pulseN++
        pulseU[slot] = u.coerceIn(0f, 1f); pulseAge[slot] = 0f; pulseAmp[slot] = size
    }

    /** Height of all live blip pulses at [u] (0..1 across): a short wave packet running out both ways and fading. */
    private fun pulseAt(u: Float, aspect: Float, h: Float): Float {
        var y = 0f
        for (i in 0 until pulseN) {
            val age = pulseAge[i]
            if (age > PULSE_LIFE) continue
            val front = age * PULSE_SPEED                      // screen widths per s
            val dist = kotlin.math.abs(u - pulseU[i])
            val off = (dist - front) * aspect                   // in screen heights, so the packet keeps its shape
            val env = exp(-(off * off) / (0.012f))              // packet ~ 0.1 screen heights wide
            val fade = exp(-age / 0.9f) * (1f - age / PULSE_LIFE)
            y += -h * 0.07f * pulseAmp[i] * env * fade * kotlin.math.cos(off * 38f)
        }
        return y
    }
    private var swellPh = 0f
    private var chopPh = 0f
    private var seaV = 0f
    private val crestX = FloatArray(32)
    private val crestY = FloatArray(32)
    private var crests = 0
    private var revShown = 0f
    private var spdShown = 0f
    private var tunnelPh = 0f
    private var tunnelBlur = 0f     // how far the tunnel moved during the shutter (phase units)
    private var discBlurDeg = 0f    // how far the record turned during the shutter
    private var brakeV = 0f
    private val liquid = Path()
    private val surf = Path()
    private var liquidTop = 0f
    private val frameL = Path()
    private val frameR = Path()
    private val seg = Path()
    private val pmL = PathMeasure()
    private val pmR = PathMeasure()
    private val frameKey = RectF()
    private val frameInner = Path()
    private var coverS = 1f
    private var coverV = 0f
    // gearbox fx
    private var clutchV = 0f          // 0..1 smoothed clutch-in (frame disengages)
    private var slipPh = 0f           // dash phase of the slipping frame
    private var blipV = 0f            // smoothed blip (head flare)
    private var lastBlipPunch = false
    private var downAge = 9f          // seconds since the last downshift implosion started
    private var lastDownEvents = -1
    private var downLanded = true
    private var lastClutchLogged = false
    private val slipDash = FloatArray(2)
    private var lastLaunchPunch = 0
    private val pos = FloatArray(2)
    private val tan = FloatArray(2)
    private val tunnelRect = RectF()

    /** GAS: liquid filling the screen from the bottom, full width. Nearly empty at idle, ~90 % of the height floored. */
    private fun buildLiquid(area: RectF, level: Float, tilt: Float) {
        liquid.rewind(); surf.rewind()
        val h = area.height()
        val lv = level.coerceIn(0f, 1.05f)
        val base = area.bottom - frameWidth(area) * 2f - (0.02f + 0.86f * lv) * h   // floored: ~90 % of the screen
        val amp = h * (0.005f + 0.012f * lv)
        val sea = seaV
        val swellAmp = h * 0.03f * sea                          // long rolling swells
        val chopAmp = h * 0.009f * sea * sqrt(sea)              // short choppy waves on top, only really at speed
        val n = 120
        liquid.moveTo(area.left, area.bottom)
        crests = 0
        var y2 = 0f; var y1 = 0f; var x1 = 0f
        for (i in 0..n) {
            val u = i.toFloat() / n
            val x = area.left + u * area.width()
            // a sharpened swell (crests pointier than troughs, like real waves): 1 - |sin| style peak
            val sw = sin(u * 8.2f + swellPh)
            val swell = swellAmp * (sw * 0.55f - (1f - kotlin.math.abs(sw)) * 0.6f) + swellAmp * 0.6f * sin(u * 3.1f + swellPh * 0.55f)
            val chop = chopAmp * (sin(u * 41f + chopPh) * 0.6f + sin(u * 67f - chopPh * 1.3f) * 0.4f)
            val y = base + tilt * (u - 0.5f) + amp * (sin(u * 9.4f + wavePh) * 0.6f + sin(u * 17.1f - wavePh * 1.6f) * 0.4f) + swell + chop +
                (if (pulseN > 0) pulseAt(u, area.width() / h, h) else 0f)
            liquid.lineTo(x, y)
            if (i == 0) surf.moveTo(x, y) else surf.lineTo(x, y)
            // remember the crests (local highs) for whitecaps
            if (i >= 2 && y1 < y2 && y1 <= y && crests < crestX.size) { crestX[crests] = x1; crestY[crests] = y1; crests++ }
            y2 = y1; y1 = y; x1 = x
        }
        liquid.lineTo(area.right, area.bottom); liquid.close()
        liquidTop = base
    }

    private val liquidCols = IntArray(9)
    private val surfCols = IntArray(9)

    /** GAS in the cover's colours (same palette and drift as the ring): fuller and brighter the harder you press. */
    private fun drawLiquid(c: Canvas, thr: Float, boost: Float) {
        val b = boost.coerceIn(0f, 1f)
        val n = liquidCols.size - 1
        for (i in 0..n) {
            val col = palAt(i.toFloat() / n)
            liquidCols[i] = FxColors.alpha(col, (90 + 70 * thr).toInt())
            surfCols[i] = FxColors.lerp(col, Color.WHITE, 0.35f + 0.4f * b)
        }
        val w = width.toFloat()
        fill.shader = LinearGradient(0f, 0f, w, 0f, liquidCols, null, Shader.TileMode.CLAMP)
        c.drawPath(liquid, fill)
        // darker towards the bottom so it reads as depth, not a flat band
        fill.shader = LinearGradient(0f, liquidTop, 0f, liquidTop + height * 0.45f, Color.TRANSPARENT, FxColors.alpha(bgColor(), 150), Shader.TileMode.CLAMP)
        c.drawPath(liquid, fill)
        // boost: the liquid lights up
        if (b > 0.01f) {
            fill.shader = LinearGradient(0f, 0f, w, 0f, palGradient().copyOf(), null, Shader.TileMode.CLAMP)
            fill.alpha = (b * 110).toInt()
            fill.blendMode = BlendMode.PLUS
            c.drawPath(liquid, fill)
            fill.blendMode = null; fill.alpha = 255
        }
        fill.shader = null
        val sw = min(width, height) * 0.008f
        line.shader = LinearGradient(0f, 0f, w, 0f, surfCols, null, Shader.TileMode.CLAMP)
        line.blendMode = BlendMode.PLUS; line.alpha = 70; line.strokeWidth = sw * 4f
        c.drawPath(surf, line)
        line.blendMode = null; line.alpha = 255; line.strokeWidth = sw
        c.drawPath(surf, line)
        line.shader = null
        drawWhitecaps(c, sw)
    }

    /** At speed the biggest crests break: bright foam on top and spray flung backwards off them. */
    private fun drawWhitecaps(c: Canvas, sw: Float) {
        val sea = seaV
        if (sea < 0.3f || crests == 0) return
        val k = ((sea - 0.3f) / 0.7f).coerceIn(0f, 1f)
        glow.style = Paint.Style.FILL; glow.blendMode = BlendMode.PLUS
        for (i in 0 until crests) {
            val x = crestX[i]; val y = crestY[i]
            // each crest flickers on and off on its own rhythm (not all at once)
            val f = 0.5f + 0.5f * sin(chopPh * 0.7f + i * 2.39f)
            if (f < 0.45f) continue
            val a = k * (f - 0.45f) / 0.55f
            val col = FxColors.lerp(palAt((x / width.coerceAtLeast(1)).coerceIn(0f, 1f)), Color.WHITE, 0.6f)
            glow.color = FxColors.alpha(col, (a * 120).toInt()); c.drawCircle(x, y, sw * 3.2f, glow)
            glow.color = FxColors.alpha(Color.WHITE, (a * 200).toInt()); c.drawCircle(x, y, sw * 1.2f, glow)
            // spray: a few droplets thrown up and back (left), drifting with the chop
            for (d in 1..3) {
                val t = ((chopPh * 0.9f + i * 0.37f + d * 0.31f) % 1f)
                val dx = -t * sw * (10f + 14f * k) * d * 0.6f
                val dy = -sw * (6f + 8f * k) * (t * (1.2f - t)) * d * 0.7f
                glow.color = FxColors.alpha(Color.WHITE, (a * (1f - t) * 170).toInt())
                c.drawCircle(x + dx, y + dy, sw * (0.9f - 0.2f * d), glow)
            }
        }
        glow.blendMode = null
    }

    /** SPEED (feel): rounded frames rushing out of the visualizer to the edges; faster, brighter and denser with speed. */
    private fun drawTunnel(c: Canvas, area: RectF, x: Float, y: Float, sk: Float) {
        if (sk < 0.02f) return
        val n = 4 + (sk * 4f).toInt()
        line.shader = null; line.blendMode = BlendMode.PLUS
        // motion blur: each frame drawn at several points along where it travelled this frame
        val samples = (tunnelBlur * 60f).toInt().coerceIn(1, 5)
        for (i in 0 until n) for (k in 0 until samples) {
            val f = (i + tunnelPh - (if (samples > 1) tunnelBlur * k / (samples - 1) else 0f)) / n
            if (f <= 0f) continue
            val s = f * f
            tunnelRect.set(x + (area.left - x) * s, y + (area.top - y) * s, x + (area.right - x) * s, y + (area.bottom - y) * s)
            line.strokeWidth = 1f + s * min(area.width(), area.height()) * 0.012f
            line.color = FxColors.alpha(palAt(f), (sin(PI * f).toFloat() * (20f + 60f * sk) / samples).toInt())
            val cr = min(tunnelRect.width(), tunnelRect.height()) * 0.08f
            c.drawRoundRect(tunnelRect, cr, cr, line)
        }
        line.blendMode = null
    }

    private val speedLines = SpeedLines()
    private var linePunch = 0f
    private var lastLaunchLines = -1
    private val linePaths = Array(SpeedLines.TONES) { Path() }

    /**
     * SPEED (rush): anime speed lines. Thin wedges from beyond the edges pointing at the record, in the cover's
     * colours, added on top like light (so they glow over the tunnel instead of painting black streaks), and
     * fading out towards their tips. One path + one radial-fade shader per colour keeps it cheap.
     */
    private fun drawSpeedLines(c: Canvas, area: RectF, x: Float, y: Float, rs: Float) {
        val sl = speedLines
        if (sl.active == 0) return
        val far = maxOf(hypot(area.left - x, area.top - y), hypot(area.right - x, area.top - y),
            hypot(area.left - x, area.bottom - y), hypot(area.right - x, area.bottom - y))
        val outer = far * 1.05f
        for (p in linePaths) p.rewind()
        // alpha can't vary per wedge inside one path, so only wedges that are clearly visible go in; the
        // snap-in/fade comes from wedges dropping in and out between frames
        for (i in 0 until sl.active) {
            if (sl.alpha[i] < 0.25f) continue
            val a = sl.angle[i]; val hw = sl.width[i]
            val tip = maxOf(far * sl.reach[i], rs * 1.6f)
            val p = linePaths[sl.tone[i]]
            p.moveTo(x + cos(a) * tip, y + sin(a) * tip)
            p.lineTo(x + cos(a - hw) * outer, y + sin(a - hw) * outer)
            p.lineTo(x + cos(a + hw) * outer, y + sin(a + hw) * outer)
            p.close()
        }
        fill.blendMode = BlendMode.PLUS
        val inner = (rs * 1.6f / outer).coerceIn(0f, 0.9f)
        for (t in 0 until SpeedLines.TONES) {
            if (linePaths[t].isEmpty) continue
            val col = FxColors.lerp(palAt(t / SpeedLines.TONES.toFloat() + 0.15f), Color.WHITE, 0.35f)
            fill.shader = RadialGradient(x, y, outer,
                intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, FxColors.alpha(col, 70), FxColors.alpha(col, 150)),
                floatArrayOf(0f, inner, (inner + 1f) / 2f, 1f), Shader.TileMode.CLAMP)
            c.drawPath(linePaths[t], fill)
        }
        fill.shader = null; fill.blendMode = null
    }

    /** Hard brake: icy cold creeps in from the edges. */
    private fun drawBrakeVignette(c: Canvas, area: RectF) {
        if (brakeV < 0.02f) return
        val rad = maxOf(area.width(), area.height()) * 0.75f
        fill.shader = RadialGradient(area.centerX(), area.centerY(), rad,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, FxColors.alpha(FxColors.ICE, (brakeV * 120).toInt())),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(area, fill)
        fill.shader = null
    }

    /** ENGINE: the frame around the whole screen. Fills from the bottom centre up both sides and meets at the top at redline. */
    private fun drawFrame(c: Canvas, area: RectF, rev: Float, braking: Boolean) {
        val sw = frameWidth(area)
        buildFrame(area, sw)
        line.shader = null; line.color = FxColors.alpha(TRACK, 170); line.strokeWidth = sw
        c.drawPath(frameL, line); c.drawPath(frameR, line)
        if (rev < 0.01f) return
        val red = rev > 0.88f
        // the cover's colours climbing the frame (half the palette bottom -> top, drifting with the ring);
        // icy while braking hard, like the rest of the screen
        val n = revCols.size - 1
        for (i in 0..n) revCols[i] = if (braking) FxColors.lerp(FxColors.ICE, Color.WHITE, i.toFloat() / n * 0.6f)
            else FxColors.lerp(palAt(i * 0.5f / n), Color.WHITE, 0.15f + 0.35f * (i.toFloat() / n) * rev)
        val grad = LinearGradient(0f, area.bottom, 0f, area.top, revCols, null, Shader.TileMode.CLAMP)
        for (pass in 0..1) {
            line.shader = grad
            if (pass == 0) {
                line.blendMode = BlendMode.PLUS; line.strokeWidth = sw * 2.8f
                // redline: the glow pulses with the beat when stopped, steady bright while moving (no flashing)
                line.alpha = if (red) (110 + 100 * (if (stoppedMode) particles.pulse else 0.5f)).toInt().coerceAtMost(255) else 70
            } else {
                line.blendMode = null; line.strokeWidth = sw; line.alpha = 255
            }
            // clutch in: the two halves pull apart at the bottom, dim, and the bar breaks into a sliding
            // dashed line (the drive is "slipping"); clutch out snaps it solid again
            val gap = clutchV * sw * 6f
            if (clutchV > 0.02f) {
                line.alpha = (line.alpha * (1f - 0.4f * clutchV)).toInt()
                slipDash[0] = sw * (1.6f + 4f * (1f - clutchV)); slipDash[1] = sw * 1.4f * clutchV + 0.01f
                line.pathEffect = android.graphics.DashPathEffect(slipDash, slipPh * sw * 6f)
            }
            seg.rewind(); pmL.getSegment(gap, maxOf(gap, pmL.length * rev), seg, true); c.drawPath(seg, line)
            seg.rewind(); pmR.getSegment(gap, maxOf(gap, pmR.length * rev), seg, true); c.drawPath(seg, line)
            line.pathEffect = null
        }
        line.shader = null; line.alpha = 255; line.blendMode = null
        if (rev > 0.04f) { head(c, pmL, rev, sw, red, braking); head(c, pmR, rev, sw, red, braking) }
    }

    /** Bright head where the rev bar ends. */
    private val revCols = IntArray(5)

    private fun head(c: Canvas, pm: PathMeasure, rev: Float, sw: Float, red: Boolean, braking: Boolean) {
        pm.getPosTan(pm.length * rev, pos, tan)
        glow.style = Paint.Style.FILL
        glow.blendMode = BlendMode.PLUS
        val halo = if (braking) FxColors.ICE else palAt(0.5f * rev)
        glow.color = FxColors.alpha(halo, if (red) 170 else 90); c.drawCircle(pos[0], pos[1], sw * (if (red) 2.6f else 2f), glow)
        if (blipV > 0.05f) {
            // rev-match blip: the head flares (wide soft bloom + hot core), riding the revs up and back down
            glow.color = FxColors.alpha(halo, (blipV * 120).toInt()); c.drawCircle(pos[0], pos[1], sw * (3f + 6f * blipV), glow)
            glow.color = FxColors.alpha(FxColors.lerp(halo, Color.WHITE, 0.5f), (blipV * 200).toInt()); c.drawCircle(pos[0], pos[1], sw * (1.2f + 1.6f * blipV), glow)
        }
        glow.blendMode = null
        glow.color = Color.WHITE; c.drawCircle(pos[0], pos[1], sw * 0.75f, glow)
    }

    private fun frameWidth(area: RectF) = min(area.width(), area.height()) * 0.018f

    /** Two half-frames from the bottom centre to the top centre (rounded corners), cached per area. */
    private fun buildFrame(area: RectF, sw: Float) {
        if (frameKey == area) return
        frameKey.set(area)
        val r = RectF(area.left + sw, area.top + sw, area.right - sw, area.bottom - sw)
        val rc = min(r.width(), r.height()) * 0.06f
        val cx = r.centerX()
        frameR.rewind()
        frameR.moveTo(cx, r.bottom); frameR.lineTo(r.right - rc, r.bottom)
        frameR.arcTo(RectF(r.right - 2 * rc, r.bottom - 2 * rc, r.right, r.bottom), 90f, -90f, false)
        frameR.lineTo(r.right, r.top + rc)
        frameR.arcTo(RectF(r.right - 2 * rc, r.top, r.right, r.top + 2 * rc), 0f, -90f, false)
        frameR.lineTo(cx, r.top)
        frameL.rewind()
        frameL.moveTo(cx, r.bottom); frameL.lineTo(r.left + rc, r.bottom)
        frameL.arcTo(RectF(r.left, r.bottom - 2 * rc, r.left + 2 * rc, r.bottom), 90f, 90f, false)
        frameL.lineTo(r.left, r.top + rc)
        frameL.arcTo(RectF(r.left, r.top, r.left + 2 * rc, r.top + 2 * rc), 180f, 90f, false)
        frameL.lineTo(cx, r.top)
        pmL.setPath(frameL, false); pmR.setPath(frameR, false)
        frameInner.rewind()
        frameInner.addRoundRect(RectF(r.left + sw / 2, r.top + sw / 2, r.right - sw / 2, r.bottom - sw / 2), rc, rc, Path.Direction.CW)
    }

    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bmp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    companion object {
        val BG = Color.rgb(8, 8, 14)
        val TRACK = Color.rgb(42, 45, 56)
        val DIM = Color.rgb(170, 175, 190)
        val WARN = Color.rgb(255, 176, 32)
        val BOLD: Typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        const val SPEED_FULL = 130f   // visual km/h where the speed looks peak (real: SPEED_TOP)
        const val SPEED_TOP = 300f    // real km/h that looks like SPEED_FULL
        const val VIS_SPEED = SPEED_FULL / SPEED_TOP   // real km/h -> visual km/h (100 real looks like ~43)
        const val SWAP_SECONDS = 0.9f
        const val SHUTTER = 0.8f      // motion blur: share of a frame the virtual shutter is open (film is 0.5)
        const val DOWN_COLLAPSE = 0.32f  // s for the downshift ring to fall in onto the record
        const val PULSE_SPEED = 0.55f   // blip waves: screen widths per second
        const val PULSE_LIFE = 2.2f     // s until a blip wave has died out
        val SEC_NAMES = arrayOf("logic", "bg", "particles", "fx", "style", "fg", "-", "post")
        const val CAR_FPS = 30
        const val APP_FPS = 60         // Android Auto streams the car screen at 30 fps (FrameRateLimit: max 30)
        const val DISC_RPM = 6f        // cover spin while music plays, parked
        const val DISC_RPM_MAX = 160f  // ... and at SPEED_TOP (300 km/h real): really fast
        const val RECLAIM = 0.3f      // full screen: margins up to this share of the surface are host buttons, not other apps
        const val BIG_SHRINK = 0.12f  // full screen: a visible area this much smaller (share of the surface) is a new layout, not buttons
        /** Widest full-screen visible area per surface size, kept across Stop / Play (a new renderer each time). */
        private val WIDEST = java.util.concurrent.ConcurrentHashMap<Long, RectF>()
        const val SWAP_SPLIT = 0.4f   // share of the swap spent spinning the old record away
        const val ORB_SCALE = 1.25f   // Orb style: ring radius vs. the classic record
        const val ORB_DISC = 0.42f    // Orb style: the record's radius inside the ring
        const val RING_PTS = 128
        const val STYLE_LABEL_S = 1.5f  // how long the style name shows after a switch      // points around the Trap / Orb outlines
        const val TRAP_LAYERS = 6
    }
}

/** Audio energy scaled by the full-mode amount (so beat reactions fade out completely while moving). */
private fun AudioEnergy.scaled(k: Float) = AudioEnergy(bass * k, mid * k, high * k)

// --- fast trig for the per-dot / per-point maths (thousands per frame): a 4096-entry table, ~0.0015 rad steps
private const val TRIG_N = 4096
private val SIN_TABLE = FloatArray(TRIG_N) { kotlin.math.sin(2 * PI * it / TRIG_N).toFloat() }
private const val TRIG_K = (TRIG_N / (2 * PI)).toFloat()
private fun fsin(x: Float): Float = SIN_TABLE[(x * TRIG_K).toInt() and (TRIG_N - 1)]   // two's complement: wraps negatives too
private fun fcos(x: Float): Float = SIN_TABLE[(x * TRIG_K + TRIG_N / 4).toInt() and (TRIG_N - 1)]
/** Angles of the RING_PTS outline points (starting at the bottom), precomputed. */
private val RING_COS = FloatArray(FxRenderer.RING_PTS) { kotlin.math.cos(PI / 2 + 2 * PI * it / FxRenderer.RING_PTS).toFloat() }
private val RING_SIN = FloatArray(FxRenderer.RING_PTS) { kotlin.math.sin(PI / 2 + 2 * PI * it / FxRenderer.RING_PTS).toFloat() }
