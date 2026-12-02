package ture.mwdrive.audio

import ture.mwdrive.FxSettings
import ture.mwdrive.Mix
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Turns real driving into a mix state, borrowing the game's audio language:
 *  - "crash cam" hit (heavy low-pass + reverb tail + duck)  -> hard braking
 *  - muffled/idle music when standing still                  -> opens up as you pull away
 *  - nitro push                                              -> full throttle, in stages:
 *      kick-in : the moment you floor it, the music is choked to a narrow band and rips back open
 *                (filter riser) with a whoosh
 *      build   : the longer you hold it and the higher the revs, the bigger, wider and hotter it gets
 *      shift   : an upshift under load dips the music for a split second, then slams back in
 *  - rev matching (manual)                                   -> a throttle blip with the clutch in (or while
 *      braking) is NOT acceleration: no kick-in, no boost, just a little rev "wah" that follows the blip.
 *      The downshift itself fires when the clutch bites in the lower gear.
 *
 * Clutch state comes from rpm / road speed: in gear that ratio is fixed by the gearbox, so when the two stop
 * matching, the clutch is in (or the box is in neutral); when they match again at a higher ratio, you went down.
 */
class DriveBrain {
    private var hitT = 0.0           // tail time left after braking eases off (or a one-shot hit)
    private var hitCooldown = 0.0
    private var braking = false      // in the hard-brake hold
    private var sampleAge = 0.0      // seconds since the last speed sample
    private var lastTs = 0L
    private var decel = 0.0          // km/h per second, positive = slowing down
    // recent samples (any rate, 1–100 Hz): speed slope + recent rpm peak are measured over a time window
    private val histTs = LongArray(HIST); private val histSpeed = FloatArray(HIST); private val histRpm = FloatArray(HIST)
    private var histN = 0; private var histHead = 0
    private val ownCal = ThrottleCal() // throttle calibration when the caller doesn't bring its own
    private var lastRpm = 0f
    private var rpmMax = 4500f       // grows to the highest revs seen

    private var build = 0.0          // 0..1, grows while you hold full throttle
    private var boost = 0f           // last computed boost 0..1
    private var boosting = false
    private var kickT = 0.0          // time left in the kick-in riser
    private var shiftT = 0.0
    private var whooshes = 0
    private var liftT = -1.0         // manual box: time since you lifted mid-pull (-1 = not lifting)
    private var latched = 0f         // boost held through the lift
    private var slamT = 0.0          // back on it after a shift
    private var gears = 0            // gear changes seen (drives the visual shockwave only)
    private var pullF = 0f           // filter position for the current pull: only climbs, so shifts don't reset it
    private var lastShiftTs = Long.MIN_VALUE / 2
    private var lastThrottle = 0f
    // extra sound events
    private var risers = 0; private var riserStops = 0; private var blowoffs = 0; private var speeds = 0
    private var pullT = 0.0          // seconds of continuous full-throttle pull (riser starts at RISER_AFTER)
    private var riserOn = false
    private var lastSpeedKmh = 0f
    private var lastBoost = 0f
    private var prevThrForBov = 0f
    private var thrRate = 0f         // throttle change per second (pedal stab = early kick-in)
    private var nitroFired = false
    private var launches = 0
    private var shifts = 0
    private var brakes = 0
    private var nitros = 0
    private var downshifts = 0
    // immersion extras
    private var limLvl = 0f          // 0..1 how sure we are the engine is bouncing off the limiter
    private var rpmRateS = 0f        // smoothed rpm change per second
    private var lastStepRpm = 0f
    private var pressureNow = 0f
    private var spoolNow = 0f
    private var thrPeakRecent = 0f   // decaying max of the pedal (a lift = it was high a moment ago, low now)
    private var crackleCool = 0.0
    private var crackles = 0
    private var crackleSize = 0f
    private var bumpT = 0.0
    private var bumpAmt = 0f
    private var bumps = 0
    private var pullAccel = 0.0      // recent real acceleration, km/h per s (from road speed)
    private var sinceKick = 99.0     // s since the last kick-in
    private var liftRpm = 0f         // revs when the pedal came up for a lift-shift
    private var downT = 0.0          // "Downshift" label time left
    // clutch / rev-match tracking (rpm per km/h)
    private var gearRatio = 0f       // rpm / speed of the gear you're in (0 = unknown)
    private var ratioBefore = 0f     // ... of the gear before the clutch went in
    private var clutchFree = false   // rpm isn't tied to road speed right now (clutch in / neutral)
    private var steadySince = -1L    // while clutchFree: since when rpm and speed have matched again
    private var blipping = false     // the pedal is a rev-match blip, not a request for power
    private var blipLvl = 0f
    private var sinceBlip = 99.0     // s since the pedal was last a rev-match blip
    private var kickWait = 0.0       // s the pedal has looked like a kick-in that is still being checked for a blip

