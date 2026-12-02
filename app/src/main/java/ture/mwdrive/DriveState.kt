package ture.mwdrive

import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/** Latest reading from the OBD adapter. */
data class CarData(
    val connected: Boolean = false,
    val speedKmh: Float = 0f,
    val rpm: Float = 0f,
    val throttleRaw: Float = 0f,   // PID 0111, 0..100 (absolute throttle position, not calibrated)
    val timestamp: Long = 0L,
)

/** Desk-testing input from the phone UI (ignores OBD while enabled). */
data class SimInput(
    val enabled: Boolean = false,
    val speedKmh: Float = 0f,
    val throttlePct: Float = 0f,   // already 0..1
    val rpm: Float = 2000f,
    val hitCount: Int = 0,         // bump to fire a "hard brake" hit
    val shiftCount: Int = 0,       // bump to fire a gear-shift punch
)

data class FxSettings(
    val stoppedMuffle: Boolean = true,   // muffled when standing still, opens up as you pull away
    val openSpeedKmh: Float = 30f,       // speed at which the music is fully open
    val brakeHit: Boolean = true,        // crash-cam style muffle + reverb on hard braking
    val brakeThreshold: Float = 14f,     // km/h lost per second (~0.4 g)
    val throttleBoost: Boolean = true,   // "nitro" push at full throttle (EQ, width, drive, RPM build-up)
    val kickIn: Boolean = true,          // filter riser + whoosh the moment you floor it
    val shiftPunch: Boolean = false,     // dip-and-slam + thump on gear changes (off: shifts are seamless)
    val manualGearbox: Boolean = true,   // a quick lift and back on = gear change (keeps the run going)
    val throttleFilter: Boolean = true,  // rev sweep: a resonant boost that climbs with RPM while you're on it
    val filterAmount: Float = 0.7f,      // 0..1 how strong that sweep is
    val speedVolume: Boolean = true,     // louder with speed to beat road noise
    val speedCurve: List<Float> = ture.mwdrive.audio.SpeedVolume.DEFAULT,   // dB per SpeedVolume.SPEEDS point (calibrated)
    val musicLevelDb: Float = 0f,        // overall music level (-12..+6 dB) on top of everything else
    val sfx: Boolean = true,             // reverby impact sounds (shift, launch, brake, nitro) on top of the music
    val sfxVolume: Float = 0.7f,         // 0..1
    val cameraShake: Boolean = true,     // dashboard visualizer shakes on launch / hard brake / shift / nitro
    // --- immersion extras (all configurable in the app)
    val cornerPan: Boolean = true,       // corners tilt the music to the outside speaker; the inside one gets duller
    val cornerPanDb: Float = 4f,         // how far, at ~0.6 g (0..8 dB)
    val limiterStutter: Boolean = true,  // bouncing off the rev limiter chops the music ("brrrap")
    val stutterDepth: Float = 0.7f,      // 0..1 how deep the chop goes
    val limiterRpm: Float = 6500f,       // where this car's rev limiter cuts in (206 2.0 S16: 6500)
    val pressure: Boolean = true,        // full throttle squeezes the low end (multiband compression): denser, pumping bass
    val pressureAmount: Float = 0.6f,    // 0..1
    val bumpThud: Boolean = true,        // bumps / potholes (phone accelerometer): a dull thud dip + sub knock
    val crackle: Boolean = true,         // exhaust pops & crackles when you lift off from high revs
    val turbo: Boolean = true,           // turbo spool whistle that rises with throttle and revs
    val turboVolume: Float = 0.35f,      // 0..1
    val sciFiSounds: Boolean = true,     // sound set: sci-fi synth (true) or cinematic booms (false)
    val vizStyle: Int = VizStyle.CLASSIC, // dashboard visualizer look (VizStyle)
    val accelReverb: Boolean = true,     // the music gets a reverb tail while the car is really accelerating
    val accelReverbAmount: Float = 0.8f, // 0..1 how wet it gets on a hard pull
)

/** Looks for the dashboard visualizer (FxRenderer). The gauges (frame, gas, speed) are the same in all of them. */
object VizStyle {
    const val CLASSIC = 0   // spinning record + rainbow bar ring
    const val TRAP = 1      // record + stacked colour "blob" rings that pump with the bass, white dust
    const val ORB = 2       // glowing white ring that dents with the music, a dotted wave mesh inside
    val NAMES = listOf("Classic", "Trap", "Orb")
    fun next(s: Int) = (s + 1) % NAMES.size
    fun name(s: Int) = NAMES.getOrElse(s) { NAMES[0] }
}

