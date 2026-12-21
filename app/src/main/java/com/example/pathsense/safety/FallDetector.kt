package com.example.pathsense.safety

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/**
 * Pure, unit-testable accelerometer fall-detection state machine.
 * Matches a brief free-fall dip (< 3.5 m/s^2) followed by a sharp impact spike (> 24 m/s^2)
 * within 650 ms, with a 6-second cooldown so a single fall never double-triggers.
 */
class FallDetectionAlgorithm(
    private val freeFallThreshold: Double = 3.5,
    private val impactThreshold: Double = 24.0,
    private val windowMs: Long = 650L,
    private val cooldownMs: Long = 6000L
) {
    private var lastFreeFallMs: Long = -1L
    private var lastTriggerMs: Long = -cooldownMs

    fun feed(ax: Double, ay: Double, az: Double, timestampMs: Long): Boolean {
        val magnitude = sqrt(ax * ax + ay * ay + az * az)
        if (timestampMs - lastTriggerMs < cooldownMs) {
            return false
        }
        if (magnitude < freeFallThreshold) {
            lastFreeFallMs = timestampMs
            return false
        }
        if (lastFreeFallMs >= 0L && (timestampMs - lastFreeFallMs) <= windowMs && magnitude > impactThreshold) {
            lastFreeFallMs = -1L
            lastTriggerMs = timestampMs
            return true
        }
        if (lastFreeFallMs >= 0L && (timestampMs - lastFreeFallMs) > windowMs) {
            lastFreeFallMs = -1L
        }
        return false
    }

    fun reset() {
        lastFreeFallMs = -1L
        lastTriggerMs = -cooldownMs
    }
}

/**
 * Listens to the device's real accelerometer (zero permissions required).
 */
class FallDetector(
    context: Context,
    private val onFallDetected: () -> Unit
) : SensorEventListener {

    private val sensorManager = context.applicationContext.getSystemService(SensorManager::class.java)
    private val accelerometer: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val algorithm = FallDetectionAlgorithm()

    @Volatile
    var isRunning: Boolean = false
        private set

    val isAvailable: Boolean get() = accelerometer != null

    fun start() {
        if (isRunning || sensorManager == null || accelerometer == null) return
        algorithm.reset()
        sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_GAME)
        isRunning = true
    }

    fun stop() {
        if (!isRunning) return
        sensorManager?.unregisterListener(this)
        isRunning = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER || event.values.size < 3) return
        val triggered = algorithm.feed(
            ax = event.values[0].toDouble(),
            ay = event.values[1].toDouble(),
            az = event.values[2].toDouble(),
            timestampMs = System.currentTimeMillis()
        )
        if (triggered) {
            onFallDetected()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
