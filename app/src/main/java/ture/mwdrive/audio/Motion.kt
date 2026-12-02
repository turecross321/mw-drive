package ture.mwdrive.audio

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import ture.mwdrive.car.GForce
import kotlin.math.abs

/**
 * The phone's motion for the audio side (the dashboard has its own copy for the visuals):
 * sideways G for corner panning (see [GForce] for how "forward" is learned in an unknown mount), and
 * vertical jolts for bumps / potholes. Sensors run on their own thread; read [lateral] from anywhere.
 */
class Motion(ctx: Context) {
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val thread = HandlerThread("mw-motion").apply { start() }
    private val handler = Handler(thread.looper)
    private val g = GForce()
    private val bumps = BumpDetector()
    @Volatile var lateral = 0f; private set
    @Volatile var speedKmh = 0f
    /** Called on the sensor thread with a 0..1 strength. */
    @Volatile var onBump: ((Float) -> Unit)? = null

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            when (e.sensor.type) {
                Sensor.TYPE_GRAVITY -> { g.onGravity(e.values[0], e.values[1], e.values[2]); grav.set(e.values) }
                Sensor.TYPE_LINEAR_ACCELERATION -> {
                    g.onLinearAccel(e.values[0], e.values[1], e.values[2])
                    val up = grav.along(e.values[0], e.values[1], e.values[2])
                    bumps.feed(up, e.timestamp / 1e9, speedKmh)?.let { onBump?.invoke(it) }
                }
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }
    private val grav = Grav()

    fun start() {
        sm?.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME, handler) }
        sm?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME, handler) }
    }

    /** Call from the control loop with the current speed. */
    fun step(dt: Float, speed: Float, tSec: Double, hasSpeed: Boolean) {
        speedKmh = speed
        handler.post {
            if (hasSpeed) g.onSpeed(speed, tSec)
            g.step(dt, hasSpeed)
            lateral = g.lateral
        }
    }

    fun stop() { runCatching { sm?.unregisterListener(listener) }; thread.quitSafely() }

    private class Grav {
        private val v = floatArrayOf(0f, 0f, 9.81f)
        fun set(x: FloatArray) { v[0] = x[0]; v[1] = x[1]; v[2] = x[2] }
        /** Component of (x, y, z) along "up" (gravity sensor points up), in m/s². */
        fun along(x: Float, y: Float, z: Float): Float {
            val n = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).coerceAtLeast(0.1f)
            return (x * v[0] + y * v[1] + z * v[2]) / n
        }
    }
}

/**
 * Finds bumps in the vertical acceleration: a sharp jolt well above the road's normal buzz, only while driving
 * (so picking the phone up at the lights doesn't count). Pure, for tests.
 */
class BumpDetector {
    private var noise = 0.6f      // running level of the normal road buzz (m/s²)
    private var lastBump = -10.0

    /** Returns a 0..1 strength when this sample is a bump, else null. */
    fun feed(upMs2: Float, tSec: Double, speedKmh: Float): Float? {
        val a = abs(upMs2)
        val isBump = speedKmh > 15f && a > maxOf(MIN_MS2, noise * 4f) && tSec - lastBump > REFRACTORY_S
        noise += ((if (isBump) noise else a) - noise) * 0.02f   // bumps don't raise the floor
        if (!isBump) return null
        lastBump = tSec
        return ((a - MIN_MS2) / 8f).coerceIn(0.25f, 1f)
    }

    companion object {
        const val MIN_MS2 = 3.5f        // ~0.35 g up/down
        const val REFRACTORY_S = 0.35
    }
}