/** The mix the audio processor glides towards. */
data class Mix(
    val cutoffHz: Float = 20000f,
    val cutoffRelease: Float = 0.45f, // seconds; how fast the filter opens back up
    val resonance: Float = 0.9f,      // low-pass Q
    val highpassHz: Float = 20f,
    val gain: Float = 1f,
    val wet: Float = 0f,
    val presenceDb: Float = 0f,       // ~3 kHz
    val bassDb: Float = 0f,           // low shelf ~110 Hz
    val airDb: Float = 0f,            // high shelf ~9 kHz
    val width: Float = 1f,            // stereo side gain
    val drive: Float = 0f,            // 0..1 saturation
    val whoosh: Int = 0,              // counter; = launchEvents (kept for older readers)
    // Event counters: each bump = one event. Sinks (SFX, visualizers) react to changes.
    val launchEvents: Int = 0,        // kick-in (floored it)
    val shiftEvents: Int = 0,         // gear change under load
    val brakeEvents: Int = 0,         // hard brake engaged
    val nitroEvents: Int = 0,         // boost reached MAX
    val riserEvents: Int = 0,         // a full-throttle pull got going: start the acceleration riser
    val riserStopEvents: Int = 0,     // the pull ended (lift / shift / brake): fade the riser out
    val blowoffEvents: Int = 0,       // lifted off after a hard pull: turbo blow-off
    val speedEvents: Int = 0,
    val gearEvents: Int = 0,          // any detected gear change (visual shockwave only: no sound, no music dip)         // passed 50 / 100 / 150 km/h while accelerating: swoosh
    val boost: Float = 0f,            // 0..1, for display
    val label: String = "Cruising",
    val sweepHz: Float = 1000f,       // rev sweep: resonant boost that rides the revs at full throttle
    val sweepDb: Float = 0f,
    // immersion extras
    val panDb: Float = 0f,            // + = right louder (pushed right in a corner), - = left
    val stutter: Float = 0f,          // 0..1 rev-limiter chop depth right now
    val pressure: Float = 0f,         // 0..1 low-end squeeze right now
    val spool: Float = 0f,            // 0..1 turbo spool right now
    val crackleEvents: Int = 0,       // lifted off from high revs: pops & crackles
    val crackleSize: Float = 0f,      // 0..1 how big the last one was
    val bumpEvents: Int = 0,          // a bump / pothole
    val reverb: Float = 0f,           // 0..1 reverb on the music right now (accelerating)
    // manual gearbox, inferred from rpm vs road speed (see DriveBrain)
    val clutchIn: Boolean = false,    // rpm isn't tied to road speed: clutch pressed / neutral
    val blip: Float = 0f,             // 0..1 rev-match blip on the pedal right now
    val downshiftEvents: Int = 0,     // clutch bit in a lower gear
)

enum class Transport { PLAY_PAUSE, NEXT, PREVIOUS }

/** What Spotify is playing (published by the Spotify bridge). */
data class NowPlaying(
    val title: String = "Nothing playing",
    val artist: String = "",
    val playing: Boolean = false,
    val app: String = "Spotify",
    val art: android.graphics.Bitmap? = null,  // album cover from Spotify's media session, if any
)

data class FxDebug(val mix: Mix = Mix(), val speedKmh: Float = 0f, val throttlePct: Float = 0f, val rpm: Float = 0f, val source: String = "-", val obdHz: Float = 0f)

/** Process-wide state shared by the UI and the media service (same process). */
object DriveState {
    val car = MutableStateFlow(CarData())
    val obdStatus = MutableStateFlow("Off")
    val obdAddress = MutableStateFlow<String?>(null)
    val sim = MutableStateFlow(SimInput())
    /** Demo mode: a scripted drive feeds the engine (source "Demo"). Auto-off if the real car moves. */
    val demo = MutableStateFlow(false)
    val settings = MutableStateFlow(FxSettings())
    val fx = MutableStateFlow(FxDebug())

    val nowPlaying = MutableStateFlow(NowPlaying())
    /** Transport requests from any UI (phone, car FX screen); the active source's handler acts on them. */
    val transport = MutableSharedFlow<Transport>(extraBufferCapacity = 8)
    /** Fires when the user pressed Stop anywhere: the car screen closes itself (see SpotifyAccess.stopAll). */
    val stopRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * Notification access ("track info access") is on. Without it MW Drive can't see Spotify at all, so screens must
     * say so instead of "Nothing playing". Refreshed by SpotifyAccess.checkAccess().
     */
    val trackInfoAccess = MutableStateFlow(true)