    /** Feed each new sample (OBD or simulator). Returns calibrated throttle 0..1 (learned by [cal]). */
    fun onSample(speedKmh: Float, throttleRaw: Float, rpm: Float, ts: Long, s: FxSettings, cal: ThrottleCal = ownCal): Float {
        if (histN > 0 && ts - lastTs > 2000) histN = 0          // a gap: start over
        // speed slope over the last ~0.25 s (works for 10 Hz OBD and 60 Hz simulators alike; integer
        // km/h steps from OBD would make a per-sample derivative spike)
        var ref = -1
        var rpmPeak = rpm
        for (k in 0 until histN) {
            val i = (histHead - 1 - k + HIST) % HIST
            val age = ts - histTs[i]
            if (age <= RPM_WINDOW_MS) rpmPeak = max(rpmPeak, histRpm[i])
            if (age >= SLOPE_WINDOW_MS) { ref = i; break }
            if (age > 2000) break
        }
        if (ref >= 0) {
            val dt = (ts - histTs[ref]) / 1000.0
            val prev = histSpeed[ref]
            decel = (prev - speedKmh) / dt
            // how hard the car is really accelerating lately (km/h per s, decays over ~1 s)
            val sinceLast = if (lastTs > 0) ((ts - lastTs) / 1000.0).coerceIn(0.0, 1.0) else 0.0
            pullAccel = max(-decel, pullAccel * exp(-sinceLast / 1.0))
            // engage on a hard stop; hold for as long as you keep braking hard (hysteresis: 60% of
            // the threshold to stay in), then let go with a short tail
            if (s.brakeHit && !braking && decel > s.brakeThreshold && prev > 15f && hitCooldown <= 0) { braking = true; brakes++ }
            else if (braking && (decel < s.brakeThreshold * 0.6 || !s.brakeHit)) releaseBrake()
        }
        trackClutch(speedKmh, rpm, ts, ref)
        // upshift under load: revs fall sharply while you're still on it
        // (skipped around a manual lift-shift, which is detected from the pedal instead)
        if (boost > 0.3f && liftT < 0 && slamT <= 0 && ts - lastShiftTs > 400 && rpmPeak - rpm > 600f && rpm > 1000f) {
            lastShiftTs = ts; gears++
            if (s.shiftPunch && properPull(rpmPeak)) triggerShift()
        }
        histTs[histHead] = ts; histSpeed[histHead] = speedKmh; histRpm[histHead] = rpm
        histHead = (histHead + 1) % HIST; histN = min(histN + 1, HIST)
        lastTs = ts; lastRpm = rpm; sampleAge = 0.0
        rpmMax = max(rpmMax, rpm)
        return cal.sample(throttleRaw, rpm)
    }

    /**
     * In gear, rpm / speed is fixed by the gear ratio. When it jumps away from the gear's ratio the clutch is in
     * (or it's in neutral): a pedal input then only revs the engine. When the ratio has been steady again for
     * a moment, the clutch is back out: a higher ratio than before is a downshift.
     */
    private fun trackClutch(speedKmh: Float, rpm: Float, ts: Long, ref: Int) {
        if (speedKmh < 20f || rpm < 700f) { gearRatio = 0f; clutchFree = false; steadySince = -1L; return }
        if (ref < 0 || histSpeed[ref] < 20f) return
        val r = rpm / speedKmh
        val rRef = histRpm[ref] / histSpeed[ref]
        val steady = kotlin.math.abs(r / rRef - 1f) < 0.04f && rpm > 1100f
        if (gearRatio <= 0f) { if (steady) gearRatio = r; return }
        if (!clutchFree) {
            if (kotlin.math.abs(r / gearRatio - 1f) > DECOUPLED) { clutchFree = true; ratioBefore = gearRatio; steadySince = -1L }
            else if (steady) gearRatio += (r - gearRatio) * 0.3f
            return
        }
        // clutch is in: wait for rpm to lock to the road again
        if (!steady) { steadySince = -1L; return }
        if (steadySince < 0) steadySince = ts
        if (ts - steadySince < RECOUPLE_MS) return
        clutchFree = false; steadySince = -1L; gearRatio = r
        if (r > ratioBefore * (1f + DECOUPLED)) { downshifts++; downT = 0.45 }   // bit in a lower gear
    }

