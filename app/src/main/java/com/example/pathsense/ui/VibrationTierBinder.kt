package com.example.pathsense.ui

import android.content.res.ColorStateList
import android.view.View
import androidx.core.content.ContextCompat
import com.example.R
import com.example.databinding.LayoutVibrationTierPanelBinding
import com.example.pathsense.audio.TierVibrationConfig
import com.example.pathsense.audio.VibrationPatternPreset
import com.example.pathsense.model.HazardLevel
import com.example.pathsense.model.UiStrings
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * Reusable ViewBinding controller for a single proximity tier's customizable vibration panel
 * (Near / Medium / Far). Keeps MainActivity compact and prevents duplicated listener logic.
 */
class VibrationTierBinder(
    private val binding: LayoutVibrationTierPanelBinding,
    private val hazard: HazardLevel,
    private val accentColorRes: Int,
    private val onConfigChanged: (TierVibrationConfig) -> Unit,
    private val onTestClicked: () -> Unit
) {
    private var suppressCallbacks = false
    private var currentConfig: TierVibrationConfig = TierVibrationConfig.DEFAULT_NEAR
    private var currentStrings: UiStrings? = null

    init {
        val ctx = binding.root.context
        val accent = ContextCompat.getColor(ctx, accentColorRes)
        val accentList = ColorStateList.valueOf(accent)

        binding.viewTierDot.backgroundTintList = accentList
        binding.btnTierTest.iconTint = accentList
        binding.sliderPulseMs.thumbTintList = accentList
        binding.sliderPulseMs.trackActiveTintList = accentList
        binding.sliderRepeats.thumbTintList = accentList
        binding.sliderRepeats.trackActiveTintList = accentList
        binding.sliderStrength.thumbTintList = accentList
        binding.sliderStrength.trackActiveTintList = accentList

        binding.btnTierTest.setOnClickListener {
            onTestClicked()
        }

        binding.chipGroupTierPreset.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressCallbacks) return@setOnCheckedStateChangeListener
            val preset = when (checkedIds.firstOrNull()) {
                R.id.chipPresetOff -> VibrationPatternPreset.OFF
                R.id.chipPresetGentle -> VibrationPatternPreset.GENTLE
                R.id.chipPresetSingle -> VibrationPatternPreset.SINGLE
                R.id.chipPresetDouble -> VibrationPatternPreset.DOUBLE
                R.id.chipPresetRapid -> VibrationPatternPreset.RAPID
                R.id.chipPresetHeartbeat -> VibrationPatternPreset.HEARTBEAT
                R.id.chipPresetLong -> VibrationPatternPreset.LONG
                R.id.chipPresetCustom -> VibrationPatternPreset.CUSTOM
                else -> return@setOnCheckedStateChangeListener
            }
            if (preset != currentConfig.preset) {
                val updated = currentConfig.withPreset(preset)
                currentConfig = updated
                onConfigChanged(updated)
            }
        }

        binding.sliderPulseMs.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressCallbacks) return@addOnChangeListener
            val updated = currentConfig.copy(
                preset = VibrationPatternPreset.CUSTOM,
                pulseMs = value.toInt()
            ).normalized()
            currentConfig = updated
            onConfigChanged(updated)
        }

        binding.sliderRepeats.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressCallbacks) return@addOnChangeListener
            val updated = currentConfig.copy(
                preset = VibrationPatternPreset.CUSTOM,
                repeatCount = value.toInt()
            ).normalized()
            currentConfig = updated
            onConfigChanged(updated)
        }

        binding.sliderStrength.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || suppressCallbacks) return@addOnChangeListener
            val amp = ((value / 100f) * 255f).toInt()
            val updated = currentConfig.copy(
                preset = VibrationPatternPreset.CUSTOM,
                intensity = amp
            ).normalized()
            currentConfig = updated
            onConfigChanged(updated)
        }
    }

    fun applyStrings(strings: UiStrings) {
        currentStrings = strings
        binding.tvTierTitle.text = when (hazard) {
            HazardLevel.DANGER -> strings.vibNearLabel
            HazardLevel.CAUTION -> strings.vibMediumLabel
            HazardLevel.SAFE -> strings.vibFarLabel
            HazardLevel.UNKNOWN -> strings.vibFarLabel
        }
        binding.btnTierTest.text = strings.vibTestBtn
        binding.chipPresetOff.text = strings.vibPresetOff
        binding.chipPresetGentle.text = strings.vibPresetGentle
        binding.chipPresetSingle.text = strings.vibPresetSingle
        binding.chipPresetDouble.text = strings.vibPresetDouble
        binding.chipPresetRapid.text = strings.vibPresetRapid
        binding.chipPresetHeartbeat.text = strings.vibPresetHeartbeat
        binding.chipPresetLong.text = strings.vibPresetLong
        binding.chipPresetCustom.text = strings.vibPresetCustom
        binding.tvPulseLabel.text = strings.vibPulseLabel
        binding.tvRepeatsLabel.text = strings.vibRepeatsLabel
        binding.tvStrengthLabel.text = strings.vibStrengthLabel
        updateSummary(currentConfig)
    }

    fun render(config: TierVibrationConfig, hasAmplitudeControl: Boolean) {
        currentConfig = config
        suppressCallbacks = true

        val chipId = when (config.preset) {
            VibrationPatternPreset.OFF -> R.id.chipPresetOff
            VibrationPatternPreset.GENTLE -> R.id.chipPresetGentle
            VibrationPatternPreset.SINGLE -> R.id.chipPresetSingle
            VibrationPatternPreset.DOUBLE -> R.id.chipPresetDouble
            VibrationPatternPreset.RAPID -> R.id.chipPresetRapid
            VibrationPatternPreset.HEARTBEAT -> R.id.chipPresetHeartbeat
            VibrationPatternPreset.LONG -> R.id.chipPresetLong
            VibrationPatternPreset.CUSTOM -> R.id.chipPresetCustom
        }
        if (binding.chipGroupTierPreset.checkedChipId != chipId) {
            binding.chipGroupTierPreset.check(chipId)
        }

        val showCustom = config.preset == VibrationPatternPreset.CUSTOM
        binding.layoutCustomSliders.visibility = if (showCustom) View.VISIBLE else View.GONE

        val pulseVal = snapToStep(config.pulseMs.toFloat(), 40f, 400f, 20f)
        binding.tvPulseValue.text = String.format(Locale.US, "%d ms", pulseVal.toInt())
        if (abs(binding.sliderPulseMs.value - pulseVal) >= 1f) {
            binding.sliderPulseMs.value = pulseVal
        }

        val repeatVal = snapToStep(config.repeatCount.toFloat(), 1f, 4f, 1f)
        binding.tvRepeatsValue.text = String.format(Locale.US, "%d×", repeatVal.toInt())
        if (abs(binding.sliderRepeats.value - repeatVal) >= 0.5f) {
            binding.sliderRepeats.value = repeatVal
        }

        val strengthPct = snapToStep(config.intensityPercent.toFloat(), 20f, 100f, 5f)
        binding.tvStrengthValue.text = String.format(Locale.US, "%d%%", strengthPct.toInt())
        if (abs(binding.sliderStrength.value - strengthPct) >= 1f) {
            binding.sliderStrength.value = strengthPct
        }
        binding.sliderStrength.isEnabled = hasAmplitudeControl
        binding.sliderStrength.alpha = if (hasAmplitudeControl) 1.0f else 0.45f

        binding.btnTierTest.isEnabled = config.preset != VibrationPatternPreset.OFF
        binding.btnTierTest.alpha = if (config.preset != VibrationPatternPreset.OFF) 1.0f else 0.5f

        updateSummary(config)
        suppressCallbacks = false
    }

    private fun updateSummary(config: TierVibrationConfig) {
        val s = currentStrings
        val presetText = when (config.preset) {
            VibrationPatternPreset.OFF -> s?.vibPresetOff ?: "Off"
            VibrationPatternPreset.GENTLE -> s?.vibPresetGentle ?: "Gentle"
            VibrationPatternPreset.SINGLE -> s?.vibPresetSingle ?: "Single"
            VibrationPatternPreset.DOUBLE -> s?.vibPresetDouble ?: "Double"
            VibrationPatternPreset.RAPID -> s?.vibPresetRapid ?: "Rapid"
            VibrationPatternPreset.HEARTBEAT -> s?.vibPresetHeartbeat ?: "Heartbeat"
            VibrationPatternPreset.LONG -> s?.vibPresetLong ?: "Long"
            VibrationPatternPreset.CUSTOM -> s?.vibPresetCustom ?: "Custom"
        }
        binding.tvTierSummary.text = if (config.preset == VibrationPatternPreset.OFF) {
            presetText
        } else {
            String.format(
                Locale.US,
                "%s • %d ms × %d • %d%%",
                presetText,
                config.pulseMs,
                config.repeatCount,
                config.intensityPercent
            )
        }
    }

    private fun snapToStep(value: Float, minVal: Float, maxVal: Float, step: Float): Float {
        val clamped = value.coerceIn(minVal, maxVal)
        val steps = round((clamped - minVal) / step)
        return (minVal + steps * step).coerceIn(minVal, maxVal)
    }
}
