package com.example.pathsense.audio

/**
 * Built-in and user-tunable vibration patterns for PathSense proximity alert tiers
 * (Near / Danger, Medium / Caution, Far / Safe).
 */
enum class VibrationPatternPreset(val id: String, val displayName: String) {
    OFF("off", "Off"),
    GENTLE("gentle", "Gentle"),
    SINGLE("single", "Single"),
    DOUBLE("double", "Double"),
    RAPID("rapid", "Rapid"),
    HEARTBEAT("heartbeat", "Heartbeat"),
    LONG("long", "Long"),
    CUSTOM("custom", "Custom");

    companion object {
        fun fromId(id: String?, fallback: VibrationPatternPreset): VibrationPatternPreset =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: fallback
    }
}

/**
 * Per-tier customizable haptic configuration.
 * Pure JVM model so waveform generation and bounds clamping are directly unit-testable.
 */
data class TierVibrationConfig(
    val preset: VibrationPatternPreset = VibrationPatternPreset.SINGLE,
    val pulseMs: Int = 100,
    val repeatCount: Int = 1,
    val intensity: Int = 180
) {
    fun normalized(): TierVibrationConfig = copy(
        pulseMs = pulseMs.coerceIn(MIN_PULSE_MS, MAX_PULSE_MS),
        repeatCount = repeatCount.coerceIn(MIN_REPEATS, MAX_REPEATS),
        intensity = intensity.coerceIn(MIN_INTENSITY, MAX_INTENSITY)
    )

    val intensityPercent: Int
        get() = ((intensity / 255f) * 100f).toInt().coerceIn(20, 100)

    /**
     * Generates Android VibrationEffect waveform arrays: (timingsMs, amplitudes).
     * Returns null when preset is OFF.
     */
    fun buildWaveform(): Pair<LongArray, IntArray>? {
        val cfg = normalized()
        val amp = cfg.intensity
        val p = cfg.pulseMs.toLong()
        return when (cfg.preset) {
            VibrationPatternPreset.OFF -> null
            VibrationPatternPreset.GENTLE ->
                longArrayOf(0L, 50L) to intArrayOf(0, amp.coerceAtMost(120))
            VibrationPatternPreset.SINGLE ->
                longArrayOf(0L, 120L) to intArrayOf(0, amp)
            VibrationPatternPreset.DOUBLE ->
                longArrayOf(0L, 110L, 85L, 110L) to intArrayOf(0, amp, 0, (amp * 0.85f).toInt().coerceIn(MIN_INTENSITY, 255))
            VibrationPatternPreset.RAPID ->
                longArrayOf(0L, 95L, 55L, 95L, 55L, 115L) to intArrayOf(0, amp, 0, amp, 0, amp)
            VibrationPatternPreset.HEARTBEAT -> {
                val soft = (amp * 0.65f).toInt().coerceIn(MIN_INTENSITY, 255)
                longArrayOf(0L, 75L, 70L, 190L) to intArrayOf(0, soft, 0, amp)
            }
            VibrationPatternPreset.LONG ->
                longArrayOf(0L, 320L) to intArrayOf(0, amp)
            VibrationPatternPreset.CUSTOM -> {
                val gap = (p * 0.55f).toLong().coerceIn(50L, 160L)
                val timings = LongArray(cfg.repeatCount * 2)
                val amplitudes = IntArray(cfg.repeatCount * 2)
                timings[0] = 0L
                amplitudes[0] = 0
                for (i in 0 until cfg.repeatCount) {
                    val onIdx = i * 2 + 1
                    timings[onIdx] = p
                    amplitudes[onIdx] = amp
                    val offIdx = onIdx + 1
                    if (offIdx < timings.size) {
                        timings[offIdx] = gap
                        amplitudes[offIdx] = 0
                    }
                }
                timings to amplitudes
            }
        }
    }

    /**
     * Updates preset and loads sensible baseline sliders when picking a built-in feel,
     * so switching to Custom afterwards starts close to that selected pattern.
     */
    fun withPreset(nextPreset: VibrationPatternPreset): TierVibrationConfig = when (nextPreset) {
        VibrationPatternPreset.OFF -> copy(preset = nextPreset)
        VibrationPatternPreset.GENTLE -> copy(preset = nextPreset, pulseMs = 60, repeatCount = 1, intensity = 100)
        VibrationPatternPreset.SINGLE -> copy(preset = nextPreset, pulseMs = 120, repeatCount = 1, intensity = 180)
        VibrationPatternPreset.DOUBLE -> copy(preset = nextPreset, pulseMs = 110, repeatCount = 2, intensity = 190)
        VibrationPatternPreset.RAPID -> copy(preset = nextPreset, pulseMs = 100, repeatCount = 3, intensity = 255)
        VibrationPatternPreset.HEARTBEAT -> copy(preset = nextPreset, pulseMs = 140, repeatCount = 2, intensity = 225)
        VibrationPatternPreset.LONG -> copy(preset = nextPreset, pulseMs = 320, repeatCount = 1, intensity = 240)
        VibrationPatternPreset.CUSTOM -> copy(preset = nextPreset).normalized()
    }

    companion object {
        const val MIN_PULSE_MS = 40
        const val MAX_PULSE_MS = 400
        const val MIN_REPEATS = 1
        const val MAX_REPEATS = 4
        const val MIN_INTENSITY = 51   // ~20%
        const val MAX_INTENSITY = 255  // 100%

        val DEFAULT_NEAR = TierVibrationConfig(
            preset = VibrationPatternPreset.RAPID,
            pulseMs = 140,
            repeatCount = 3,
            intensity = 255
        )
        val DEFAULT_MEDIUM = TierVibrationConfig(
            preset = VibrationPatternPreset.DOUBLE,
            pulseMs = 110,
            repeatCount = 2,
            intensity = 185
        )
        val DEFAULT_FAR = TierVibrationConfig(
            preset = VibrationPatternPreset.GENTLE,
            pulseMs = 60,
            repeatCount = 1,
            intensity = 100
        )
    }
}
