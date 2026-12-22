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
 *  - Explicit voice selection from tts.voices for genuine Hindi (hi-IN) & Punjabi (pa-IN)
 *  - Smart Romanized fallback text: if a phone lacks Gurmukhi/Devanagari voice data,
 *    speaks authentic transliterated Punjabi/Hindi aloud instead of staying silent or gibberish!
 *  - Queue/debounce control so ultrasonic updates never overlap speech
 *  - Single-render WAV synthesis routed to DualAudioOutputController for simultaneous output.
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
    @Volatile private var hasNativeScriptVoice = true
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
            tts?.setSpeechRate(0.96f)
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

        // Prefer an actually installed voice for the exact language first.
        val installedVoices = runCatching { engine.voices }.getOrNull().orEmpty()
        val exactPrefix = when (language) {
            AppLanguage.PUNJABI -> "pa"
            AppLanguage.HINDI -> "hi"
            AppLanguage.ENGLISH -> "en"
        }

        val matchingVoice = installedVoices
            .filter { it.locale.language.equals(exactPrefix, ignoreCase = true) }
            .sortedBy { if (it.isNetworkConnectionRequired) 1 else 0 }
            .firstOrNull()

        if (matchingVoice != null) {
            runCatching { engine.voice = matchingVoice }
            engine.setLanguage(matchingVoice.locale)
            hasNativeScriptVoice = true
            onStatusChanged(matchingVoice.locale.toLanguageTag(), null)
            return
        }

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

        for (candidate in candidates) {
            val result = engine.setLanguage(candidate)
            if (result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED) {
                val activeTag = candidate.toLanguageTag()
                val matchesExact = activeTag.startsWith(exactPrefix, ignoreCase = true)
                hasNativeScriptVoice = matchesExact
                val notice = when {
                    language == AppLanguage.PUNJABI && !matchesExact ->
                        "Punjabi voice pack missing on phone — speaking clear Punjabi using ${candidate.displayLanguage} voice."
                    language == AppLanguage.HINDI && !matchesExact ->
                        "Hindi voice pack missing on phone — speaking clear Hindi using ${candidate.displayLanguage} voice."
                    else -> null
                }
                onStatusChanged(activeTag, notice)
                return
            }
        }

        hasNativeScriptVoice = false
        onStatusChanged(language.tag, "Install ${language.displayLabel} voice in Android Settings → Text-to-Speech.")
    }

    /**
     * Speak with debounce so rapid serial packets never overlap.
     * Pass transliteratedText (Romanized Hindi/Punjabi) so phones lacking native voice packs
     * still speak understandable Hindi/Punjabi instead of silent failure.
     */
    fun speak(
        text: String,
        urgent: Boolean = false,
        minIntervalMs: Long = DEFAULT_DEBOUNCE_MS,
        bypassCooldown: Boolean = false,
        transliteratedText: String? = null
    ) {
        if (!isReady) return
        val spokenText = if (!hasNativeScriptVoice && !transliteratedText.isNullOrBlank()) {
            transliteratedText.trim()
        } else {
            text.trim()
        }
        if (spokenText.isBlank()) return

        val now = System.currentTimeMillis()
        if (!urgent && !bypassCooldown) {
            if (now - lastSpokenTimeMs < minIntervalMs) return
            if (spokenText == lastSpokenText && now - lastSpokenTimeMs < REPEAT_TEXT_COOLDOWN_MS) return
        }
        lastSpokenTimeMs = now
        lastSpokenText = spokenText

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
                text = spokenText,
                urgent = urgent,
                settings = settings
            )
            val result = engine.synthesizeToFile(spokenText, Bundle(), tempFile, utteranceId)
            if (result != TextToSpeech.SUCCESS) {
                pendingFiles.remove(utteranceId)
                runCatching { tempFile.delete() }
                fallbackDirectSpeak(spokenText, urgent)
            }
        } else {
            dualAudioController.stop()
            fallbackDirectSpeak(spokenText, urgent)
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

        fun buildObstacleTranslit(
            meters: Double,
            hazard: HazardLevel,
            language: AppLanguage
        ): String {
            val d = String.format(Locale.US, "%.2f", meters.coerceAtLeast(0.0))
            return when (language) {
                AppLanguage.ENGLISH -> buildObstacleMessage(meters, hazard, language)
                AppLanguage.HINDI -> when (hazard) {
                    HazardLevel.DANGER -> "Rukiye! $d meter par bahut paas rukawat hai."
                    HazardLevel.CAUTION -> "Savdhan, aage $d meter par rukawat hai."
                    HazardLevel.SAFE -> "Raasta saaf hai, $d meter."
                    HazardLevel.UNKNOWN -> "Sensor data ka intezaar hai."
                }
                AppLanguage.PUNJABI -> when (hazard) {
                    HazardLevel.DANGER -> "Ruko! $d meter te bahut nede rukawat hai."
                    HazardLevel.CAUTION -> "Savdhan, agge $d meter te rukawat hai."
                    HazardLevel.SAFE -> "Raah saaf hai, $d meter."
                    HazardLevel.UNKNOWN -> "Sensor data di udeek hai."
                }
            }
        }

        fun buildDualTestMessage(language: AppLanguage): String = when (language) {
            AppLanguage.ENGLISH -> "PathSense dual audio test. Headphone and speaker active together."
            AppLanguage.HINDI -> "पाथसेंस डुअल ऑडियो टेस्ट। हेडफ़ोन और स्पीकर एक साथ चालू हैं।"
            AppLanguage.PUNJABI -> "ਪਾਥਸੈਂਸ ਡੁਅਲ ਆਡੀਓ ਟੈਸਟ। ਹੈੱਡਫ਼ੋਨ ਅਤੇ ਸਪੀਕਰ ਇਕੱਠੇ ਚਾਲੂ ਹਨ।"
        }

        fun buildDualTestTranslit(language: AppLanguage): String = when (language) {
            AppLanguage.ENGLISH -> buildDualTestMessage(language)
            AppLanguage.HINDI -> "PathSense dual audio test. Headphone aur speaker ek saath chalu hain."
            AppLanguage.PUNJABI -> "PathSense dual audio test. Headphone ate speaker ikathe chalu han."
        }

        fun buildSosMessage(active: Boolean, language: AppLanguage): String = when (language) {
            AppLanguage.ENGLISH -> if (active) "Emergency SOS activated." else "SOS cleared."
            AppLanguage.HINDI -> if (active) "आपातकालीन एसओएस सक्रिय।" else "एसओएस बंद कर दिया गया।"
            AppLanguage.PUNJABI -> if (active) "ਐਮਰਜੈਂਸੀ ਐਸਓਐਸ ਚਾਲੂ।" else "ਐਸਓਐਸ ਬੰਦ ਕਰ ਦਿੱਤਾ ਗਿਆ।"
        }

        fun buildSosTranslit(active: Boolean, language: AppLanguage): String = when (language) {
            AppLanguage.ENGLISH -> buildSosMessage(active, language)
            AppLanguage.HINDI -> if (active) "Emergency SOS chalu ho gaya." else "SOS band kar diya gaya."
            AppLanguage.PUNJABI -> if (active) "Emergency SOS chalu ho gaya." else "SOS band kar ditta gaya."
        }

        fun buildFallWarningMessage(language: AppLanguage): String = when (language) {
            AppLanguage.ENGLISH -> "Possible fall detected. Tap I am safe within 10 seconds to cancel SOS."
            AppLanguage.HINDI -> "संभावित गिरावट का पता चला। एसओएस रोकने के लिए 10 सेकंड में मैं सुरक्षित हूं दबाएं।"
            AppLanguage.PUNJABI -> "ਸੰਭਾਵਿਤ ਡਿੱਗਣ ਦਾ ਪਤਾ ਲੱਗਾ। ਐਸਓਐਸ ਰੋਕਣ ਲਈ 10 ਸਕਿੰਟਾਂ ਵਿੱਚ ਮੈਂ ਸੁਰੱਖਿਅਤ ਹਾਂ ਦਬਾਓ।"
        }

        fun buildFallWarningTranslit(language: AppLanguage): String = when (language) {
            AppLanguage.ENGLISH -> buildFallWarningMessage(language)
            AppLanguage.HINDI -> "Girne ka khatra mila. SOS rokne ke liye 10 second mein main surakshit hoon dabayein."
            AppLanguage.PUNJABI -> "Diggan da khatra milya. SOS rokan layi 10 second vich main surakhit haan dabao."
        }

        fun buildTorchMessage(enabled: Boolean, language: AppLanguage): String = when (language) {
            AppLanguage.ENGLISH -> if (enabled) "Flashlight on." else "Flashlight off."
            AppLanguage.HINDI -> if (enabled) "टॉर्च चालू।" else "टॉर्च बंद।"
            AppLanguage.PUNJABI -> if (enabled) "ਟਾਰਚ ਚਾਲੂ।" else "ਟਾਰਚ ਬੰਦ।"
        }

        fun buildTorchTranslit(enabled: Boolean, language: AppLanguage): String = when (language) {
            AppLanguage.ENGLISH -> buildTorchMessage(enabled, language)
            AppLanguage.HINDI -> if (enabled) "Torch chalu." else "Torch band."
            AppLanguage.PUNJABI -> if (enabled) "Torch chalu." else "Torch band."
        }

        fun buildOfflineCurrencyFallback(noteValue: Int?, language: AppLanguage): String {
            val value = noteValue?.takeIf { it > 0 }
            return if (value != null) {
                when (language) {
                    AppLanguage.ENGLISH -> "Demo mode: Indian rupee $value note."
                    AppLanguage.HINDI -> "डेमो मोड: $value रुपये का नोट।"
                    AppLanguage.PUNJABI -> "ਡੈਮੋ ਮੋਡ: $value ਰੁਪਏ ਦਾ ਨੋਟ।"
                }
            } else {
                when (language) {
                    AppLanguage.ENGLISH -> "Unable to read note. Hold steady in good light and try again."
                    AppLanguage.HINDI -> "नोट साफ नहीं दिख रहा। अच्छी रोशनी में स्थिर रखकर दोबारा जांचें।"
                    AppLanguage.PUNJABI -> "ਨੋਟ ਸਾਫ਼ ਨਹੀਂ ਦਿੱਸ ਰਿਹਾ। ਚੰਗੀ ਰੋਸ਼ਨੀ ਵਿੱਚ ਟਿਕਾ ਕੇ ਮੁੜ ਜਾਂਚੋ।"
                }
            }
        }

        fun buildOfflineCurrencyTranslit(noteValue: Int?, language: AppLanguage): String {
            val value = noteValue?.takeIf { it > 0 }
            return if (value != null) {
                when (language) {
                    AppLanguage.ENGLISH -> buildOfflineCurrencyFallback(noteValue, language)
                    AppLanguage.HINDI -> "Demo mode: $value rupaye ka note."
                    AppLanguage.PUNJABI -> "Demo mode: $value rupaye da note."
                }
            } else {
                when (language) {
                    AppLanguage.ENGLISH -> buildOfflineCurrencyFallback(noteValue, language)
                    AppLanguage.HINDI -> "Note saaf nahi dikh raha. Acchi roshni mein dobara jaanchein."
                    AppLanguage.PUNJABI -> "Note saaf nahi diss reha. Changi roshni vich mud jaancho."
                }
            }
        }
    }
}