    /** A gear change worth a sound: shifted from high revs while the car was really accelerating. */
    private fun properPull(rpmBefore: Float) = rpmBefore >= PROPER_SHIFT_RPM && pullAccel >= PROPER_ACCEL

    fun triggerHit() { hitT = 1.5; hitCooldown = 4.0; brakes++ }

    /** A bump / pothole felt by the phone ([strength] 0..1): a short dull thud in the music + a sub knock. */
    fun triggerBump(strength: Float) { if (bumpT <= 0) { bumpT = BUMP_S; bumpAmt = strength.coerceIn(0f, 1f); bumps++ } }

    private fun releaseBrake() { braking = false; hitT = BRAKE_TAIL; hitCooldown = 1.0 }
    fun triggerShift() { if (shiftT <= 0) { shiftT = 0.16; shifts++ } }

    /** [lateralG]: sideways G (+ = pushed right), from the phone's sensors; 0 when unknown. */
    fun step(dt: Double, speedKmh: Float, throttle: Float, rpm: Float, s: FxSettings, lateralG: Float = 0f): Mix {
        hitCooldown -= dt
        sampleAge += dt
        if (braking && sampleAge > 0.8) { decel = 0.0; releaseBrake() }   // data stopped: don't hang muffled

        // --- base: stopped muffle that opens with speed
        val open = if (s.stoppedMuffle) smoothstep((speedKmh / s.openSpeedKmh).coerceIn(0f, 1f)) else 1f
        var cutoff = exp(lerp(ln(900.0), ln(20000.0), open.toDouble())).toFloat()
        var release = 0.45f
        var gain = lerp(0.72, 1.0, open.toDouble()).toFloat()
        var wet = lerp(0.12, 0.0, open.toDouble()).toFloat()
        var label = when {
            open < 0.05f -> "Stopped"
            open < 0.99f -> "Pulling away"
            else -> "Cruising"
        }
        if (speedKmh < 5f && rpm > 2200f && throttle > 0.15f) label = "Revving"   // on the spot (the dashboard shows it)

        // --- full-throttle boost (0.45..0.85 of the calibrated pedal = 0..1)
        // rev-match blip: pedal while the clutch is in, or while braking hard (heel-toe). It revs the engine
        // for a downshift; it doesn't drive the car, so it doesn't count as throttle. Ends when you let go,
        // or when the clutch bites and you stay on it (then it's a normal pull).
        // (not inside a lift-shift mid-pull: getting back on it after an upshift is power, even if the revs
        // haven't visibly locked to the new gear yet)
        val upshifting = liftT >= 0 || slamT > 0
        val matchContext = s.manualGearbox && speedKmh > 15f && !upshifting && (clutchFree || braking || hitT > 0 || decel > 4.0)
        blipping = throttle > 0.2f && !upshifting && (matchContext || (blipping && clutchFree))
        blipLvl += ((if (blipping) throttle else 0f) - blipLvl) * min(1f, (dt / 0.05).toFloat())
        sinceBlip = if (blipping) 0.0 else sinceBlip + dt
        if (blipping && kickT > 0 && kickT > KICK - 0.35) { kickT = 0.0; boosting = false }   // a kick that turned out to be a blip
        val t = if (s.throttleBoost && speedKmh > 5f && !blipping) smoothstep(((throttle - 0.45f) / 0.4f).coerceIn(0f, 1f)) else 0f
        if (dt > 0) thrRate = thrRate + ((throttle - lastThrottle) / dt.toFloat() - thrRate) * min(1f, (dt / 0.05).toFloat())
        lastThrottle = throttle

        // Manual gearbox: lifting mid-pull and getting back on it within SHIFT_WINDOW is a gear change,
        // not the end of the run. Hold the boost through it so there's no new kick-in afterwards.
        var inShift = false
        if (s.manualGearbox) {
            if (liftT < 0 && boosting && t < 0.3f) { liftT = 0.0; latched = boost; liftRpm = max(rpm, lastRpm) }
            if (liftT >= 0) {
                liftT += dt
                when {
                    t > 0.5f -> { liftT = -1.0; slamT = 0.25; gears++; if (s.shiftPunch && properPull(liftRpm)) shifts++ }   // back on it: gear bites
                    liftT > SHIFT_WINDOW -> liftT = -1.0          // really let off
                    else -> inShift = true
                }
            }
        }

        build = when {
            t > 0.5f -> min(1.0, build + dt / 2.5)
            inShift -> build
            else -> max(0.0, build - dt / 0.5)
        }
        val rpmF = ((rpm - 2000f) / max(1500f, rpmMax - 2000f)).coerceIn(0f, 1f)
        // shifts are seamless: through a manual lift the boost holds where it was
        boost = if (inShift) latched else (t * (0.5f + 0.3f * build.toFloat() + 0.2f * rpmF)).coerceIn(0f, 1f)
        // the filter keeps opening across gears instead of falling back with the revs on every upshift
        pullF = when {
            inShift -> pullF
            boost > 0.12f -> maxOf(pullF, rpmF)
            else -> pullF + (rpmF - pullF) * min(1f, (dt / 0.4).toFloat())
        }

        // kick-in: either the boost crosses in, or a fast pedal stab (fires a few frames earlier)
        // kick-in: either the boost crosses in with the pedal near the floor, or a fast pedal stab (a few frames
        // earlier). A gentle pull-away never gets there; and a repeat within a few seconds (e.g. after a slow
        // shift) has to come with real acceleration, so pulling away calmly doesn't boom on every gear.
        sinceKick += dt
        val stab = thrRate > 2.5f && throttle > 0.7f && t > 0.2f && !blipping
        val floored = boost > 0.35f && throttle >= KICK_PEDAL
        val fresh = sinceKick > KICK_REPEAT_S || pullAccel >= PROPER_ACCEL
        val wantKick = !boosting && fresh && (floored || (stab && s.throttleBoost && speedKmh > 5f))
        // Rolling with a manual box, the pedal going down might be a rev-match blip whose clutch OBD hasn't seen
        // yet (the revs only come off the road speed a sample or two later). Hold the kick-in for a moment: a blip
        // shows itself in that time and the boom never plays. Pulling away from a stop has nothing to wait for.
        val mayBeBlip = s.manualGearbox && speedKmh > 15f && !upshifting
        kickWait = if (wantKick && !blipping) kickWait + dt else 0.0
        if (wantKick && (!mayBeBlip || kickWait >= BLIP_CONFIRM_S)) {
            boosting = true; nitroFired = false
            if (s.kickIn) { kickT = KICK; whooshes++; launches++; sinceKick = 0.0 }
        } else if (boosting && boost < 0.12f && !inShift) boosting = false
        if (boosting && !nitroFired && build > 0.9) { nitroFired = true; nitros++ }

        // Full throttle makes the music BIGGER, never smaller: chest-punch bass, presence, and air that keep
        // growing the longer you hold it. Nothing gets filtered away (the limiter catches the peaks).
        val held = build.toFloat()
        var presence = 3.5f * boost
        var bass = (5f + 2f * held) * boost
        var air = (2f + 2.5f * held) * boost
        var q = 0.9f
        var hp = 20f
        var width = 1f + 0.45f * boost
        var drive = 0.35f * boost
        var sweepHz = 1000f
        var sweepDb = 0f

        // rev sweep: a resonant boost on top of the full mix that climbs with the revs (the "wah" of the old
        // filter, but added instead of taking the rest away). pullF only climbs during a pull, so gear
        // changes don't make it fall back.
        if (s.throttleFilter && boost > 0.01f) {
            val f = (s.filterAmount * min(1f, boost / 0.6f)).coerceIn(0f, 1f)
            sweepHz = exp(lerp(ln(500.0), ln(5500.0), pullF.toDouble())).toFloat()
            sweepDb = 7f * f
            drive = 0.35f * boost + 0.2f * f
        }
        gain *= 1f + (0.12f + 0.1f * held) * boost
        if (boost > 0.3f) label = if (build > 0.9) "Full throttle · MAX" else "Full throttle"
        if (blipLvl > 0.05f) {
            // the blip as a little "wah": the rev sweep follows the revs up and back down, then it's gone
            if (s.throttleFilter) {
                val rpmNow = ((rpm - 1000f) / max(1500f, rpmMax - 1000f)).coerceIn(0f, 1f)
                sweepHz = exp(lerp(ln(500.0), ln(5500.0), rpmNow.toDouble())).toFloat()
                sweepDb = max(sweepDb, 4.5f * smoothstep(blipLvl.coerceIn(0f, 1f)))
            }
            if (blipping) label = "Rev match"
        }
        if (downT > 0) { downT -= dt; label = "Downshift" }

        if (kickT > 0) {
            // choke for a moment, then rip the filter open fast
            if (kickT > KICK - 0.09) cutoff = min(cutoff, 1800f)
            release = 0.22f
            kickT -= dt
            label = "Kick-in!"
        }
        if (inShift && s.shiftPunch) {
            // clutch in: music drops back with the revs
            cutoff *= 0.55f; gain *= 0.75f; release = 0.08f
            label = "Shift!"
        }
        if (slamT > 0 && s.shiftPunch) {
            // clutch out: slam back in
            release = 0.05f; gain *= 1.06f
        }
        if (shiftT > 0) {
            shiftT -= dt
            cutoff = min(cutoff * 0.6f, 4500f); gain *= 0.78f; release = 0.08f
            label = "Shift!"
        }

        // volume by speed (road noise): the user's calibrated curve, plus bass and presence that the noise would
        // otherwise mask; then the overall music level. The limiter catches the peaks.
        val roadK = if (s.speedVolume) (speedKmh / 130f).coerceIn(0f, 1.15f).let { it * sqrt(it) } else 0f
        val speedDb = if (s.speedVolume) SpeedVolume.dbAt(s.speedCurve, speedKmh) else 0f
        gain *= dbToGain(speedDb + s.musicLevelDb)
        bass += 3f * roadK; presence += 2f * roadK

        // --- immersion extras
        fun approach(cur: Float, to: Float, tauUp: Double, tauDown: Double) =
            cur + (to - cur) * min(1f, (dt / (if (to > cur) tauUp else tauDown)).toFloat())
        // rev limiter: flat out with the revs PINNED at the limiter -> chop the music. Pinned = right at the
        // limit and no longer climbing (a hard pull passes through the top of the revs still rising: no chop)
        if (dt > 0 && lastStepRpm > 0f) rpmRateS += ((rpm - lastStepRpm) / dt.toFloat() - rpmRateS) * min(1f, (dt / 0.2).toFloat())
        lastStepRpm = rpm
        val atLimiter = s.limiterStutter && throttle > 0.85f && rpm > s.limiterRpm - LIMIT_BAND && rpmRateS < PINNED_RATE && !blipping
        limLvl = approach(limLvl, if (atLimiter) 1f else 0f, 0.2, 0.25)
        val stutter = if (limLvl > 0.5f) s.stutterDepth.coerceIn(0f, 1f) else 0f
        // full throttle squeezes the low end harder the longer you hold it
        pressureNow = approach(pressureNow, if (s.pressure) (boost * (0.6f + 0.4f * held)).coerceIn(0f, 1f) * s.pressureAmount else 0f, 0.15, 0.4)
        // turbo: spools with pedal x revs, a bit lazily, and drops fast when you lift or the clutch goes in
        val rpmT = ((rpm - 1500f) / 4500f).coerceIn(0f, 1f)
        val spoolTo = if (s.turbo && !clutchFree && !inShift && !blipping) throttle.coerceIn(0f, 1f).let { it * sqrt(it) } * (0.25f + 0.75f * rpmT) else 0f
        spoolNow = approach(spoolNow, spoolTo, 0.6, 0.2)
        // crackle: the pedal was well down a moment ago, now it's off, and the revs are high
        thrPeakRecent = max(throttle, thrPeakRecent * exp(-dt / 0.3).toFloat())
        crackleCool -= dt
        if (s.crackle && thrPeakRecent > 0.55f && throttle < 0.2f && rpm > 4000f && crackleCool <= 0 && !braking && sinceBlip > 0.5) {
            crackles++; crackleSize = ((rpm - 4000f) / 2500f).coerceIn(0.3f, 1f); crackleCool = 0.8; thrPeakRecent = 0f
        }
        // corners: tilt the music to the outside (with the G), only when actually driving
        val panDb = if (s.cornerPan && speedKmh > 15f) (lateralG / 0.6f).coerceIn(-1f, 1f) * s.cornerPanDb else 0f
        // bump: a short dull thud
        if (bumpT > 0) {
            bumpT -= dt
            cutoff = min(cutoff, 650f); gain *= 1f - 0.22f * bumpAmt; release = 0.12f
        }

        if (braking || hitT > 0) {
            if (!braking) hitT -= dt
            cutoff = min(cutoff, 480f); release = 0.45f; gain = min(gain, 0.6f); wet = 0.42f; q = 0.9f; hp = 20f
            presence = 0f; bass = 0f; air = 0f; width = 1f; drive = 0f; sweepDb = 0f
            label = "Hard brake hit"
        }
        // --- extra sound events
        if (slamT > 0) slamT -= dt
        val pulling = (t > 0.5f || inShift) && !braking && hitT <= 0   // a gear change doesn't end the pull
        if (pulling) {
            pullT += dt
            if (!riserOn && pullT >= RISER_AFTER) { riserOn = true; risers++ }
        } else {
            pullT = 0.0
            if (riserOn) { riserOn = false; riserStops++ }
        }
        // turbo blow-off: the pedal comes up fast after a hard pull (also on a manual lift-shift)
        // (not in manual mode: there every lift might be a gear change, which should stay seamless)
        if (!s.manualGearbox && prevThrForBov > 0.65f && throttle < 0.3f && lastBoost > 0.4f) blowoffs++
        prevThrForBov = throttle
        lastBoost = maxOf(boost, if (inShift) lastBoost else 0f)
        // reverb while really accelerating (road speed rising, on the gas): a calm pull-away gets a touch, a hard
        // pull gets the full amount; it carries through a gear change and fades out over ~1 s when the pull ends
        // (pullAccel decays), never while braking
        val accelK = smoothstep(((pullAccel.toFloat() - REVERB_FROM) / (REVERB_FULL - REVERB_FROM)).coerceIn(0f, 1f))
        val reverbNow = if (s.accelReverb && !braking && hitT <= 0 && speedKmh > 3f && (throttle > 0.2f || inShift))
            accelK * s.accelReverbAmount.coerceIn(0f, 1f) else 0f
        // speed milestones while accelerating
        for (m in SPEED_MARKS) if (lastSpeedKmh < m && speedKmh >= m && throttle > 0.3f) speeds++
        lastSpeedKmh = speedKmh

        return Mix(
            cutoff, release, q, hp, gain, wet, presence, bass, air, width, drive, whooshes,
            launchEvents = launches, shiftEvents = shifts, brakeEvents = brakes, nitroEvents = nitros,
            gearEvents = gears, riserEvents = risers, riserStopEvents = riserStops, blowoffEvents = blowoffs, speedEvents = speeds,
            boost = boost, label = label, sweepHz = sweepHz, sweepDb = sweepDb,
            clutchIn = s.manualGearbox && clutchFree, blip = blipLvl.coerceIn(0f, 1f), downshiftEvents = downshifts,
            panDb = panDb, stutter = if (braking) 0f else stutter, pressure = if (braking) 0f else pressureNow,
            spool = spoolNow, crackleEvents = crackles, crackleSize = crackleSize, bumpEvents = bumps,
            reverb = reverbNow,
        )
    }

