package ture.mwdrive.car

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ParticleFieldTest {
    private val loud = AudioEnergy(bass = 0.9f, mid = 0.7f, high = 0.5f)

    @Test fun calmModeWhileMovingIgnoresMusic() {
        val f = ParticleField(capacity = 400)
        var maxSeen = 0
        repeat(600) { i ->
            // pulsing bass while driving: must never burst, pulse or exceed the calm cap
            val bass = if (i % 8 == 0) loud else AudioEnergy(0.1f, 0.1f, 0.1f)
            f.step(0.066f, FieldInputs(throttle = 1f, speedKmh = 120f, rpmNorm = 0.8f, stopped = false), bass)
            maxSeen = maxOf(maxSeen, f.aliveCount)
            assertEquals(0f, f.pulse)
        }
        assertEquals(0, f.bursts)
        assertTrue(maxSeen <= ParticleField.CALM_MAX, "calm mode kept ≤${ParticleField.CALM_MAX}, saw $maxSeen")
        assertTrue(maxSeen > 20, "throttle stream should emit while driving, saw $maxSeen")
    }

    @Test fun stoppedModeFadesInAndReactsToBeats() {
        val f = ParticleField(capacity = 400)
        f.step(0.033f, FieldInputs(stopped = true), AudioEnergy())
        assertTrue(f.full < 0.2f, "mode change fades in, not instant")
        var maxSeen = 0
        repeat(300) { i ->
            val e = if (i % 15 == 0) loud else AudioEnergy(0.15f, 0.3f, 0.2f)
            f.step(0.033f, FieldInputs(stopped = true), e)
            maxSeen = maxOf(maxSeen, f.aliveCount)
        }
        assertEquals(1f, f.full)
        assertTrue(f.bursts > 3, "bass hits should burst when stopped, got ${f.bursts}")
        assertTrue(maxSeen > ParticleField.CALM_MAX && maxSeen <= 400, "full mode uses more particles, saw $maxSeen")
        // pull away: fades back to calm within ~2 s and stops bursting
        repeat(40) { f.step(0.066f, FieldInputs(speedKmh = 40f, stopped = false), loud) }
        assertEquals(0f, f.full)
        val burstsBefore = f.bursts
        repeat(60) { f.step(0.066f, FieldInputs(speedKmh = 40f, stopped = false), loud) }
        assertEquals(burstsBefore, f.bursts)
    }

    @Test fun shiftStartsShockwaveOncePerShift() {
        val f = ParticleField()
        assertTrue(f.ringAge >= ParticleField.RING_LIFE)
        f.step(0.05f, FieldInputs(speedKmh = 60f, shifting = true), AudioEnergy())
        assertTrue(f.ringAge < 0.1f)
        repeat(20) { f.step(0.05f, FieldInputs(speedKmh = 60f, shifting = true), AudioEnergy()) }
        assertTrue(f.ringAge >= ParticleField.RING_LIFE, "held shift label doesn't retrigger")
    }

    @Test fun brakingSlowsParticles() {
        fun avgSpeed(f: ParticleField): Float {
            var s = 0f; var n = 0
            for (i in 0 until f.capacity) if (f.alive[i]) { s += kotlin.math.hypot(f.vx[i], f.vy[i]); n++ }
            return if (n == 0) 0f else s / n
        }
        val f = ParticleField()
        repeat(60) { f.step(0.05f, FieldInputs(throttle = 1f, speedKmh = 100f), AudioEnergy()) }
        val before = avgSpeed(f)
        repeat(20) { f.step(0.05f, FieldInputs(speedKmh = 60f, braking = true), AudioEnergy()) }
        assertTrue(avgSpeed(f) < before * 0.6f, "braking should decelerate: $before -> ${avgSpeed(f)}")
    }

    @Test fun energyBands() {
        val bands = FloatArray(40) { if (it < 10) 1f else 0f }
        val e = ParticleField.energyOf(bands)
        assertEquals(1f, e.bass); assertEquals(0f, e.high)
    }
}
