package com.example.pathsense.vision

import android.graphics.Bitmap
import android.util.Log
import com.example.pathsense.model.AppLanguage
import com.example.pathsense.model.ScanMode
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

data class VisionAnalysisResult(
    val kind: String,
    val isIndianCurrency: Boolean,
    val denominationInr: Int,
    val confidence: String,
    val noteDetail: String,
    val spokenSummary: String,
    val transliteratedSummary: String,
    val modelLabel: String,
    val conditionRating: String = "INTACT",
    val wearScore: Int = 0,
    val tapeDetected: Boolean = false,
    val tearDetected: Boolean = false,
    val creaseDetected: Boolean = false,
    val stainOrInkDetected: Boolean = false,
    val lightingWarning: String = "",
    val detailedReport: String = ""
)

/**
 * Gemini multimodal & multilingual backend powered by Firebase AI Logic (no API key required).
 * Uses gemini-4-hydrogen (ThinkingLevel.LOW) with automatic transient failover to
 * gemini-3.5-flash-lite (ThinkingLevel.MINIMAL).
 *
 * Upgraded capabilities:
 *  - NO artificial maxOutputTokens cap (uses full native model output limit)
 *  - Real token-by-token streaming callbacks with clean coroutine cancellation
 *  - Full structured currency authenticity + physical condition audit (taping, tears, creases, stains, fading, wear)
 *  - Native audio/wav transcription helper for external-mic captured utterances
 */
class GeminiVisionClient {

    private val visionSchema = Schema.obj(
        properties = mapOf(
            "kind" to Schema.enumeration(
                values = listOf("CURRENCY_NOTE", "MULTIPLE_NOTES", "SCENE", "UNCLEAR"),
                description = "Primary category of what is in the image"
            ),
            "isIndianCurrency" to Schema.boolean(
                description = "True only if a real or photographed Indian Rupee banknote is clearly visible"
            ),
            "denominationInr" to Schema.integer(
                description = "Exact rupee denomination visible (10, 20, 50, 100, 200, 500, 2000), or 0 if not clearly visible or not currency"
            ),
            "confidence" to Schema.enumeration(
                values = listOf("HIGH", "MEDIUM", "LOW"),
                description = "Visual certainty of the reading"
            ),
            "noteDetail" to Schema.string(
                description = "English verification summary of color, numeral, motif, and key visual cues seen"
            ),
            "conditionRating" to Schema.enumeration(
                values = listOf("INTACT", "MINOR_WEAR", "TAPED_OR_DAMAGED", "UNFIT", "NOT_APPLICABLE"),
                description = "Physical usability rating of the currency note (or NOT_APPLICABLE if not currency)"
            ),
            "wearScore" to Schema.integer(
                description = "Physical wear-and-tear score 0 (pristine) to 100 (severely damaged/unfit)"
            ),
            "tapeDetected" to Schema.boolean(
                description = "True if any cello-tape, adhesive patch, shiny strip, or mending tape is visible on the note"
            ),
            "tearDetected" to Schema.boolean(
                description = "True if tears, cuts, pinholes, or missing corners/edges are visible"
            ),
            "creaseDetected" to Schema.boolean(
                description = "True if heavy folds, creases, or crumpling are visible"
            ),
            "stainOrInkDetected" to Schema.boolean(
                description = "True if ink marks, writing, oil/dirt stains, or severe fading are visible"
            ),
            "lightingWarning" to Schema.string(
                description = "Honest warning if glare, shadow, blur, occlusion, or cropping limits confidence; empty string if frame is clear"
            ),
            "detailedReport" to Schema.string(
                description = "Full, untruncated structured inspection report covering denomination cues, authenticity observations, exact defect locations (tape/adhesive, tears, missing corners, pinholes, creases, stains, ink, fading), lighting caveats, and usability recommendation. No length limit."
            ),
            "spokenSummary" to Schema.string(
                description = "Clear natural spoken summary in the requested target language script (English, Devanagari Hindi, or Gurmukhi Punjabi) suitable for TTS read-aloud"
            ),
            "transliteratedSummary" to Schema.string(
                description = "Same spokenSummary written in plain English letters (Romanized Hindi/Punjabi, or identical English) for fallback speech synthesis"
            )
        )
    )

    private fun createVisionModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = visionSchema
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private fun createTextModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryVisionModel: GenerativeModel by lazy {
        // gemini-4-hydrogen defaults to HIGH and rejects MINIMAL with HTTP 400; LOW minimizes latency safely.
        createVisionModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }

    private val fallbackVisionModel: GenerativeModel by lazy {
        createVisionModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
    }

    private val primaryTextModel: GenerativeModel by lazy {
        createTextModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }

    private val fallbackTextModel: GenerativeModel by lazy {
        createTextModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
    }

