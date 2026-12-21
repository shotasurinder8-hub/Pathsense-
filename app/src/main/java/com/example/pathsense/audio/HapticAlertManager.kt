package com.example.pathsense.audio

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.example.pathsense.model.HazardLevel

/**
 * Escalating haptic feedback helper: vibration intensifies as obstacle distance decreases.
 */
class HapticAlertManager(context: Context) {

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        manager?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private var lastPulseMs: Long = 0L

    fun triggerDistanceFeedback(distanceMeters: Double, hazard: HazardLevel) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        val now = System.currentTimeMillis()

        val (minCooldownMs, timings, amplitudes) = when (hazard) {
            HazardLevel.DANGER -> {
                val interval = if (distanceMeters < 0.35) 550L else 850L
                Triple(
                    interval,
                    longArrayOf(0, 140, 70, 160),
                    intArrayOf(0, 255, 0, 255)
                )
            }
            HazardLevel.CAUTION -> Triple(
                1400L,
                longArrayOf(0, 110, 90, 90),
                intArrayOf(0, 180, 0, 150)
            )
            HazardLevel.SAFE -> {
                if (distanceMeters <= 2.4) {
                    Triple(2600L, longArrayOf(0, 45), intArrayOf(0, 90))
                } else {
                    return
                }
            }
            HazardLevel.UNKNOWN -> return
        }

        if (now - lastPulseMs < minCooldownMs) return
        lastPulseMs = now
        vibratePattern(v, timings, amplitudes)
    }

    fun triggerSosPulse() {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        val timings = longArrayOf(0, 250, 100, 250, 100, 400)
        val amplitudes = intArrayOf(0, 255, 0, 255, 0, 255)
        vibratePattern(v, timings, amplitudes)
    }

    fun triggerVoiceTick() {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        vibratePattern(v, longArrayOf(0, 50), intArrayOf(0, 140))
    }

    private fun vibratePattern(v: Vibrator, timings: LongArray, amplitudes: IntArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            v.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(timings, -1)
        }
    }
}
