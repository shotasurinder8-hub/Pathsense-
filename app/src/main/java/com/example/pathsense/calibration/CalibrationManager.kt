package com.example.pathsense.calibration

import android.content.Context
import com.example.pathsense.audio.TierVibrationConfig
import com.example.pathsense.audio.VibrationPatternPreset
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persisted app-level calibration values for PathSense.
 * Saved locally in SharedPreferences so tweaks survive app restarts and demo reconnects.
 */
data class CalibrationSettings(
    val dualOutputEnabled: Boolean = true,
    val headphoneGain: Float = 1.0f,        // 0.0f..1.5f (100% = 1.0f)
    val headphoneDelayMs: Int = 0,          // 0..300 ms
    val speakerGain: Float = 1.0f,          // 0.0f..1.5f (100% = 1.0f)
    val speakerDelayMs: Int = 0,            // 0..300 ms
    val nearThresholdMeters: Double = 0.65, // Danger / Stop alert
    val mediumThresholdMeters: Double = 1.60, // Caution alert
    val farThresholdMeters: Double = 3.20,  // Safe announcement cutoff
    val micSensitivityTrim: Float = 1.0f,   // 0.5f..2.0f
    val nearVibration: TierVibrationConfig = TierVibrationConfig.DEFAULT_NEAR,
    val mediumVibration: TierVibrationConfig = TierVibrationConfig.DEFAULT_MEDIUM,
    val farVibration: TierVibrationConfig = TierVibrationConfig.DEFAULT_FAR
) {
    /**
     * Enforces safe numeric bounds and ordering invariant: near < medium < far.
     */
    fun normalized(): CalibrationSettings {
        val near = nearThresholdMeters.coerceIn(0.20, 1.50)
        val medium = mediumThresholdMeters.coerceIn(near + 0.15, 3.00)
        val far = farThresholdMeters.coerceIn(medium + 0.20, 5.00)
        return copy(
            headphoneGain = headphoneGain.coerceIn(0.0f, 1.5f),
            headphoneDelayMs = headphoneDelayMs.coerceIn(0, 300),
            speakerGain = speakerGain.coerceIn(0.0f, 1.5f),
            speakerDelayMs = speakerDelayMs.coerceIn(0, 300),
            nearThresholdMeters = near,
            mediumThresholdMeters = medium,
            farThresholdMeters = far,
            micSensitivityTrim = micSensitivityTrim.coerceIn(0.5f, 2.0f),
            nearVibration = nearVibration.normalized(),
            mediumVibration = mediumVibration.normalized(),
            farVibration = farVibration.normalized()
        )
    }
}

class CalibrationManager(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<CalibrationSettings> = _settings.asStateFlow()

    val current: CalibrationSettings
        get() = _settings.value

    fun update(transform: (CalibrationSettings) -> CalibrationSettings) {
        val next = transform(_settings.value).normalized()
        _settings.value = next
        save(next)
    }

    fun resetToDefault() {
        val defaults = CalibrationSettings()
        _settings.value = defaults
        save(defaults)
    }

    private fun load(): CalibrationSettings {
        val raw = CalibrationSettings(
            dualOutputEnabled = prefs.getBoolean(KEY_DUAL_ENABLED, true),
            headphoneGain = prefs.getFloat(KEY_HP_GAIN, 1.0f),
            headphoneDelayMs = prefs.getInt(KEY_HP_DELAY_MS, 0),
            speakerGain = prefs.getFloat(KEY_SPK_GAIN, 1.0f),
            speakerDelayMs = prefs.getInt(KEY_SPK_DELAY_MS, 0),
            nearThresholdMeters = prefs.getFloat(KEY_NEAR_M, 0.65f).toDouble(),
            mediumThresholdMeters = prefs.getFloat(KEY_MED_M, 1.60f).toDouble(),
            farThresholdMeters = prefs.getFloat(KEY_FAR_M, 3.20f).toDouble(),
            micSensitivityTrim = prefs.getFloat(KEY_MIC_TRIM, 1.0f),
            nearVibration = loadTier("vib_near", TierVibrationConfig.DEFAULT_NEAR),
            mediumVibration = loadTier("vib_med", TierVibrationConfig.DEFAULT_MEDIUM),
            farVibration = loadTier("vib_far", TierVibrationConfig.DEFAULT_FAR)
        )
        return raw.normalized()
    }

    private fun loadTier(prefix: String, default: TierVibrationConfig): TierVibrationConfig {
        val preset = VibrationPatternPreset.fromId(
            prefs.getString("${prefix}_preset", default.preset.id),
            default.preset
        )
        return TierVibrationConfig(
            preset = preset,
            pulseMs = prefs.getInt("${prefix}_pulse", default.pulseMs),
            repeatCount = prefs.getInt("${prefix}_repeat", default.repeatCount),
            intensity = prefs.getInt("${prefix}_intensity", default.intensity)
        ).normalized()
    }

    private fun save(value: CalibrationSettings) {
        prefs.edit()
            .putBoolean(KEY_DUAL_ENABLED, value.dualOutputEnabled)
            .putFloat(KEY_HP_GAIN, value.headphoneGain)
            .putInt(KEY_HP_DELAY_MS, value.headphoneDelayMs)
            .putFloat(KEY_SPK_GAIN, value.speakerGain)
            .putInt(KEY_SPK_DELAY_MS, value.speakerDelayMs)
            .putFloat(KEY_NEAR_M, value.nearThresholdMeters.toFloat())
            .putFloat(KEY_MED_M, value.mediumThresholdMeters.toFloat())
            .putFloat(KEY_FAR_M, value.farThresholdMeters.toFloat())
            .putFloat(KEY_MIC_TRIM, value.micSensitivityTrim)
            .saveTier("vib_near", value.nearVibration)
            .saveTier("vib_med", value.mediumVibration)
            .saveTier("vib_far", value.farVibration)
            .apply()
    }

    private fun android.content.SharedPreferences.Editor.saveTier(
        prefix: String,
        config: TierVibrationConfig
    ): android.content.SharedPreferences.Editor = this
        .putString("${prefix}_preset", config.preset.id)
        .putInt("${prefix}_pulse", config.pulseMs)
        .putInt("${prefix}_repeat", config.repeatCount)
        .putInt("${prefix}_intensity", config.intensity)

    companion object {
        private const val PREFS_NAME = "pathsense_calibration"
        private const val KEY_DUAL_ENABLED = "dual_enabled"
        private const val KEY_HP_GAIN = "hp_gain"
        private const val KEY_HP_DELAY_MS = "hp_delay_ms"
        private const val KEY_SPK_GAIN = "spk_gain"
        private const val KEY_SPK_DELAY_MS = "spk_delay_ms"
        private const val KEY_NEAR_M = "near_m"
        private const val KEY_MED_M = "med_m"
        private const val KEY_FAR_M = "far_m"
        private const val KEY_MIC_TRIM = "mic_trim"
    }
}
