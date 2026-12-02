package ture.mwdrive.demo

import ture.mwdrive.CarData

/**
 * Demo mode: a looping scripted drive (~45 s) on the physics [SimCar], so the effects and the Android Auto
 * dashboard can be watched while parked. Output looks like OBD data: speed, rpm and an *absolute*
 * throttle position (idle ~12 %, wide open ~88 %), so it goes through the brain's normal calibration.
 *
 * Script: idle (with a few revs, clutch in) -> full-throttle launch with manual lift-shifts to ~120 km/h -> cruise -> hard brake
 * (held ~2.5 s) to ~40 km/h with heel-toe downshifts (clutch in, throttle blip, down a gear, clutch out)
 * -> short re-acceleration -> gentle stop -> idle -> repeat.
 */
class DemoDrive {
    enum class Phase { IDLE, LAUNCH, CRUISE, HARD_BRAKE, REACCEL, STOP }

    val car = SimCar()
    var phase = Phase.IDLE; private set
    private var phaseT = 0.0
    private var liftT = -1.0        // >= 0 while lifting for a manual shift
    private var downT = -1.0        // >= 0 during a heel-toe downshift
    private var downCool = 0.0
    private var shifted = false

    val speedKmh get() = car.kmh.toFloat()
    val rpm get() = car.rpm.toFloat()
    /** Absolute throttle position like OBD PID 0111 (0..100). */
    val throttleRaw get() = (IDLE_THROTTLE + (WOT_THROTTLE - IDLE_THROTTLE) * car.throttle).toFloat()

    fun step(dt: Double) {
        phaseT += dt
        when (phase) {
            Phase.IDLE -> {
                // waiting at the lights: clutch in, a few revs (shows the standing-still revving fx)
                val blip = REV_BLIPS.any { phaseT >= it && phaseT < it + 0.45 }
                car.clutchIn = phaseT in REV_BLIPS.first() - 0.3..REV_BLIPS.last() + 1.2
                pedals(if (blip) 0.85 else 0.0, 0.3)
                if (phaseT > IDLE_SECONDS) { car.clutchIn = false; car.auto = false; next(Phase.LAUNCH) }
            }
            Phase.LAUNCH -> {
                if (liftT >= 0) {
                    // manual shift: off the gas for a moment, clutch through, back on it
                    liftT += dt
                    pedals(0.0, 0.0)
                    if (liftT > LIFT_SECONDS) liftT = -1.0
                } else {
                    pedals(1.0, 0.0)
                    if (car.rpm > SHIFT_RPM && car.gear < SimCar.GEARS) { liftT = 0.0; car.shiftUp() }
                }
                if (car.kmh >= LAUNCH_TARGET_KMH && liftT < 0) { car.auto = true; next(Phase.CRUISE) }
            }
            Phase.CRUISE -> {
                pedals(0.35, 0.0)
                if (phaseT > CRUISE_SECONDS) next(Phase.HARD_BRAKE)
            }
            Phase.HARD_BRAKE -> {
                car.auto = false
                downCool -= dt
                if (downT < 0) {
                    pedals(0.0, 1.0)
                    if (phaseT > 0.4 && downCool <= 0 && car.gear > 2 && car.rpmInGear(car.gear - 1) < 4300) { downT = 0.0; shifted = false }
                } else {
                    // heel-toe: clutch in, blip with the side of the foot while still braking, down a gear, clutch out
                    downT += dt
                    when {
                        downT < 0.18 -> { car.clutchIn = true; pedals(0.0, 0.85) }
                        downT < 0.40 -> pedals(0.7, 0.85)
                        downT < 0.48 -> { if (!shifted) { car.selectGear(car.gear - 1); shifted = true }; pedals(0.0, 0.85) }
                        else -> { car.clutchIn = false; downT = -1.0; downCool = 0.8 }
                    }
                }
                if (car.kmh <= 40.0) { car.clutchIn = false; downT = -1.0; car.auto = true; next(Phase.REACCEL) }
            }
            Phase.REACCEL -> {
                pedals(1.0, 0.0)
                if (phaseT > REACCEL_SECONDS) next(Phase.STOP)
            }
            Phase.STOP -> {
                pedals(0.0, 0.32)   // ~11 km/h per second: well under the hard-brake threshold
                if (car.kmh < 0.5) next(Phase.IDLE)
            }
        }
        car.step(dt)
    }

    private fun pedals(gas: Double, brake: Double) { car.gasTarget = gas; car.brakeTarget = brake }

    private fun next(p: Phase) { phase = p; phaseT = 0.0 }

    companion object {
        const val IDLE_SECONDS = 9.0
        val REV_BLIPS = doubleArrayOf(3.0, 4.1, 5.0)   // s into the idle: revs on the spot
        const val LIFT_SECONDS = 0.45
        const val SHIFT_RPM = 6100.0
        const val LAUNCH_TARGET_KMH = 120.0
        const val CRUISE_SECONDS = 11.0
        const val REACCEL_SECONDS = 4.0
        const val IDLE_THROTTLE = 12.0
        const val WOT_THROTTLE = 88.0

        /** Safety: a real car that's moving always wins over the demo. */
        fun mustStop(car: CarData): Boolean = car.connected && car.speedKmh > 5f
    }
}
