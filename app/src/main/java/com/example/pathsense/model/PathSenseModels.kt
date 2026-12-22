package com.example.pathsense.model

import com.example.pathsense.audio.DualOutputStatus
import com.example.pathsense.calibration.CalibrationSettings
import com.example.pathsense.hardware.HardwareRoutingState
import com.example.pathsense.packs.OfflineStorageSummary
import com.example.pathsense.safety.AlertLogEntry
import com.example.pathsense.safety.SavedContact

/**
 * Primary supported demo languages with Android TTS / SpeechRecognizer BCP-47 tags.
 */
enum class AppLanguage(
    val tag: String,
    val displayLabel: String,
    val shortCode: String,
    val promptLanguageName: String
) {
    ENGLISH("en-IN", "English", "EN", "English"),
    HINDI("hi-IN", "हिन्दी", "HI", "Hindi (Devanagari script)"),
    PUNJABI("pa-IN", "ਪੰਜਾਬੀ", "PA", "Punjabi (Gurmukhi script)")
}

enum class HazardLevel {
    UNKNOWN,
    SAFE,
    CAUTION,
    DANGER
}

enum class VoiceCommand {
    TRIGGER_SOS,
    CANCEL_SOS,
    CHECK_DISTANCE,
    DETECT_CURRENCY,
    TOGGLE_TORCH
}

enum class ScanMode {
    AUTO,
    CURRENCY,
    SCENE
}

data class TelemetryPacket(
    val distanceMeters: Double? = null,
    val alertActive: Boolean? = null,
    val sosActive: Boolean? = null,
    val noteValue: Int? = null,
    val rawLine: String = "",
    val timestampMs: Long = System.currentTimeMillis()
)

sealed interface BtConnectionState {
    data object Disconnected : BtConnectionState
    data class Connecting(val deviceName: String) : BtConnectionState
    data class Connected(val deviceName: String) : BtConnectionState
    data class Reconnecting(val deviceName: String, val attempt: Int) : BtConnectionState
    data class Error(val message: String) : BtConnectionState
}

data class CachedLocation(
    val latitude: Double,
    val longitude: Double,
    val timestampMs: Long,
    val isLive: Boolean
)

sealed interface AiResultState {
    data object Idle : AiResultState
    data object Loading : AiResultState
    data class Success(
        val text: String,
        val sourceLabel: String,
        val isOfflineFallback: Boolean = false,
        val transliteratedText: String? = null,
        val confidenceBadge: String? = null,
        val detailNote: String? = null,
        val detailedReport: String? = null,
        val isStreaming: Boolean = false
    ) : AiResultState

    data class Error(
        val message: String,
        val fallbackSpoken: String? = null
    ) : AiResultState
}

sealed interface VoiceState {
    data object Idle : VoiceState
    data class Listening(val language: AppLanguage) : VoiceState
    data class Processing(val label: String) : VoiceState
    data class Recognized(val command: VoiceCommand, val transcript: String) : VoiceState
    data object Canceled : VoiceState
    data class Error(val message: String) : VoiceState
}

/**
 * Unified UI state held in PathSenseViewModel.
 * Never wiped on transient Bluetooth reconnects so demo coordinates/alerts remain intact.
 */
data class PathSenseUiState(
    val language: AppLanguage = AppLanguage.ENGLISH,
    val distanceMeters: Double? = null,
    val hazardLevel: HazardLevel = HazardLevel.UNKNOWN,
    val alertActive: Boolean = false,
    val sosActive: Boolean = false,
    val lastNoteValue: Int? = null,
    val lastRawPacket: String = "—",
    val lastPacketTimeMs: Long = 0L,
    val btState: BtConnectionState = BtConnectionState.Disconnected,
    val autoReconnect: Boolean = true,
    val keepScreenOn: Boolean = true,
    val simulatorEnabled: Boolean = true,
    val simForceOfflineAiFallback: Boolean = false,
    val simFallbackNoteValue: Int = 500,
    val simDistanceMeters: Double = 1.45,
    val hapticsEnabled: Boolean = true,
    val ttsNotice: String? = null,
    val activeTtsLocaleTag: String = "en-IN",
    val location: CachedLocation? = null,
    val esp32CamUrl: String = "http://192.168.4.1/capture",
    val previewSourceLabel: String = "Demo Sample",
    val aiState: AiResultState = AiResultState.Idle,
    val voiceState: VoiceState = VoiceState.Idle,
    val emergencyDialNumber: String = "112",
    val rapidSosToggleCount: Int = 0,
    val calibration: CalibrationSettings = CalibrationSettings(),
    val dualOutputStatus: DualOutputStatus = DualOutputStatus(),
    val micLevelNormalized: Float = 0f,
    val torchOn: Boolean = false,
    val torchAvailable: Boolean = true,
    val sosStrobeEnabled: Boolean = true,
    val fallDetectionEnabled: Boolean = true,
    val fallCountdownSeconds: Int? = null,
    val alertLog: List<AlertLogEntry> = emptyList(),
    val savedContacts: List<SavedContact> = emptyList(),
    val scanMode: ScanMode = ScanMode.AUTO,
    val liveCameraMode: Boolean = false,
    val autoScanEnabled: Boolean = false,
    val askState: AiResultState = AiResultState.Idle,
    val offlinePackSummary: OfflineStorageSummary = OfflineStorageSummary(),
    val hardwareRouting: HardwareRoutingState = HardwareRoutingState(),
    val preferOfflineAudit: Boolean = false
)
