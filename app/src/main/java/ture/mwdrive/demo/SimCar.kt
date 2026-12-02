package ture.mwdrive.demo

import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min

/**
 * Test car: a Peugeot 206 2.0 S16 / GTi (EW10J4, 1997 cc 16V, 5-speed BE4/5), so the desk test drive and the
 * demo feed the effects with believable speed / rpm / throttle - the same signals the OBD adapter sends.
 *
 * Published figures it is built from: 136-138 hp (101 kW) at 6000 rpm, 190 Nm at 4100 rpm, ~1050 kg, top speed
 * 210 km/h, 0-100 km/h in 8.3-8.4 s, 185/55 R15 tyres, final drive 3.79 (19x72).
 * Not published anywhere we could find, so estimated: the individual gear ratios (chosen so top speed and 0-100
 * land on the figures above), idle (800), drag (Cd 0.33, 2.0 m2). Rev limiter 6500 (an owner's figure).
 *
 * Physics: engine torque through the gearbox to the wheels, minus aero drag, rolling resistance and engine
 * braking; launch clutch slip in 1st; a clutch pedal (free revving); auto or manual shifting.
 */
class SimCar {
    var gasTarget = 0.0      // pedal input 0..1
    var brakeTarget = 0.0
    var auto = true
    /** Manual: clutch pedal down. The engine runs free of the wheels (a blip revs it up, it sags back to idle). */
    var clutchIn = false

    var speedMps = 0.0; private set
    var rpm = IDLE; private set
    var gear = 1; private set
    var throttle = 0.0; private set
    var brake = 0.0; private set
    var shifts = 0; private set     // bumps on every completed gear change (for haptics)

    private var shiftT = 0.0
    private var pendingGear = 1

    val kmh get() = speedMps * 3.6

    fun shiftUp() { if (gear < GEARS && shiftT <= 0) { pendingGear = gear + 1; shiftT = SHIFT_TIME } }

    fun shiftDown() {
        if (gear > 1 && shiftT <= 0 && rpmAt(gear - 1) < REDLINE) { pendingGear = gear - 1; shiftT = SHIFT_TIME }
    }

    /** Manual gear change with the clutch in (no automatic shift delay). */
    fun selectGear(g: Int) { if (clutchIn && g in 1..GEARS && g != gear) { gear = g; shifts++ } }

    fun rpmInGear(g: Int) = rpmAt(g)

    fun step(dt: Double) {
        throttle += (gasTarget - throttle) * min(1.0, dt / 0.04)
        brake += (brakeTarget - brake) * min(1.0, dt / 0.04)

        var drive = throttle
        if (shiftT > 0) {
            shiftT -= dt; drive = 0.0
            if (shiftT <= 0) { gear = pendingGear; shifts++ }
        }

        val wheelRpm = rpmAt(gear)
        // (a timed paddle/auto shift keeps the revs on the old gear until it engages, then they drop: no flare)
        val coupled = !clutchIn
        if (!coupled) {
            // free revving with the clutch in: quick to rise on the pedal, sags back at ~3000 rpm/s
            val free = IDLE + (REDLINE - 300 - IDLE) * throttle
            rpm = if (free > rpm) rpm + (free - rpm) * min(1.0, dt / 0.06) else max(free, rpm - 3000 * dt)
            drive = 0.0
        } else {
            // launch: in 1st below ~2200 rpm the clutch slips, holding the revs up with the pedal
            val target = if (gear == 1 && wheelRpm < 2200) max(wheelRpm, IDLE + (2600 - IDLE) * throttle) else max(wheelRpm, IDLE)
            rpm += (target - rpm) * min(1.0, dt / 0.05)
        }
        if (rpm >= REDLINE) drive = 0.0   // limiter

        val v = speedMps
        val overall = RATIOS[gear - 1] * FINAL
        // engine torque at the wheels: full-load curve x pedal, minus engine braking when off the gas
        // (no engine braking below idle: you'd have the clutch in by then)
        val engineNm = if (coupled) torque(rpm) * drive - (if (wheelRpm > IDLE) (1 - throttle) * engineBrakeNm(rpm) else 0.0) else 0.0
        // front-wheel drive: the tyres can only put down so much (matters in 1st)
        val grip = TRACTION_MU * FRONT_SHARE * MASS * 9.81
        val wheelN = (engineNm * overall * DRIVELINE_EFF / WHEEL_R).coerceIn(-grip, grip)
        val dragN = if (v > 0.1) 0.5 * AIR * CD_A * v * v + ROLL * MASS * 9.81 else 0.0
        val brakeN = brake * 9.5 * MASS                       // ~1 g on a full stamp
        // spinning engine + wheels add effective mass, a lot in the low gears
        val effMass = MASS + (ENGINE_INERTIA * (if (coupled) overall * overall else 0.0) + WHEEL_INERTIA) / (WHEEL_R * WHEEL_R)
        val accel = (wheelN - dragN - (if (v > 0.05) brakeN else 0.0)) / effMass
        speedMps = max(0.0, v + accel * dt)

        if (auto) autoShift()
    }