    suspend fun detectCurrencyOrScene(
        bitmap: Bitmap,
        language: AppLanguage,
        scanMode: ScanMode = ScanMode.AUTO,
        onProgressChars: ((Int) -> Unit)? = null
    ): VisionAnalysisResult {
        val promptText = buildVisionPrompt(language, scanMode)
        val inputContent = content {
            image(bitmap)
            text(promptText)
        }

        val (rawJson, modelLabel) = runWithFallback(primaryVisionModel, fallbackVisionModel) { model, label ->
            val buffer = StringBuilder()
            model.generateContentStream(inputContent).collect { chunk ->
                currentCoroutineContext().ensureActive()
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                    onProgressChars?.invoke(buffer.length)
                }
            }
            buffer.toString().trim() to label
        }

        if (rawJson.isBlank()) {
            throw IllegalStateException("Gemini returned an empty response.")
        }

        return parseVisionJson(rawJson, modelLabel)
    }

    /**
     * Full, untruncated streaming multilingual assistant using Firebase AI Logic (EN / HI / PA).
     * Emits accumulated text chunks via [onStreamChunk] as tokens arrive.
     */
    suspend fun askAssistant(
        question: String,
        language: AppLanguage,
        onStreamChunk: ((partialText: String, modelLabel: String) -> Unit)? = null
    ): Pair<String, String> {
        val prompt = "You are PathSense, a calm, expert assistive inspection guide for visually impaired users in India. " +
            "Provide a complete, thorough, untruncated answer in ${language.promptLanguageName}. " +
            "Do not cut off explanations prematurely; cover all relevant details clearly and naturally.\nUser: ${question.trim()}"

        val (answer, modelLabel) = runWithFallback(primaryTextModel, fallbackTextModel) { model, label ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                currentCoroutineContext().ensureActive()
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                    onStreamChunk?.invoke(buffer.toString(), label)
                }
            }
            buffer.toString().trim() to label
        }

        if (answer.isBlank()) {
            throw IllegalStateException("Gemini returned an empty answer.")
        }
        return answer to modelLabel
    }

    /**
     * Transcribes an app-owned WAV recording captured from a selected external/built-in mic.
     */
    suspend fun transcribeAudioWav(wavBytes: ByteArray, language: AppLanguage): Pair<String, String> {
        val prompt = "Transcribe the exact spoken words from this audio recording. " +
            "The user may speak in ${language.promptLanguageName}, English, Hindi, or Punjabi (or code-mixed Hinglish/Punglish). " +
            "Return ONLY the clean transcript text with no quotes or commentary. " +
            "If only silence or noise is audible, return an empty string."
        val inputContent = content {
            inlineData(wavBytes, "audio/wav")
            text(prompt)
        }
        return runWithFallback(primaryTextModel, fallbackTextModel) { model, label ->
            val buffer = StringBuilder()
            model.generateContentStream(inputContent).collect { chunk ->
                currentCoroutineContext().ensureActive()
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                }
            }
            buffer.toString().trim() to label
        }
    }

    private fun buildVisionPrompt(language: AppLanguage, scanMode: ScanMode): String {
        val scriptRule = when (language) {
            AppLanguage.ENGLISH -> "spokenSummary MUST be natural simple English. transliteratedSummary MUST be the exact same English sentence."
            AppLanguage.HINDI -> "spokenSummary MUST be natural simple Hindi written in Devanagari script (e.g., 'यह 500 रुपये का नोट है।'). transliteratedSummary MUST be the exact same Hindi sentence in plain Roman/English letters (e.g., 'Yeh 500 rupaye ka note hai.')."
            AppLanguage.PUNJABI -> "spokenSummary MUST be natural simple Punjabi written in Gurmukhi script (e.g., 'ਇਹ 500 ਰੁਪਏ ਦਾ ਨੋਟ ਹੈ।'). transliteratedSummary MUST be the exact same Punjabi sentence in plain Roman/English letters (e.g., 'Eh 500 rupaye da note hai.')."
        }

        val modeFocus = when (scanMode) {
            ScanMode.CURRENCY ->
                "FOCUS: Complete Indian Currency Note verification & PHYSICAL CONDITION AUDIT. Inspect printed digits (English and Devanagari १०, २०, ५०, १००, २००, ५००, २०००), base color, RBI seal, security thread, latent image, and reverse motif. Thoroughly inspect physical condition across the whole note: cello-tape/adhesive patches and locations, tears, cuts, pinholes, missing corners, heavy creases/folds, crumpling, ink marks, stains, fading, and overall usability fitness. If blurry/dark/cropped or NOT currency, set isIndianCurrency=false, denominationInr=0, kind='UNCLEAR' or 'SCENE', confidence='LOW', conditionRating='NOT_APPLICABLE', and state exact lighting/framing warnings."
            ScanMode.SCENE ->
                "FOCUS: Full scene & obstacle guidance ahead. Describe obstacles, doorways, stairs, people, vehicles, hazards, and spatial positions (left, right, ahead, near, far) with helpful detail. Still identify and audit any currency note filling the frame."
            ScanMode.AUTO ->
                "FOCUS: If an Indian Rupee currency note is visible, perform full denomination verification AND physical condition audit (taping, tears, creases, stains, fading, wear score) first. Otherwise, describe the scene, obstacles, and objects ahead thoroughly."
        }

        return """
            You are PathSense, a production-grade assistive vision & currency condition inspection system in India.
            Analyze the attached image carefully and return ONLY the requested JSON fields.

            INDIAN RUPEE VISUAL VERIFICATION GUIDE (verify numeral + color + motif together; do NOT guess):
            - ₹10 (New): Chocolate brown, Konark Sun Temple wheel motif, Devanagari १० / 10.
            - ₹20 (New): Greenish yellow (chartreuse), Ellora Caves motif, २० / 20.
            - ₹50 (New): Fluorescent bright blue/cyan, Hampi stone chariot motif, ५० / 50.
            - ₹100 (New): Lavender/purple, Rani Ki Vav motif, १०० / 100.
            - ₹200 (New): Bright orange-yellow, Sanchi Stupa motif, २०० / 200.
            - ₹500 (New): Stone grey/olive-grey, Red Fort (Lal Qila) motif, ५०० / 500.
            - ₹2000 (Withdrawn/Old): Magenta/pink, Mangalyaan motif, २००० / 2000.

            STRICT ACCURACY RULES:
            1. NEVER guess a denomination unless at least two matching cues agree. Never default to 500.
            2. Inspect physical condition honestly: note visible tape/glossy adhesive strips, tears, missing corners, pinholes, creases, stains, ink marks, and fading with approximate region (top-left, center, bottom-right, etc.).
            3. If lighting glare, shadows, blur, or angle limits certainty, explicitly record it in lightingWarning and detailedReport.
            4. detailedReport has NO length cap — provide a thorough, clear, well-organized inspection report.
            5. Keep spokenSummary natural and easy to listen to via TTS (mention denomination + any tape/damage warning if present).
            6. $modeFocus
            7. LANGUAGE: $scriptRule
        """.trimIndent()
    }

    private fun parseVisionJson(rawJson: String, modelLabel: String): VisionAnalysisResult {
        val cleaned = rawJson
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val json = JSONObject(cleaned)
        val kind = json.optString("kind", "SCENE")
        val isCurrency = json.optBoolean("isIndianCurrency", false)
        val denom = json.optInt("denominationInr", 0).coerceAtLeast(0)
        val confidence = json.optString("confidence", "MEDIUM")
        val detail = json.optString("noteDetail", "").trim()
        val conditionRating = json.optString("conditionRating", if (isCurrency) "INTACT" else "NOT_APPLICABLE")
        val wearScore = json.optInt("wearScore", 0).coerceIn(0, 100)
        val tape = json.optBoolean("tapeDetected", false)
        val tear = json.optBoolean("tearDetected", false)
        val crease = json.optBoolean("creaseDetected", false)
        val stain = json.optBoolean("stainOrInkDetected", false)
        val lightingWarning = json.optString("lightingWarning", "").trim()
        val detailedReport = json.optString("detailedReport", detail).trim()
        val spoken = json.optString("spokenSummary", "").trim().replace('\n', ' ')
        val translit = json.optString("transliteratedSummary", spoken).trim().replace('\n', ' ')
            .ifBlank { spoken }

        if (spoken.isBlank()) {
            throw IllegalStateException("Gemini returned an empty spoken summary.")
        }

        return VisionAnalysisResult(
            kind = kind,
            isIndianCurrency = isCurrency,
            denominationInr = denom,
            confidence = confidence,
            noteDetail = detail,
            spokenSummary = spoken,
            transliteratedSummary = translit,
            modelLabel = modelLabel,
            conditionRating = conditionRating,
            wearScore = wearScore,
            tapeDetected = tape,
            tearDetected = tear,
            creaseDetected = crease,
            stainOrInkDetected = stain,
            lightingWarning = lightingWarning,
            detailedReport = detailedReport
        )
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel, String) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) {
                block(primary, "Gemini 4 Hydrogen")
            }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; failing over", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) {
                throw e
            }
            Log.w(TAG, "Primary model hit transient failure; failing over", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) {
            block(fallback, "Gemini 3.5 Flash-Lite")
        }
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_REGEX.containsMatchIn(message) ||
                TRANSIENT_PHRASES.any { it in message }
        }
        return false
    }

    companion object {
        private const val TAG = "GeminiVisionClient"
        private const val PRIMARY_TIMEOUT_MS = 120_000L
        private const val FALLBACK_TIMEOUT_MS = 180_000L
        private val TRANSIENT_HTTP_REGEX = Regex("\\b(?:429|503|504)\\b")
        private val NON_TRANSIENT_HTTP_REGEX = Regex("\\b(?:400|401|403)\\b")
        private val TRANSIENT_PHRASES = listOf(
            "unavailable",
            "overloaded",
            "high demand",
            "resource exhausted",
            "resource_exhausted",
            "quota",
            "rate limit",
            "too many requests",
            "deadline exceeded"
        )

        /** Pure parser helper exported for unit testing. */
        fun parseJsonForTest(rawJson: String): VisionAnalysisResult =
            GeminiVisionClient().parseVisionJson(rawJson, "Test")
    }
}