    private fun lerp(a: Double, b: Double, t: Double) = a + (b - a) * t
    private fun dbToGain(db: Float) = 10.0.pow(db / 20.0).toFloat()
    private fun smoothstep(x: Float) = x * x * (3 - 2 * x)

    private companion object {
        const val RISER_AFTER = 0.35          // s of full throttle before the riser starts (after the launch boom)
        val SPEED_MARKS = floatArrayOf(50f, 100f, 150f)
        const val KICK = 0.7
        const val BRAKE_TAIL = 0.6
        const val SHIFT_WINDOW = 1.2
        const val HIST = 128
        const val SLOPE_WINDOW_MS = 150L
        const val RPM_WINDOW_MS = 250L
        const val BUMP_S = 0.18
        const val LIMIT_BAND = 150f           // within this many rpm of the limiter...
        const val PINNED_RATE = 500f          // ...and rising slower than this (rpm/s) = pinned on the limiter
        const val KICK_PEDAL = 0.75f          // calibrated pedal for a kick-in (near the floor)
        const val REVERB_FROM = 1.5f          // km/h per s of real acceleration where the reverb starts
        const val REVERB_FULL = 8f            // ... and is at its full amount (~0-100 in 12 s)
        const val BLIP_CONFIRM_S = 0.15       // a rolling kick-in waits this long to rule out a rev-match blip
        const val KICK_REPEAT_S = 4.0         // a kick-in sooner than this after the last needs real acceleration
        const val PROPER_ACCEL = 5.0          // km/h per s: a real pull (a calm pull-away is ~2-4)
        const val PROPER_SHIFT_RPM = 3500f    // a shift sound needs revs at least this high before the shift
        const val DECOUPLED = 0.12f           // rpm off the gear's rpm/speed by this much = clutch in
        const val RECOUPLE_MS = 100L          // rpm locked to the road this long = clutch out again
    }
}
