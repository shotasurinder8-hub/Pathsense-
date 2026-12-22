package com.example.pathsense.audio

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.example.pathsense.calibration.CalibrationSettings
import com.example.pathsense.model.HazardLevel

/**
 * Escalating haptic feedback helper using the device vibrator.
 * Uses user-customized per-tier patterns (Near / Medium / Far) from CalibrationSettings
 * and safely handles devices with or without amplitude control.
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

    val hasVibrator: Boolean
        get() = vibrator?.hasVibrator() == true

    val hasAmplitudeControl: Boolean
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator?.hasAmplitudeControl() == true
        } else {
            false
        }

    fun triggerDistanceFeedback(
        distanceMeters: Double,
        hazard: HazardLevel,
        settings: CalibrationSettings = CalibrationSettings()
    ) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return

        val (minCooldownMs, config) = when (hazard) {
            HazardLevel.DANGER -> {
                val interval = if (distanceMeters < 0.35) 550L else 850L
                interval to settings.nearVibration
            }
            HazardLevel.CAUTION -> 1400L to settings.mediumVibration
            HazardLevel.SAFE -> {
                if (distanceMeters <= settings.farThresholdMeters) {
                    2400L to settings.farVibration
                } else {
                    return
                }
            }
            HazardLevel.UNKNOWN -> return
        }

        val waveform = config.buildWaveform() ?: return
        val now = System.currentTimeMillis()
        if (now - lastPulseMs < minCooldownMs) return
        lastPulseMs = now
        vibratePattern(v, waveform.first, waveform.second)
    }

    /**
     * Immediately fires a tier's vibration pattern for interactive preview (bypasses cooldown).
     * Returns true if the vibrator played a pattern, false if Off or no vibrator hardware.
     */
    fun previewPattern(config: TierVibrationConfig): Boolean {
        val v = vibrator ?: return false
        if (!v.hasVibrator()) return false
        val waveform = config.buildWaveform() ?: return false
        lastPulseMs = System.currentTimeMillis()
        vibratePattern(v, waveform.first, waveform.second)
        return true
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
            val effect = if (v.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(timings, amplitudes, -1)
            } else {
                VibrationEffect.createWaveform(timings, -1)
            }
            v.vibrate(effect)
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(timings, -1)
        }
    }
}
