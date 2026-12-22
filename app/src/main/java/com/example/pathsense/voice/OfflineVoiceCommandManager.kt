package com.example.pathsense.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.example.pathsense.model.AppLanguage
import com.example.pathsense.model.VoiceCommand
import com.example.pathsense.model.VoiceState
import java.util.Locale

/**
 * Multilingual voice command recognizer for English (en-IN), Hindi (hi-IN), and Punjabi (pa-IN).
 * Tries offline recognition first for fast response; if the phone lacks a downloaded Hindi/Punjabi
 * offline voice pack, automatically retries with online recognition so all 3 languages always work!
 */
class OfflineVoiceCommandManager(
    context: Context,
    private val onStateChanged: (VoiceState) -> Unit,
    private val onCommandMatched: (VoiceCommand, String) -> Unit,
    private val onMicLevelChanged: (Float) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private var recognizer: SpeechRecognizer? = null
    private var activeLanguage: AppLanguage = AppLanguage.ENGLISH
    private var retriedOnline = false
    @Volatile var micSensitivityTrim: Float = 1.0f

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(appContext)

    fun startListening(language: AppLanguage, preferOffline: Boolean = true) {
        activeLanguage = language
        retriedOnline = !preferOffline
        if (!isAvailable()) {
            onStateChanged(
                VoiceState.Error("Speech recognition service unavailable on this device.")
            )
            return
        }

        ensureRecognizer()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language.tag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language.tag)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        }

        try {
            recognizer?.cancel()
            onStateChanged(VoiceState.Listening(language))
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            onStateChanged(VoiceState.Error("Could not start microphone: ${e.message ?: "error"}"))
        }
    }

    fun stopListening() {
        runCatching { recognizer?.stopListening() }
        onStateChanged(VoiceState.Processing("Processing speech…"))
    }

    fun cancelListening() {
        runCatching { recognizer?.cancel() }
        onMicLevelChanged(0f)
        onStateChanged(VoiceState.Canceled)
    }

    private fun ensureRecognizer() {
        if (recognizer != null) return
        recognizer = SpeechRecognizer.createSpeechRecognizer(appContext).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    onStateChanged(VoiceState.Listening(activeLanguage))
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) {
                    val rawNormalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    onMicLevelChanged((rawNormalized * micSensitivityTrim).coerceIn(0f, 1f))
                }
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    onMicLevelChanged(0f)
                    onStateChanged(VoiceState.Processing("Recognizing…"))
                }

                override fun onError(error: Int) {
                    // Auto-retry online when Hindi/Punjabi offline voice pack is missing on device.
                    val missingPack = error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                        error == SpeechRecognizer.ERROR_NETWORK ||
                        error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                    if (missingPack && !retriedOnline) {
                        retriedOnline = true
                        startListening(activeLanguage, preferOffline = false)
                        return
                    }

                    val message = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH ->
                            "No command heard. Try: SOS, Distance, Note, or Torch."
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            "Listening timed out. Tap mic to try again."
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            "Connect internet or download ${activeLanguage.displayLabel} voice pack."
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                            "${activeLanguage.displayLabel} voice pack missing — trying default voice."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            "Microphone permission required for voice commands."
                        SpeechRecognizer.ERROR_AUDIO ->
                            "Audio capture error. Please retry."
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                            "Voice recognizer busy. Please wait a second."
                        else -> "Voice recognition error ($error)."
                    }
                    onStateChanged(VoiceState.Error(message))
                }

                override fun onResults(results: Bundle?) {
                    val matches = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        .orEmpty()
                    handleMatches(matches)
                }

                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
        }
    }

    private fun handleMatches(candidates: List<String>) {
        if (candidates.isEmpty()) {
            onStateChanged(VoiceState.Error("No speech recognized. Try again."))
            return
        }
        for (phrase in candidates) {
            val matched = matchCommand(phrase)
            if (matched != null) {
                onStateChanged(VoiceState.Recognized(matched, phrase))
                onCommandMatched(matched, phrase)
                return
            }
        }
        onStateChanged(
            VoiceState.Error("Heard: \"${candidates.first()}\" — say SOS, Distance, Note, or Torch.")
        )
    }

    fun release() {
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
        recognizer = null
    }

    companion object {
        private val CANCEL_SOS_KEYWORDS = listOf(
            "cancel sos", "stop sos", "clear sos", "off sos", "i am safe", "safe now", "cancel",
            "एसओएस बंद", "बंद करो", "रद्द", "मैं सुरक्षित", "सुरक्षित हूं", "सुरक्षित हूँ",
            "ਐਸਓਐਸ ਬੰਦ", "ਬੰਦ ਕਰੋ", "ਰੱਦ ਕਰੋ", "ਮੈਂ ਸੁਰੱਖਿਅਤ", "ਸੁਰੱਖਿਅਤ ਹਾਂ",
            "sos band", "band karo", "radd", "theek hoon", "main theek haan"
        )

        private val SOS_KEYWORDS = listOf(
            "sos", "emergency", "help", "danger alert", "call help", "save me",
            "आपातकाल", "बचाओ", "मदद", "खतरा", "हेल्प", "एसओएस",
            "ਐਮਰਜੈਂਸੀ", "ਬਚਾਓ", "ਮਦਦ", "ਖ਼ਤਰਾ", "ਖਤਰਾ", "ਹੈਲਪ", "ਐਸਓਐਸ",
            "bachao", "madad", "aapatkal"
        )

        private val TORCH_KEYWORDS = listOf(
            "torch", "flashlight", "light", "flash",
            "टॉर्च", "लाइट", "फ्लैश", "रोशनी",
            "ਟਾਰਚ", "ਲਾਈਟ", "ਫਲੈਸ਼", "ਰੋਸ਼ਨੀ",
            "roshni", "torch chalu", "torch band", "light on", "light off"
        )

        private val DISTANCE_KEYWORDS = listOf(
            "distance", "how far", "obstacle", "check path", "ahead", "meter", "meters",
            "दूरी", "कितनी दूर", "बाधा", "आगे", "रास्ता", "मीटर", "सामने क्या",
            "ਦੂਰੀ", "ਕਿੰਨੀ ਦੂਰ", "ਰੁਕਾਵਟ", "ਅੱਗੇ", "ਰਾਹ", "ਮੀਟਰ", "ਸਾਹਮਣੇ ਕੀ",
            "doori", "kitni door", "aage", "agge", "distance batao", "check distance"
        )

        private val CURRENCY_KEYWORDS = listOf(
            "currency", "note", "money", "rupee", "rupees", "scene", "detect", "scan", "read", "camera", "what is this",
            "रुपये", "रुपया", "नोट", "पैसे", "पैसा", "पहचानो", "कैमरा", "दृश्य", "स्कैन", "क्या है", "कितने का नोट",
            "ਰੁਪਏ", "ਰੁਪਈਆ", "ਨੋਟ", "ਪੈਸੇ", "ਪੈਸਾ", "ਪਛਾਣੋ", "ਕੈਮਰਾ", "ਦ੍ਰਿਸ਼", "ਸਕੈਨ", "ਕੀ ਹੈ", "ਕਿੰਨੇ ਦਾ ਨੋਟ",
            "paise", "rupaye", "note batao", "check note", "scan note", "kitne ka note", "kine da note"
        )

        fun matchCommand(rawTranscript: String): VoiceCommand? {
            val normalized = rawTranscript.trim().lowercase(Locale.ROOT)
            if (normalized.isEmpty()) return null
            if (CANCEL_SOS_KEYWORDS.any { normalized.contains(it) }) return VoiceCommand.CANCEL_SOS
            if (SOS_KEYWORDS.any { normalized.contains(it) }) return VoiceCommand.TRIGGER_SOS
            if (TORCH_KEYWORDS.any { normalized.contains(it) }) return VoiceCommand.TOGGLE_TORCH
            if (DISTANCE_KEYWORDS.any { normalized.contains(it) }) return VoiceCommand.CHECK_DISTANCE
            if (CURRENCY_KEYWORDS.any { normalized.contains(it) }) return VoiceCommand.DETECT_CURRENCY
            return null
        }
    }
}