    /** Effect access (the DUMP grant) is there. Without it the music effects can't attach to Spotify at all. */
    val effectAccess = MutableStateFlow(true)
    /** Human-readable status of the Spotify effect hookup. */
    val spotifyStatus = MutableStateFlow("Not set up")

    private var loaded = false
    fun init(ctx: Context) {
        if (loaded) return
        loaded = true
        obdAddress.value = prefs(ctx).getString("obd", null)
        val p = prefs(ctx)
        settings.value = settings.value.copy(
            musicLevelDb = p.getFloat("musicLevelDb", settings.value.musicLevelDb),
            // the calibrated curve; before it existed there was one "louder at 130 km/h" value: start from that
            speedCurve = ture.mwdrive.audio.SpeedVolume.decode(p.getString("speedCurve", null))
                ?: ture.mwdrive.audio.SpeedVolume.fromLoudAt130(p.getFloat("speedLoudDb", 8f)),
            speedVolume = p.getBoolean("speedVolume", settings.value.speedVolume),
            sfxVolume = p.getFloat("sfxVolume", settings.value.sfxVolume),
        ).let { d ->
            d.copy(
                cornerPan = p.getBoolean("cornerPan", d.cornerPan), cornerPanDb = p.getFloat("cornerPanDb", d.cornerPanDb),
                limiterStutter = p.getBoolean("limiterStutter", d.limiterStutter), stutterDepth = p.getFloat("stutterDepth", d.stutterDepth),
                // 6600 was the old default (saved along with any other change): move it to the new 6500
                limiterRpm = p.getFloat("limiterRpm", d.limiterRpm).let { if (it == 6600f) d.limiterRpm else it },
                pressure = p.getBoolean("pressure", d.pressure), pressureAmount = p.getFloat("pressureAmount", d.pressureAmount),
                bumpThud = p.getBoolean("bumpThud", d.bumpThud), crackle = p.getBoolean("crackle", d.crackle),
                turbo = p.getBoolean("turbo", d.turbo), turboVolume = p.getFloat("turboVolume", d.turboVolume),
                sciFiSounds = p.getBoolean("sciFiSounds", d.sciFiSounds),
                vizStyle = p.getInt("vizStyle", d.vizStyle).coerceIn(0, VizStyle.NAMES.size - 1),
                accelReverb = p.getBoolean("accelReverb", d.accelReverb),
                accelReverbAmount = p.getFloat("accelReverbAmount", d.accelReverbAmount),
            )
        }
    }

    /** Volume and immersion settings survive restarts (the rest of FxSettings are tuning defaults). */
    fun saveVolumes(ctx: Context, s: FxSettings) {
        prefs(ctx).edit().putFloat("musicLevelDb", s.musicLevelDb).putString("speedCurve", ture.mwdrive.audio.SpeedVolume.encode(s.speedCurve))
            .putBoolean("speedVolume", s.speedVolume).putFloat("sfxVolume", s.sfxVolume)
            .putBoolean("cornerPan", s.cornerPan).putFloat("cornerPanDb", s.cornerPanDb)
            .putBoolean("limiterStutter", s.limiterStutter).putFloat("stutterDepth", s.stutterDepth).putFloat("limiterRpm", s.limiterRpm)
            .putBoolean("pressure", s.pressure).putFloat("pressureAmount", s.pressureAmount)
            .putBoolean("bumpThud", s.bumpThud).putBoolean("crackle", s.crackle)
            .putBoolean("turbo", s.turbo).putFloat("turboVolume", s.turboVolume)
            .putBoolean("sciFiSounds", s.sciFiSounds)
            .putInt("vizStyle", s.vizStyle)
            .putBoolean("accelReverb", s.accelReverb).putFloat("accelReverbAmount", s.accelReverbAmount).apply()
    }

    fun setObdAddress(ctx: Context, address: String?) {
        prefs(ctx).edit().putString("obd", address).apply()
        obdAddress.value = address
    }

    /** Learned throttle range (idle, wide open) of the car behind OBD adapter [address], or null. */
    fun loadThrottleCal(ctx: Context, address: String): Pair<Float, Float>? {
        val v = prefs(ctx).getString("thr_$address", null)?.split(',') ?: return null
        val idle = v.getOrNull(0)?.toFloatOrNull() ?: return null
        return idle to (v.getOrNull(1)?.toFloatOrNull() ?: Float.NaN)
    }

    fun saveThrottleCal(ctx: Context, address: String, idle: Float, wot: Float) {
        prefs(ctx).edit().putString("thr_$address", "$idle,$wot").apply()
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("mwdrive", Context.MODE_PRIVATE)
}