    private fun autoShift() {
        if (shiftT > 0 || clutchIn) return
        val upAt = min(6250.0, 2300 + throttle * 4000)
        if (gear < GEARS && rpm > upAt) { shiftUp(); return }
        val downAt = 1300 + throttle * 1500   // floor it in a high gear = kickdown
        if (gear > 1 && rpm < downAt && rpmAt(gear - 1) < upAt - 800) shiftDown()
    }

    private fun rpmAt(g: Int) = speedMps / (2 * PI * WHEEL_R) * 60 * RATIOS[g - 1] * FINAL

    /** EW10J4 full-load torque (Nm): 190 at 4100, ~161 at 6000 (= 101 kW), tailing off to the limiter. */
    private fun torque(r: Double): Double {
        val x = TORQUE_RPM; val y = TORQUE_NM
        if (r <= x.first()) return y.first()
        for (i in 1 until x.size) if (r <= x[i]) {
            val f = (r - x[i - 1]) / (x[i] - x[i - 1])
            return y[i - 1] + (y[i] - y[i - 1]) * f
        }
        return y.last()
    }

    /** Closed-throttle drag of the engine (pumping + friction), growing with revs. */
    private fun engineBrakeNm(r: Double) = 10.0 + 20.0 * ((r - IDLE) / (REDLINE - IDLE)).coerceIn(0.0, 1.0)

    companion object {
        const val IDLE = 800.0
        const val REDLINE = 6500.0                          // the 206 2.0's limiter
        const val GEARS = 5
        private const val SHIFT_TIME = 0.35                 // a quick human shift
        private const val FINAL = 3.79                      // 19x72
        private val RATIOS = doubleArrayOf(3.42, 1.95, 1.36, 1.05, 0.85)
        private const val WHEEL_R = 0.292                   // 185/55 R15: 584 mm across
        private const val MASS = 1125.0                     // 1050 kg + driver
        private const val DRIVELINE_EFF = 0.9
        private const val AIR = 1.2
        private const val CD_A = 0.33 * 2.0
        private const val ROLL = 0.012
        private const val TRACTION_MU = 0.95
        private const val FRONT_SHARE = 0.6                 // weight on the driven front wheels while accelerating
        private const val ENGINE_INERTIA = 0.15             // kg m2, flywheel + crank
        private const val WHEEL_INERTIA = 4 * 0.9           // kg m2, four wheels + brakes
        private val TORQUE_RPM = doubleArrayOf(800.0, 1500.0, 2500.0, 3500.0, 4100.0, 5000.0, 6000.0, 6800.0)
        private val TORQUE_NM = doubleArrayOf(120.0, 145.0, 168.0, 184.0, 190.0, 183.0, 161.0, 138.0)
    }
}
