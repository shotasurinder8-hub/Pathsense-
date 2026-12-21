package com.example.pathsense.audio

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.example.pathsense.calibration.CalibrationSettings
import com.example.pathsense.model.AppLanguage
import com.example.pathsense.model.HazardLevel
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Multi-language TTS manager (English, Hindi, Punjabi) with:
 *  - Safe locale fallback when Punjabi (pa-IN) voice packs are unavailable on-device
 *  - Queue/debounce control so ultrasonic updates never overlap speech
 *  - Single-render WAV synthesis routed to DualAudioOutputController for
 *    true simultaneous Headphone + Speaker output with zero echo drift.
 */
class TtsLocaleManager(
    context: Context,
    private val dualAudioController: DualAudioOutputController,
    private val settingsProvider: () -> CalibrationSettings,
    private val onStatusChanged: (activeLocaleTag: String, notice: String?) -> Unit
) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = TextToSpeech(appContext, this)
    @Volatile private var isReady = false
    private var currentLanguage: AppLanguage = AppLanguage.ENGLISH
    private var lastSpokenTimeMs: Long = 0L
    private var lastSpokenText: String = ""
    private var utteranceCounter = 0L

    private data class PendingDualUtterance(
        val file: File,
        val text: String,
        val urgent: Boolean,
        val settings: CalibrationSettings
    )

    private val pendingFiles = ConcurrentHashMap<String, PendingDualUtterance>()

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            isReady = true
            tts?.setSpeechRate(1.0f)
            tts?.setPitch(1.0f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(utteranceId: String?) {
                    val id = utteranceId ?: return
                    val pending = pendingFiles.remove(id) ?: return
                    if (pending.file.exists() && pending.file.length() > 44L) {
                        dualAudioController.playWavSimultaneous(
                            wavFile = pending.file,
                            settings = pending.settings,
                            interrupt = pending.urgent
                        )
                    } else {
                        runCatching { pending.file.delete() }
                        fallbackDirectSpeak(pending.text, pending.urgent)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    handleSynthError(utteranceId)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    handleSynthError(utteranceId)
                }
            })
            applyLocale(currentLanguage)
        } else {
            isReady = false
            Log.e(TAG, "TTS init failed with status=$status")
            onStatusChanged(currentLanguage.tag, "Text-to-Speech unavailable on this device.")
        }
    }

    private fun handleSynthError(utteranceId: String?) {
        val id = utteranceId ?: return
        val pending = pendingFiles.remove(id) ?: return
        runCatching { pending.file.delete() }
        fallbackDirectSpeak(pending.text, pending.urgent)
    }

    fun setLanguage(language: AppLanguage) {
        currentLanguage = language
        if (isReady) {
            applyLocale(language)
        }
    }

    private fun applyLocale(language: AppLanguage) {
        val engine = tts ?: return
        val candidates = when (language) {
            AppLanguage.PUNJABI -> listOf(
                Locale.forLanguageTag("pa-IN"),
                Locale.forLanguageTag("pa"),
                Locale.forLanguageTag("hi-IN"),
                Locale.forLanguageTag("en-IN"),
                Locale.US
            )
            AppLanguage.HINDI -> listOf(
                Locale.forLanguageTag("hi-IN"),
                Locale.forLanguageTag("hi"),
                Locale.forLanguageTag("en-IN"),
                Locale.US
            )
            AppLanguage.ENGLISH -> listOf(
                Locale.forLanguageTag("en-IN"),
                Locale.US,
                Locale.UK
            )
        }

        for ((index, candidate) in candidates.withIndex()) {
            val result = engine.setLanguage(candidate)
            if (result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED) {
                val activeTag = candidate.toLanguageTag()
                val notice = when {
                    language == AppLanguage.PUNJABI && !activeTag.startsWith("pa", ignoreCase = true) ->
                        "Punjabi voice pack missing; using ${candidate.displayLanguage} voice fallback."
                    language == AppLanguage.HINDI && !activeTag.startsWith("hi", ignoreCase = true) ->
                        "Hindi voice pack missing; using ${candidate.displayLanguage} voice fallback."
                    index > 0 && language == AppLanguage.ENGLISH && !activeTag.startsWith("en-IN", ignoreCase = true) ->
                        null
                    else -> null
                }
                onStatusChanged(activeTag, notice)
                return
            }
        }

        onStatusChanged(language.tag, "No matching TTS voice pack found for ${language.displayLabel}.")
    }

    /**
     * Speak with debounce so rapid serial packets never echo or overlap.
     * Routes through DualAudioOutputController when Simultaneous Dual Output is enabled.
     */
    fun speak(
        text: String,
        urgent: Boolean = false,
        minIntervalMs: Long = DEFAULT_DEBOUNCE_MS,
        bypassCooldown: Boolean = false
    ) {
        if (!isReady || text.isBlank()) return
        val now = System.currentTimeMillis()
        if (!urgent && !bypassCooldown) {
            if (now - lastSpokenTimeMs < minIntervalMs) return
            if (text == lastSpokenText && now - lastSpokenTimeMs < REPEAT_TEXT_COOLDOWN_MS) return
        }
        lastSpokenTimeMs = now
        lastSpokenText = text

        val settings = settingsProvider()
        val engine = tts ?: return

        if (settings.dualOutputEnabled) {
            if (urgent) {
                dualAudioController.stop()
                pendingFiles.values.forEach { runCatching { it.file.delete() } }
                pendingFiles.clear()
                engine.stop()
            }
            val utteranceId = "pathsense_dual_${++utteranceCounter}"
            val tempFile = File(appContext.cacheDir, "$utteranceId.wav")
            pendingFiles[utteranceId] = PendingDualUtterance(
                file = tempFile,
                text = text,
                urgent = urgent,
                settings = settings
            )
            val result = engine.synthesizeToFile(text, Bundle(), tempFile, utteranceId)
            if (result != TextToSpeech.SUCCESS) {
                pendingFiles.remove(utteranceId)
                runCatching { tempFile.delete() }
                fallbackDirectSpeak(text, urgent)
            }
        } else {
            dualAudioController.stop()
            fallbackDirectSpeak(text, urgent)
        }
    }

    private fun fallbackDirectSpeak(text: String, urgent: Boolean) {
        val mode = if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val utteranceId = "pathsense_${++utteranceCounter}"
        tts?.speak(text, mode, null, utteranceId)
    }

    fun stop() {
        dualAudioController.stop()
        pendingFiles.values.forEach { runCatching { it.file.delete() } }
        pendingFiles.clear()
        tts?.stop()
    }

    fun release() {
        stop()
        tts?.shutdown()
        tts = null
        isReady = false
    }

    companion object {
        private const val TAG = "TtsLocaleManager"
        private const val DEFAULT_DEBOUNCE_MS = 2200L
        private const val REPEAT_TEXT_COOLDOWN_MS = 4500L

        fun formatDistance(meters: Double, language: AppLanguage): String {
            val formatted = String.format(Locale.US, "%.2f", meters.coerceAtLeast(0.0))
            return when (language) {
                AppLanguage.ENGLISH -> "$formatted meters"
                AppLanguage.HINDI -> "$formatted मीटर"
                AppLanguage.PUNJABI -> "$formatted ਮੀਟਰ"
            }
        }

        fun buildObstacleMessage(
            meters: Double,
            hazard: HazardLevel,
            language: AppLanguage
        ): String {
            val distText = formatDistance(meters, language)
            return when (language) {
                AppLanguage.ENGLISH -> when (hazard) {
                    HazardLevel.DANGER -> "Stop! Obstacle very close at $distText."
                    HazardLevel.CAUTION -> "Caution, obstacle ahead at $distText."
                    HazardLevel.SAFE -> "Path clear, $distText ahead."
                    HazardLevel.UNKNOWN -> "Waiting for ultrasonic sensor."
                }
                AppLanguage.HINDI -> when (hazard) {
                    HazardLevel.DANGER -> "रुकिए! $distText पर बहुत पास बाधा है।"
                    HazardLevel.CAUTION -> "सावधान, आगे $distText पर बाधा है।"
                    HazardLevel.SAFE -> "रास्ता साफ है, $distText।"
                    HazardLevel.UNKNOWN -> "सेंसर डेटा की प्रतीक्षा है।"
                }
                AppLanguage.PUNJABI -> when (hazard) {
                    HazardLevel.DANGER -> "ਰੁਕੋ! $distText 'ਤੇ ਬਹੁਤ ਨੇੜੇ ਰੁਕਾਵਟ ਹੈ।"
                    HazardLevel.CAUTION -> "ਸਾਵਧਾਨ, ਅੱਗੇ $distText 'ਤੇ ਰੁਕਾਵਟ ਹੈ।"
                    HazardLevel.SAFE -> "ਰਾਹ ਸਾਫ਼ ਹੈ, $distText।"
                    HazardLevel.UNKNOWN -> "ਸੈਂਸਰ ਡੇਟਾ ਦੀ ਉਡੀਕ ਹੈ।"
                }
            }
        }

        fun buildDualTestMessage(language: AppLanguage): String {
            return when (language) {
                AppLanguage.ENGLISH -> "PathSense dual audio test. Headphone and speaker active together."
                AppLanguage.HINDI -> "पाथसेंस डुअल ऑडियो टेस्ट। हेडफ़ोन और स्पीकर एक साथ चालू हैं।"
                AppLanguage.PUNJABI -> "ਪਾਥਸੈਂਸ ਡੁਅਲ ਆਡੀਓ ਟੈਸਟ। ਹੈੱਡਫ਼ੋਨ ਅਤੇ ਸਪੀਕਰ ਇਕੱਠੇ ਚਾਲੂ ਹਨ।"
            }
        }

        fun buildSosMessage(active: Boolean, language: AppLanguage): String {
            return when (language) {
                AppLanguage.ENGLISH -> if (active) "Emergency SOS activated." else "SOS cleared."
                AppLanguage.HINDI -> if (active) "आपातकालीन एसओएस सक्रिय।" else "एसओएस बंद कर दिया गया।"
                AppLanguage.PUNJABI -> if (active) "ਐਮਰਜੈਂਸੀ ਐਸਓਐਸ ਚਾਲੂ।" else "ਐਸਓਐਸ ਬੰਦ ਕਰ ਦਿੱਤਾ ਗਿਆ।"
            }
        }

        fun buildFallWarningMessage(language: AppLanguage): String {
            return when (language) {
                AppLanguage.ENGLISH -> "Possible fall detected. Tap I am safe within 10 seconds to cancel SOS."
                AppLanguage.HINDI -> "संभावित गिरावट का पता चला। एसओएस रोकने के लिए 10 सेकंड में मैं सुरक्षित हूं दबाएं।"
                AppLanguage.PUNJABI -> "ਸੰਭਾਵਿਤ ਡਿੱਗਣ ਦਾ ਪਤਾ ਲੱਗਾ। ਐਸਓਐਸ ਰੋਕਣ ਲਈ 10 ਸਕਿੰਟਾਂ ਵਿੱਚ ਮੈਂ ਸੁਰੱਖਿਅਤ ਹਾਂ ਦਬਾਓ।"
            }
        }

        fun buildTorchMessage(enabled: Boolean, language: AppLanguage): String {
            return when (language) {
                AppLanguage.ENGLISH -> if (enabled) "Flashlight on." else "Flashlight off."
                AppLanguage.HINDI -> if (enabled) "टॉर्च चालू।" else "टॉर्च बंद।"
                AppLanguage.PUNJABI -> if (enabled) "ਟਾਰਚ ਚਾਲੂ।" else "ਟਾਰਚ ਬੰਦ।"
            }
        }

        fun buildOfflineCurrencyFallback(noteValue: Int?, language: AppLanguage): String {
            val value = noteValue?.takeIf { it > 0 }
            return if (value != null) {
                when (language) {
                    AppLanguage.ENGLISH -> "Offline fallback: Detected Indian rupee $value note."
                    AppLanguage.HINDI -> "ऑफ़लाइन मोड: $value रुपये का नोट।"
                    AppLanguage.PUNJABI -> "ਆਫ਼ਲਾਈਨ ਮੋਡ: $value ਰੁਪਏ ਦਾ ਨੋਟ।"
                }
            } else {
                when (language) {
                    AppLanguage.ENGLISH -> "Offline mode: Camera AI unavailable. Check lighting or retry."
                    AppLanguage.HINDI -> "ऑफ़लाइन मोड: कैमरा एआई उपलब्ध नहीं है। दोबारा प्रयास करें।"
                    AppLanguage.PUNJABI -> "ਆਫ਼ਲਾਈਨ ਮੋਡ: ਕੈਮਰਾ ਏਆਈ ਉਪਲਬਧ ਨਹੀਂ ਹੈ। ਮੁੜ ਕੋਸ਼ਿਸ਼ ਕਰੋ।"
                }
            }
        }
    }
}
