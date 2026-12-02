package ture.mwdrive

import android.content.Context
import android.os.SystemClock
import ture.mwdrive.audio.DriveBrain
import ture.mwdrive.audio.FxTelemetry
import ture.mwdrive.audio.Motion
import ture.mwdrive.audio.SfxPlayer
import ture.mwdrive.audio.SfxSynth
import ture.mwdrive.audio.ThrottleCal
import ture.mwdrive.demo.DemoDrive
import ture.mwdrive.obd.ObdClient
import ture.mwdrive.obd.SignalSmoother
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * The driving -> mix pipeline (OBD connection, DriveBrain, ~60 Hz control loop, impact SFX), independent of which
 * player makes the sound. Every component that needs it (the Spotify effect service, the Android Auto
 * dashboard, ...) calls [acquire] when it starts and [release] when it stops; it runs while anyone holds it.
 * Output: [DriveState.fx] (the current Mix + debug values). Audio sinks collect that.
 */
object DriveEngine {
    private var refs = 0
    private var scope: CoroutineScope? = null
    private var obd: ObdClient? = null
    @Volatile private var sfx: SfxPlayer? = null
    private var saveCalOnRelease: (() -> Unit)? = null
    private var motion: Motion? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    @Synchronized
    fun acquire(ctx: Context) {
        DriveState.init(ctx)
        if (refs++ > 0) return
        val app = ctx.applicationContext
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val o = ObdClient(app)
        scope = sc; obd = o
        val brain = DriveBrain()
        // phone motion: corner G for panning, jolts for bumps
        val mo = Motion(app).also { motion = it; it.start() }
        mo.onBump = { strength -> if (DriveState.settings.value.bumpThud) synchronized(brain) { brain.triggerBump(strength) } }

        // impact sounds: rendered off the main thread (again whenever the sound set changes), then triggered by
        // the brain's event counters
        sc.launch(Dispatchers.Default) {
            DriveState.settings.collectLatest { st ->
                val style = if (st.sciFiSounds) SfxSynth.Style.SCIFI else SfxSynth.Style.CINEMATIC
                if (sfx?.style == style) return@collectLatest
                val p = SfxPlayer(app, style)
                if (scope === sc) { val old = sfx; sfx = p; old?.release() } else p.release()
            }
        }
        sc.launch {
            var seen = DriveState.fx.value.mix
            DriveState.fx.collect { f ->
                val m = f.mix
                val st = DriveState.settings.value
                val p = sfx
                if (p != null && st.sfx) {
                    // impact sounds rise with speed too, so they aren't lost in road noise
                    val road = if (st.speedVolume) (f.speedKmh / 130f).coerceIn(0f, 1f) else 0f
                    val v = (st.sfxVolume * (1f + 0.6f * road)).coerceAtMost(1f)
                    if (m.brakeEvents != seen.brakeEvents) p.play(SfxSynth.Sound.BRAKE, v)
                    if (m.launchEvents != seen.launchEvents) {
                        p.play(SfxSynth.Sound.LAUNCH, v)   // right away: waiting for the beat felt laggy
                    }
                    if (m.crackleEvents != seen.crackleEvents) p.play(SfxSynth.Sound.CRACKLE, v * (0.45f + 0.5f * m.crackleSize))
                    if (m.bumpEvents != seen.bumpEvents) p.play(SfxSynth.Sound.THUD, v * 0.8f)
                    if (m.shiftEvents != seen.shiftEvents) p.play(SfxSynth.Sound.SHIFT, v)
                    if (m.nitroEvents != seen.nitroEvents) p.play(SfxSynth.Sound.NITRO, v * 0.7f)
                    if (m.riserEvents != seen.riserEvents) p.play(SfxSynth.Sound.RISER, v * 0.55f)
                    if (m.riserStopEvents != seen.riserStopEvents) p.fadeOut(SfxSynth.Sound.RISER)
                    if (m.blowoffEvents != seen.blowoffEvents) p.play(SfxSynth.Sound.BLOWOFF, v * 0.8f)
                    if (m.speedEvents != seen.speedEvents) p.play(SfxSynth.Sound.SWOOSH, v * 0.6f)
                }
                seen = m
            }
        }

        // throttle range: learned per car (per OBD adapter) and kept between drives; the demo has its own
        var cal = ThrottleCal()
        var calAddr: String? = null
        var calSavedAt = 0L
        fun saveCal(force: Boolean = false) {
            val a = calAddr ?: return
            val now = SystemClock.elapsedRealtime()
            if (cal.dirty && (force || now - calSavedAt > 5000)) {
                DriveState.saveThrottleCal(app, a, cal.idle, cal.wot); cal.markSaved(); calSavedAt = now
            }
        }
        saveCalOnRelease = { saveCal(force = true) }
        sc.launch {
            DriveState.obdAddress.collect { a ->
                saveCal(force = true)
                calAddr = a
                cal = a?.let { DriveState.loadThrottleCal(app, it) }?.let { (i, w) -> ThrottleCal(i, w) } ?: ThrottleCal()
                if (a == null) o.stop() else o.start(sc, a)
            }
        }
        var throttle = 0f
        var obdHz = 0f
        var lastSampleTs = 0L
        // OBD only answers ~10-20 times a second: the 60 Hz loop reads these instead of the raw steps
        val smoothSpeed = SignalSmoother(min = 0f)
        val smoothRpm = SignalSmoother(min = 0f, trend = 0.8f)
        val smoothThr = SignalSmoother(min = 0f, max = 1f, trend = 0.5f)   // pedal stabs: don't overshoot much
        sc.launch {
            DriveState.car.collect { c ->
                if (!c.connected) { smoothSpeed.reset(); smoothRpm.reset(); smoothThr.reset(); return@collect }
                if (DriveState.demo.value && DemoDrive.mustStop(c)) DriveState.demo.value = false   // real car moving: demo off
                if (lastSampleTs > 0 && c.timestamp > lastSampleTs) obdHz = obdHz * 0.8f + 0.2f * (1000f / (c.timestamp - lastSampleTs))
                lastSampleTs = c.timestamp
                if (!DriveState.sim.value.enabled && !DriveState.demo.value) {
                    throttle = brain.onSample(c.speedKmh, c.throttleRaw, c.rpm, c.timestamp, DriveState.settings.value, cal)
                    saveCal()
                    val now = SystemClock.elapsedRealtime()
                    smoothSpeed.onSample(c.speedKmh, c.timestamp, now)
                    smoothRpm.onSample(c.rpm, c.timestamp, now)
                    smoothThr.onSample(throttle, c.timestamp, now)
                }
            }
        }
        var lastHit = DriveState.sim.value.hitCount
        var lastShift = DriveState.sim.value.shiftCount
        sc.launch {
            DriveState.sim.collect { s ->
                if (s.enabled) brain.onSample(s.speedKmh, 0f, s.rpm, SystemClock.elapsedRealtime(), DriveState.settings.value)
                if (s.hitCount != lastHit) { lastHit = s.hitCount; brain.triggerHit() }
                if (s.shiftCount != lastShift) { lastShift = s.shiftCount; brain.triggerShift() }
            }
        }
        // Demo mode: scripted drive, physics at 100 Hz, published to the brain at ~30 Hz.
        var demo: DemoDrive? = null
        var demoThrottle = 0f
        sc.launch {
            DriveState.demo.collectLatest { on ->   // a new value cancels the running loop
                if (!on) { demo = null; return@collectLatest }
                if (DemoDrive.mustStop(DriveState.car.value)) { DriveState.demo.value = false; return@collectLatest }
                val d = DemoDrive().also { demo = it }
                val demoCal = ThrottleCal()
                var lastNs = SystemClock.elapsedRealtimeNanos()
                var acc = 0.0
                while (true) {
                    delay(33)
                    val nowNs = SystemClock.elapsedRealtimeNanos()
                    acc += ((nowNs - lastNs) / 1e9).coerceAtMost(0.2); lastNs = nowNs
                    if (DriveState.sim.value.enabled) { acc = 0.0; continue }   // the phone test drive has priority
                    while (acc >= 0.01) { d.step(0.01); acc -= 0.01 }
                    demoThrottle = brain.onSample(d.speedKmh, d.throttleRaw, d.rpm, SystemClock.elapsedRealtime(), DriveState.settings.value, demoCal)
                }
            }
        }
        sc.launch {
            var last = SystemClock.elapsedRealtimeNanos()
            while (isActive) {
                delay(16)   // ~60 Hz: effects follow the pedals within a frame
                val now = SystemClock.elapsedRealtimeNanos()
                val dt = (now - last) / 1e9; last = now
                val sim = DriveState.sim.value
                val car = DriveState.car.value
                val d = demo
                val (speed, thr, rpm) = when {
                    sim.enabled -> Triple(sim.speedKmh, sim.throttlePct, sim.rpm)
                    d != null -> Triple(d.speedKmh, demoThrottle, d.rpm)
                    car.connected && smoothSpeed.hasData -> {
                        val ms = SystemClock.elapsedRealtime()
                        Triple(smoothSpeed.value(ms), smoothThr.value(ms), smoothRpm.value(ms))
                    }
                    car.connected -> Triple(car.speedKmh, throttle, car.rpm)
                    else -> Triple(SPEED_WITHOUT_DATA, 0f, 0f)
                }
                val src = when {
                    sim.enabled -> "Simulator"
                    d != null -> DEMO_SOURCE
                    car.connected -> "OBD"
                    else -> "No data (music left open)"
                }
                val live = sim.enabled || d != null || car.connected
                mo.step(dt.toFloat(), speed, now / 1e9, live)
                val st = DriveState.settings.value
                val mix = synchronized(brain) { brain.step(dt, speed, thr, rpm, st, mo.lateral) }
                DriveState.fx.value = FxDebug(mix, speed, thr, rpm, src, if (car.connected) obdHz else 0f)
                // turbo whistle follows the spool continuously
                sfx?.turbo(if (st.sfx && st.turbo) mix.spool else 0f, st.turboVolume * st.sfxVolume)
            }
        }
    }

    @Synchronized
    fun release() {
        if (refs == 0 || --refs > 0) return
        runCatching { saveCalOnRelease?.invoke() }; saveCalOnRelease = null
        scope?.cancel(); scope = null
        obd?.stop(); obd = null
        sfx?.release(); sfx = null
        motion?.stop(); motion = null
    }

    /** FxDebug.source while demo mode drives the engine. */
    const val DEMO_SOURCE = "Demo"

    /** The kick-in boom waits at most this long for the song's next beat. */

    /** With no OBD and no simulator, treat the car as moving so the music isn't stuck muffled. */
    private const val SPEED_WITHOUT_DATA = 100f
}
