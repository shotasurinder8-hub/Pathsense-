package com.example.pathsense

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.pathsense.audio.DualAudioOutputController
import com.example.pathsense.audio.HapticAlertManager
import com.example.pathsense.audio.TtsLocaleManager
import com.example.pathsense.bluetooth.BluetoothSppManager
import com.example.pathsense.bluetooth.SerialPacketParser
import com.example.pathsense.calibration.CalibrationManager
import com.example.pathsense.calibration.CalibrationSettings
import com.example.pathsense.location.LocationCacheHelper
import com.example.pathsense.hardware.DeviceRoutingManager
import com.example.pathsense.model.AiResultState
import com.example.pathsense.model.AppLanguage
import com.example.pathsense.model.BtConnectionState
import com.example.pathsense.model.CachedLocation
import com.example.pathsense.model.HazardLevel
import android.content.Context
import com.example.pathsense.model.PathSenseUiState
import com.example.pathsense.model.ScanMode
import com.example.pathsense.model.TelemetryPacket
import com.example.pathsense.model.VoiceCommand
import com.example.pathsense.model.VoiceState
import com.example.pathsense.packs.OfflinePackManager
import com.example.pathsense.safety.AlertLogEntry
import com.example.pathsense.safety.AlertLogHelper
import com.example.pathsense.safety.EmergencyContactsHelper
import com.example.pathsense.safety.FallDetector
import com.example.pathsense.safety.TorchHelper
import com.example.pathsense.vision.Esp32CamClient
import com.example.pathsense.vision.GeminiVisionClient
import com.example.pathsense.vision.OfflineNoteAuditPipeline
import com.example.pathsense.voice.NativeAudioCaptureEngine
import com.example.pathsense.voice.OfflineVoiceCommandManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Central state coordinator for PathSense.
 * Preserves distance, SOS, note, and coordinate cache across minor Bluetooth reconnects.
 */
class PathSenseViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val _uiState = MutableStateFlow(PathSenseUiState())
    val uiState: StateFlow<PathSenseUiState> = _uiState.asStateFlow()

    private val _previewBitmap = MutableStateFlow<Bitmap?>(null)
    val previewBitmap: StateFlow<Bitmap?> = _previewBitmap.asStateFlow()

    private val btManager = BluetoothSppManager(appContext)
    private val simParser = SerialPacketParser()
    private val haptics = HapticAlertManager(appContext)
    private val esp32Client = Esp32CamClient()
    private val geminiClient = GeminiVisionClient()
    private val calibrationManager = CalibrationManager(appContext)
    private val dualAudioController = DualAudioOutputController(appContext)
    private val torchHelper = TorchHelper(appContext)
    private val alertLogHelper = AlertLogHelper(appContext)
    private val contactsHelper = EmergencyContactsHelper(appContext)
    val packManager = OfflinePackManager(appContext)
    val deviceRouting = DeviceRoutingManager(appContext)
    private val nativeAudioEngine = NativeAudioCaptureEngine(appContext)
    private val fallDetector = FallDetector(appContext) {
        triggerFallAlert()
    }

    private val ttsManager = TtsLocaleManager(
        context = appContext,
        dualAudioController = dualAudioController,
        settingsProvider = { calibrationManager.current }
    ) { activeTag, notice ->
        _uiState.update { it.copy(activeTtsLocaleTag = activeTag, ttsNotice = notice) }
    }

    val locationHelper = LocationCacheHelper(appContext) { loc ->
        _uiState.update { it.copy(location = loc) }
    }

    private var sweepJob: Job? = null
    private var burstSosJob: Job? = null
    private var fallCountdownJob: Job? = null
    private var activeAiJob: Job? = null
    private var activeAskJob: Job? = null
    private val packDownloadJobs = mutableMapOf<String, Job>()
    private var isSweeping = false
    private var lastDangerLogMs = 0L
    val sweepActiveFlow = MutableStateFlow(false)

    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        val savedLangTag = prefs.getString(KEY_SELECTED_LANGUAGE, AppLanguage.ENGLISH.tag)
        val savedLang = AppLanguage.entries.firstOrNull { it.tag == savedLangTag } ?: AppLanguage.ENGLISH
        // Hydrate cached location, alert log, saved contacts, torch capability, and persisted language immediately.
        locationHelper.getCachedLocation()?.let { cached ->
            _uiState.update { it.copy(location = cached) }
        }
        _uiState.update {
            it.copy(
                language = savedLang,
                torchAvailable = torchHelper.hasTorch,
                alertLog = alertLogHelper.getAll(),
                savedContacts = contactsHelper.load()
            )
        }
        ttsManager.setLanguage(savedLang)
        if (fallDetector.isAvailable) {
            fallDetector.start()
        }

        // Load bundled stage-demo image safely on background thread.
        viewModelScope.launch {
            esp32Client.loadDrawableSample(appContext, R.drawable.sample_scene_demo)?.let { bmp ->
                _previewBitmap.value = bmp
            }
        }

        // Observe Classic Bluetooth SPP state (never clears UI state on disconnect/reconnect).
        viewModelScope.launch {
            var prevBt: BtConnectionState = BtConnectionState.Disconnected
            btManager.connectionState.collect { state ->
                _uiState.update { it.copy(btState = state) }
                if (state is BtConnectionState.Connected && prevBt !is BtConnectionState.Connected) {
                    recordLog("Sensor connected", state.deviceName, AlertLogEntry.Kind.INFO)
                } else if (state is BtConnectionState.Disconnected && prevBt is BtConnectionState.Connected) {
                    recordLog("Sensor disconnected", "Switched safely to standby", AlertLogEntry.Kind.WARNING)
                }
                prevBt = state
            }
        }

        // Observe persisted CalibrationSettings and reclassify live obstacle state smoothly.
        viewModelScope.launch {
            calibrationManager.settings.collect { cal ->
                _uiState.update { current ->
                    val nextHazard = current.distanceMeters?.let { d ->
                        classifyHazard(d, current.alertActive, cal)
                    } ?: current.hazardLevel
                    current.copy(calibration = cal, hazardLevel = nextHazard)
                }
            }
        }

        // Observe active audio output routes (headset vs speaker).
        viewModelScope.launch {
            dualAudioController.status.collect { status ->
                _uiState.update { it.copy(dualOutputStatus = status) }
            }
        }

        // Observe modular offline pack summary & storage stats.
        viewModelScope.launch {
            packManager.summary.collect { summary ->
                _uiState.update { it.copy(offlinePackSummary = summary) }
            }
        }

        // Observe built-in & external Camera2/USB/mic routing devices.
        viewModelScope.launch {
            deviceRouting.state.collect { routing ->
                _uiState.update { it.copy(hardwareRouting = routing) }
            }
        }

        // Observe live parsed serial telemetry from HC-05.
        viewModelScope.launch {
            btManager.packets.collect { packet ->
                applyTelemetryPacket(packet, speakRoutine = true)
            }
        }

        // Seed initial simulator reading so demo UI is immediately alive on launch.
        applySimulatedDistance(1.45, speakNow = false)
    }

    fun setLanguage(language: AppLanguage, speakFeedback: Boolean = true) {
        prefs.edit().putString(KEY_SELECTED_LANGUAGE, language.tag).apply()
        _uiState.update { it.copy(language = language) }
        ttsManager.setLanguage(language)
        if (!speakFeedback) return
        val dist = _uiState.value.distanceMeters
        if (dist != null) {
            val hazard = classifyHazard(dist, _uiState.value.alertActive, calibrationManager.current)
            ttsManager.speak(
                text = TtsLocaleManager.buildObstacleMessage(dist, hazard, language),
                urgent = true,
                bypassCooldown = true,
                transliteratedText = TtsLocaleManager.buildObstacleTranslit(dist, hazard, language)
            )
        }
    }

    fun setAutoReconnect(enabled: Boolean) {
        btManager.setAutoReconnect(enabled)
        _uiState.update { it.copy(autoReconnect = enabled) }
    }

    fun setKeepScreenOn(enabled: Boolean) {
        _uiState.update { it.copy(keepScreenOn = enabled) }
    }

    fun setHapticsEnabled(enabled: Boolean) {
        _uiState.update { it.copy(hapticsEnabled = enabled) }
    }

    fun setSimulatorEnabled(enabled: Boolean) {
        _uiState.update { it.copy(simulatorEnabled = enabled) }
        if (!enabled) {
            stopAutoSweep()
        }
    }

    fun setForceOfflineAiFallback(enabled: Boolean) {
        _uiState.update { it.copy(simForceOfflineAiFallback = enabled) }
    }

    fun setSimFallbackNoteValue(value: Int) {
        _uiState.update { it.copy(simFallbackNoteValue = value, lastNoteValue = value) }
    }

    fun setEsp32CamUrl(url: String) {
        _uiState.update { it.copy(esp32CamUrl = url) }
    }

    fun setVoiceState(state: VoiceState) {
        _uiState.update { it.copy(voiceState = state) }
    }

    fun setMicLevelNormalized(level: Float) {
        _uiState.update { it.copy(micLevelNormalized = level.coerceIn(0f, 1f)) }
    }

    fun setScanMode(mode: ScanMode) {
        _uiState.update { it.copy(scanMode = mode) }
    }

    fun setLiveCameraMode(enabled: Boolean) {
        _uiState.update {
            it.copy(
                liveCameraMode = enabled,
                autoScanEnabled = if (enabled) it.autoScanEnabled else false
            )
        }
    }

    fun setAutoScanEnabled(enabled: Boolean) {
        _uiState.update { it.copy(autoScanEnabled = enabled && it.liveCameraMode) }
    }

    fun setPreferOfflineAudit(enabled: Boolean) {
        _uiState.update { it.copy(preferOfflineAudit = enabled) }
    }

    // ---- Native External Mic Capture (decoupled from keyboard/IME) ----

    fun startNativeMicCapture() {
        nativeAudioEngine.micSensitivityTrim = calibrationManager.current.micSensitivityTrim
        val preferredDev = deviceRouting.selectedAudioDeviceInfo()
        val lang = _uiState.value.language
        _uiState.update { it.copy(voiceState = VoiceState.Listening(lang)) }

        nativeAudioEngine.startCapture(
            scope = viewModelScope,
            preferredDevice = preferredDev,
            onLevelChanged = { level -> setMicLevelNormalized(level) },
            onCapturedWav = { wavFile ->
                viewModelScope.launch {
                    _uiState.update { it.copy(voiceState = VoiceState.Processing("Transcribing…")) }
                    try {
                        val bytes = wavFile.readBytes()
                        runCatching { wavFile.delete() }
                        val asrPackReady = packManager.isPackInstalled("asr-multilingual-int8")
                        val (transcript, _) = geminiClient.transcribeAudioWav(bytes, lang)
                        if (transcript.isBlank()) {
                            _uiState.update {
                                it.copy(voiceState = VoiceState.Error("No speech detected from selected mic."))
                            }
                            return@launch
                        }
                        val matched = OfflineVoiceCommandManager.matchCommand(transcript)
                        if (matched != null) {
                            _uiState.update { it.copy(voiceState = VoiceState.Recognized(matched, transcript)) }
                            handleVoiceCommand(matched)
                        } else {
                            _uiState.update {
                                it.copy(
                                    voiceState = VoiceState.Error(
                                        if (asrPackReady) "Heard: \"$transcript\" — sending to assistant."
                                        else "Heard: \"$transcript\" — answering…"
                                    )
                                )
                            }
                            askPathSense(transcript)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        runCatching { wavFile.delete() }
                        val notice = if (packManager.isPackInstalled("asr-multilingual-int8")) {
                            "Offline ASR pack present; cloud transcription unavailable: ${e.localizedMessage ?: "error"}"
                        } else {
                            "Offline mic saved audio, but online transcription failed & ASR pack is not installed."
                        }
                        _uiState.update { it.copy(voiceState = VoiceState.Error(notice)) }
                    }
                }
            },
            onError = { err ->
                _uiState.update { it.copy(voiceState = VoiceState.Error(err)) }
            }
        )
    }

    fun finishNativeMicCapture() {
        nativeAudioEngine.finishCapture()
    }

    fun cancelNativeMicCapture() {
        nativeAudioEngine.stopAndDiscard()
        setMicLevelNormalized(0f)
        _uiState.update { it.copy(voiceState = VoiceState.Canceled) }
    }

    // ---- Modular Offline Pack Management ----

    fun setPackBaseUrl(url: String) {
        packManager.setBaseDownloadUrl(url)
    }

    fun importLocalPack(packId: String, uri: Uri, onDone: (String) -> Unit) {
        viewModelScope.launch {
            packManager.importLocalPack(packId, uri)
                .onSuccess { status ->
                    recordLog("Pack imported", status.spec.title, AlertLogEntry.Kind.INFO)
                    onDone("Imported ${status.spec.title}")
                }
                .onFailure { err ->
                    onDone("Import failed: ${err.localizedMessage ?: "error"}")
                }
        }
    }

    fun downloadPack(packId: String, onDone: (String) -> Unit) {
        packDownloadJobs[packId]?.cancel()
        packDownloadJobs[packId] = viewModelScope.launch {
            packManager.downloadPack(packId)
                .onSuccess { status -> onDone("${status.spec.title}: ${status.message ?: status.state.name}") }
                .onFailure { err -> onDone(err.localizedMessage ?: "Download failed") }
        }
    }

    fun pausePack(packId: String) {
        packManager.pauseDownload(packId)
        packDownloadJobs.remove(packId)?.cancel()
    }

    fun verifyPack(packId: String, onDone: (String) -> Unit) {
        viewModelScope.launch {
            packManager.verifyPack(packId)
                .onSuccess { sha -> onDone("SHA-256 verified: ${sha.take(12)}…") }
                .onFailure { err -> onDone("Verify failed: ${err.localizedMessage ?: "error"}") }
        }
    }

    fun deletePack(packId: String) {
        packDownloadJobs.remove(packId)?.cancel()
        packManager.deletePack(packId)
    }

    fun clearScanCache(): Int = packManager.clearScanFrameCache()

    fun releaseLoadedModels() = packManager.releaseAllLoadedHandles()

    fun onLowMemoryOrTrim() {
        packManager.releaseAllLoadedHandles()
    }

    // ---- Calibration & Simultaneous Dual Output ----

    fun updateCalibration(transform: (CalibrationSettings) -> CalibrationSettings) {
        calibrationManager.update(transform)
    }

    fun resetCalibrationToDefault() {
        calibrationManager.resetToDefault()
        dualAudioController.refreshDeviceStatus()
    }

    fun refreshAudioRoutes() {
        dualAudioController.refreshDeviceStatus()
    }

    val hasVibratorHardware: Boolean
        get() = haptics.hasVibrator

    val hasAmplitudeControl: Boolean
        get() = haptics.hasAmplitudeControl

    fun previewVibrationTier(hazard: HazardLevel, speakAudio: Boolean = true): Boolean {
        val cal = calibrationManager.current
        val lang = _uiState.value.language
        val (config, sampleDist) = when (hazard) {
            HazardLevel.DANGER -> cal.nearVibration to cal.nearThresholdMeters.coerceAtMost(0.45)
            HazardLevel.CAUTION -> cal.mediumVibration to ((cal.nearThresholdMeters + cal.mediumThresholdMeters) / 2.0)
            HazardLevel.SAFE -> cal.farVibration to ((cal.mediumThresholdMeters + cal.farThresholdMeters) / 2.0)
            HazardLevel.UNKNOWN -> return false
        }
        val vibrated = haptics.previewPattern(config)
        if (speakAudio) {
            ttsManager.speak(
                text = TtsLocaleManager.buildObstacleMessage(sampleDist, hazard, lang),
                urgent = true,
                bypassCooldown = true,
                transliteratedText = TtsLocaleManager.buildObstacleTranslit(sampleDist, hazard, lang)
            )
        }
        return vibrated
    }

    fun testBothOutputs() {
        dualAudioController.refreshDeviceStatus()
        val lang = _uiState.value.language
        ttsManager.speak(
            text = TtsLocaleManager.buildDualTestMessage(lang),
            urgent = true,
            bypassCooldown = true,
            transliteratedText = TtsLocaleManager.buildDualTestTranslit(lang)
        )
    }

    fun handleVoiceCommand(command: VoiceCommand) {
        if (_uiState.value.hapticsEnabled) haptics.triggerVoiceTick()
        recordLog("Voice command", command.name.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }, AlertLogEntry.Kind.INFO)
        when (command) {
            VoiceCommand.TRIGGER_SOS -> setSosActive(true)
            VoiceCommand.CANCEL_SOS -> setSosActive(false)
            VoiceCommand.CHECK_DISTANCE -> speakCurrentDistance(urgent = true)
            VoiceCommand.DETECT_CURRENCY -> detectCurrencyOrScene()
            VoiceCommand.TOGGLE_TORCH -> toggleTorch()
        }
    }

    // ---- Flashlight / SOS Beacon Strobe ----

    fun toggleTorch(): Boolean {
        if (_uiState.value.sosActive && _uiState.value.sosStrobeEnabled) {
            torchHelper.stopStrobe(restoreOn = false)
            _uiState.update { it.copy(torchOn = false) }
            return true
        }
        val target = !_uiState.value.torchOn
        val ok = torchHelper.setTorch(target)
        if (ok) {
            val lang = _uiState.value.language
            _uiState.update { it.copy(torchOn = target) }
            ttsManager.speak(
                text = TtsLocaleManager.buildTorchMessage(target, lang),
                urgent = true,
                bypassCooldown = true,
                transliteratedText = TtsLocaleManager.buildTorchTranslit(target, lang)
            )
            recordLog(if (target) "Flashlight on" else "Flashlight off", "Safety light toggled", AlertLogEntry.Kind.INFO)
        }
        return ok
    }

    fun setSosStrobeEnabled(enabled: Boolean) {
        _uiState.update { it.copy(sosStrobeEnabled = enabled) }
        if (_uiState.value.sosActive) {
            if (enabled) {
                torchHelper.startSosStrobe(viewModelScope) { lit ->
                    _uiState.update { it.copy(torchOn = lit) }
                }
            } else {
                torchHelper.stopStrobe(restoreOn = false)
                _uiState.update { it.copy(torchOn = false) }
            }
        }
    }

    // ---- Fall Detection & 10-Second Auto-SOS Countdown ----

    fun setFallDetectionEnabled(enabled: Boolean) {
        _uiState.update { it.copy(fallDetectionEnabled = enabled) }
        if (enabled && fallDetector.isAvailable) {
            fallDetector.start()
        } else {
            fallDetector.stop()
            cancelFallCountdown(speak = false)
        }
    }

    fun triggerFallAlert() {
        if (!_uiState.value.fallDetectionEnabled || fallCountdownJob?.isActive == true) return
        if (_uiState.value.hapticsEnabled) haptics.triggerSosPulse()
        recordLog("Possible fall detected", "10-second safety check started", AlertLogEntry.Kind.WARNING)
        val lang = _uiState.value.language
        ttsManager.speak(
            text = TtsLocaleManager.buildFallWarningMessage(lang),
            urgent = true,
            bypassCooldown = true,
            transliteratedText = TtsLocaleManager.buildFallWarningTranslit(lang)
        )
        fallCountdownJob?.cancel()
        fallCountdownJob = viewModelScope.launch {
            for (sec in 10 downTo 1) {
                _uiState.update { it.copy(fallCountdownSeconds = sec) }
                delay(1000L)
            }
            _uiState.update { it.copy(fallCountdownSeconds = null) }
            recordLog("Fall auto-SOS", "No response within 10 seconds", AlertLogEntry.Kind.SOS)
            setSosActive(true)
        }
    }

    fun cancelFallCountdown(speak: Boolean = true) {
        val wasActive = fallCountdownJob?.isActive == true
        fallCountdownJob?.cancel()
        fallCountdownJob = null
        _uiState.update { it.copy(fallCountdownSeconds = null) }
        if (wasActive) {
            recordLog("Fall alert canceled", "User marked safe", AlertLogEntry.Kind.INFO)
            if (speak) {
                val (msg, translit) = when (_uiState.value.language) {
                    AppLanguage.HINDI -> "अच्छा है आप सुरक्षित हैं। अलर्ट बंद कर दिया।" to "Accha hai aap surakshit hain. Alert band kar diya."
                    AppLanguage.PUNJABI -> "ਚੰਗਾ ਹੈ ਤੁਸੀਂ ਸੁਰੱਖਿਅਤ ਹੋ। ਅਲਰਟ ਬੰਦ ਕਰ ਦਿੱਤਾ।" to "Changa hai tusi surakhit ho. Alert band kar ditta."
                    AppLanguage.ENGLISH -> "Glad you are safe. Alert canceled." to "Glad you are safe. Alert canceled."
                }
                ttsManager.speak(msg, urgent = true, bypassCooldown = true, transliteratedText = translit)
            }
        }
    }

    // ---- Alert History Log ----

    fun recordLog(title: String, detail: String, kind: AlertLogEntry.Kind) {
        val updated = alertLogHelper.add(title, detail, kind)
        _uiState.update { it.copy(alertLog = updated) }
    }

    fun clearAlertLog() {
        val updated = alertLogHelper.clear()
        _uiState.update { it.copy(alertLog = updated) }
    }

    // ---- Saved Quick-Dial Emergency Contacts ----

    fun addSavedContact(name: String, phone: String) {
        val updated = contactsHelper.add(name, phone)
        _uiState.update { it.copy(savedContacts = updated) }
        recordLog("Contact saved", name.trim(), AlertLogEntry.Kind.INFO)
    }

    fun removeSavedContact(phone: String) {
        val updated = contactsHelper.remove(phone)
        _uiState.update { it.copy(savedContacts = updated) }
    }

    // ---- Bluetooth SPP ----

    fun hasBluetoothPermission(): Boolean = btManager.hasBluetoothPermission()

    fun getPairedDevices(): List<BluetoothDevice> = btManager.getPairedDevices()

    fun connectBluetooth(device: BluetoothDevice) {
        stopAutoSweep()
        _uiState.update { it.copy(simulatorEnabled = false) }
        btManager.connect(device)
    }

    fun disconnectBluetooth() {
        btManager.disconnect()
    }

    // ---- Telemetry & Obstacle Alerts ----

    private fun applyTelemetryPacket(packet: TelemetryPacket, speakRoutine: Boolean) {
        val current = _uiState.value
        val cal = calibrationManager.current
        val nextDist = packet.distanceMeters ?: current.distanceMeters
        val nextAlert = packet.alertActive ?: (nextDist != null && nextDist <= cal.nearThresholdMeters)
        val nextHazard = if (nextDist != null) classifyHazard(nextDist, nextAlert, cal) else current.hazardLevel
        val nextSos = packet.sosActive ?: current.sosActive
        val sosChanged = packet.sosActive != null && packet.sosActive != current.sosActive
        val nextNote = packet.noteValue ?: current.lastNoteValue

        _uiState.update {
            it.copy(
                distanceMeters = nextDist,
                alertActive = nextAlert,
                hazardLevel = nextHazard,
                sosActive = nextSos,
                lastNoteValue = nextNote,
                lastRawPacket = packet.rawLine,
                lastPacketTimeMs = packet.timestampMs
            )
        }

        if (sosChanged) {
            if (nextSos && _uiState.value.hapticsEnabled) haptics.triggerSosPulse()
            ttsManager.speak(
                text = TtsLocaleManager.buildSosMessage(nextSos, current.language),
                urgent = true,
                transliteratedText = TtsLocaleManager.buildSosTranslit(nextSos, current.language)
            )
            return
        }

        if (nextDist != null) {
            if (nextHazard == HazardLevel.DANGER) {
                val now = System.currentTimeMillis()
                if (now - lastDangerLogMs > 5000L) {
                    lastDangerLogMs = now
                    recordLog(
                        "Close obstacle",
                        String.format(java.util.Locale.US, "Detected at %.2f m", nextDist),
                        AlertLogEntry.Kind.DANGER
                    )
                }
            }
            if (_uiState.value.hapticsEnabled) {
                haptics.triggerDistanceFeedback(nextDist, nextHazard, cal)
            }
            if (speakRoutine && nextDist <= cal.farThresholdMeters) {
                val msg = TtsLocaleManager.buildObstacleMessage(nextDist, nextHazard, current.language)
                val translit = TtsLocaleManager.buildObstacleTranslit(nextDist, nextHazard, current.language)
                val urgent = nextHazard == HazardLevel.DANGER
                val cooldown = when (nextHazard) {
                    HazardLevel.DANGER -> 1400L
                    HazardLevel.CAUTION -> 2400L
                    else -> 4200L
                }
                ttsManager.speak(msg, urgent = urgent, minIntervalMs = cooldown, transliteratedText = translit)
            }
        }
    }

    fun applySimulatedDistance(meters: Double, speakNow: Boolean = true) {
        val clamped = meters.coerceIn(0.0, 5.0)
        val alertFlag = if (clamped <= calibrationManager.current.mediumThresholdMeters) 1 else 0
        val sosFlag = if (_uiState.value.sosActive) 1 else 0
        val note = _uiState.value.simFallbackNoteValue
        val raw = String.format(
            java.util.Locale.US,
            "DIST:%.2f,ALERT:%d,SOS:%d,NOTE:%d",
            clamped, alertFlag, sosFlag, note
        )
        _uiState.update { it.copy(simDistanceMeters = clamped) }
        applyTelemetryPacket(
            TelemetryPacket(
                distanceMeters = clamped,
                alertActive = alertFlag == 1,
                sosActive = _uiState.value.sosActive,
                noteValue = note,
                rawLine = raw,
                timestampMs = System.currentTimeMillis()
            ),
            speakRoutine = speakNow
        )
    }

    fun speakCurrentDistance(urgent: Boolean = true) {
        val state = _uiState.value
        val dist = state.distanceMeters
        val msg = if (dist != null) {
            TtsLocaleManager.buildObstacleMessage(dist, state.hazardLevel, state.language)
        } else {
            TtsLocaleManager.buildObstacleMessage(0.0, HazardLevel.UNKNOWN, state.language)
        }
        val translit = if (dist != null) {
            TtsLocaleManager.buildObstacleTranslit(dist, state.hazardLevel, state.language)
        } else {
            TtsLocaleManager.buildObstacleTranslit(0.0, HazardLevel.UNKNOWN, state.language)
        }
        ttsManager.speak(msg, urgent = urgent, transliteratedText = translit)
    }

    fun toggleAutoSweep() {
        if (isSweeping) stopAutoSweep() else startAutoSweep()
    }

    private fun startAutoSweep() {
        sweepJob?.cancel()
        isSweeping = true
        sweepActiveFlow.value = true
        _uiState.update { it.copy(simulatorEnabled = true) }
        val waypoints = listOf(4.20, 2.50, 1.40, 0.85, 0.45, 0.15, 0.60, 1.80, 3.20)
        sweepJob = viewModelScope.launch {
            var index = 0
            while (isActive) {
                applySimulatedDistance(waypoints[index % waypoints.size], speakNow = true)
                index++
                delay(1800L)
            }
        }
    }

    private fun stopAutoSweep() {
        sweepJob?.cancel()
        sweepJob = null
        isSweeping = false
        sweepActiveFlow.value = false
    }

    // ---- SOS & Location ----

    fun setSosActive(active: Boolean) {
        val prev = _uiState.value
        if (active) {
            fallCountdownJob?.cancel()
            fallCountdownJob = null
        }
        _uiState.update {
            it.copy(
                sosActive = active,
                fallCountdownSeconds = if (active) null else it.fallCountdownSeconds,
                rapidSosToggleCount = if (prev.sosActive != active) it.rapidSosToggleCount + 1 else it.rapidSosToggleCount
            )
        }
        if (prev.sosActive != active) {
            recordLog(
                if (active) "SOS activated" else "SOS stopped",
                if (active) "Emergency beacon started" else "Returned to ready mode",
                if (active) AlertLogEntry.Kind.SOS else AlertLogEntry.Kind.INFO
            )
        }
        if (active && _uiState.value.hapticsEnabled) {
            haptics.triggerSosPulse()
        }
        if (active && _uiState.value.sosStrobeEnabled) {
            torchHelper.startSosStrobe(viewModelScope) { lit ->
                _uiState.update { it.copy(torchOn = lit) }
            }
        } else if (!active) {
            torchHelper.stopStrobe(restoreOn = false)
            _uiState.update { it.copy(torchOn = false) }
        }
        val lang = _uiState.value.language
        ttsManager.speak(
            text = TtsLocaleManager.buildSosMessage(active, lang),
            urgent = true,
            transliteratedText = TtsLocaleManager.buildSosTranslit(active, lang)
        )
    }

    fun toggleSos() = setSosActive(!_uiState.value.sosActive)

    fun runRapidSosBurstTest() {
        burstSosJob?.cancel()
        burstSosJob = viewModelScope.launch {
            repeat(3) {
                toggleSos()
                delay(420L)
            }
        }
    }

    fun refreshLocation() {
        locationHelper.startUpdates()
    }

    fun seedDemoCoordinateIfMissing() {
        // Explicit user-triggered demo coordinate for indoor cold-start verification.
        locationHelper.seedDemoCoordinateIfMissing(30.733315, 76.779419)
    }

    fun copyCurrentCoordinates(): Boolean {
        val loc: CachedLocation = _uiState.value.location ?: return false
        return locationHelper.copyCoordinatesToClipboard(loc)
    }

    // ---- Serial Line Buffer Stress Test ----

    fun injectSplitSerialPacket() {
        // Intentionally feed partial chunks across two calls to verify '\n' buffering.
        val note = _uiState.value.simFallbackNoteValue
        val firstChunk = "DIST:1.45,ALE"
        val secondChunk = "RT:1,SOS:${if (_uiState.value.sosActive) 1 else 0},NOTE:$note\n"
        val partialResult = simParser.feed(firstChunk)
        if (partialResult.isEmpty()) {
            val complete = simParser.feed(secondChunk)
            complete.forEach { applyTelemetryPacket(it, speakRoutine = true) }
        }
    }

    fun injectCentimeterPacket() {
        val complete = simParser.feed("DIST_CM:42,ALERT:1\n")
        complete.forEach { applyTelemetryPacket(it, speakRoutine = true) }
    }

    // ---- ESP32-CAM & Gemini Vision AI ----

    fun fetchEsp32Snapshot(url: String) {
        _uiState.update {
            it.copy(
                esp32CamUrl = url,
                aiState = AiResultState.Loading
            )
        }
        viewModelScope.launch {
            val result = esp32Client.fetchSnapshotFromUrl(url)
            result.onSuccess { bmp ->
                _previewBitmap.value = bmp
                _uiState.update {
                    it.copy(
                        previewSourceLabel = "ESP32-CAM",
                        aiState = AiResultState.Idle
                    )
                }
                ttsManager.speak("Snapshot captured.", urgent = false)
            }.onFailure { err ->
                Log.e(TAG, "ESP32-CAM capture failed", err)
                _uiState.update {
                    it.copy(
                        aiState = AiResultState.Error(
                            message = "ESP32-CAM unreachable: ${err.localizedMessage ?: "timeout"}"
                        )
                    )
                }
            }
        }
    }

    fun loadPickedPhoto(uri: Uri) {
        viewModelScope.launch {
            esp32Client.loadBitmapFromUri(appContext, uri)
                .onSuccess { bmp ->
                    _previewBitmap.value = bmp
                    _uiState.update { it.copy(previewSourceLabel = "Picked Photo") }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(aiState = AiResultState.Error("Photo load failed: ${err.localizedMessage}"))
                    }
                }
        }
    }

    fun loadDemoScene() {
        viewModelScope.launch {
            esp32Client.loadDrawableSample(appContext, R.drawable.sample_scene_demo)?.let { bmp ->
                _previewBitmap.value = bmp
                _uiState.update { it.copy(previewSourceLabel = "Demo Sample") }
            }
        }
    }

    fun triggerOfflineCurrencyFallback() {
        val state = _uiState.value
        val note = state.lastNoteValue ?: state.simFallbackNoteValue
        val msg = TtsLocaleManager.buildOfflineCurrencyFallback(note, state.language)
        val translit = TtsLocaleManager.buildOfflineCurrencyTranslit(note, state.language)
        _uiState.update {
            it.copy(
                aiState = AiResultState.Success(
                    text = msg,
                    sourceLabel = "DEMO FALLBACK",
                    isOfflineFallback = true,
                    transliteratedText = translit,
                    confidenceBadge = "DEMO",
                    detailNote = "Offline simulator demo note (not from camera)."
                )
            )
        }
        recordLog("Demo note read", msg.take(48), AlertLogEntry.Kind.INFO)
        ttsManager.speak(msg, urgent = true, bypassCooldown = true, transliteratedText = translit)
    }

    fun cancelActiveAi() {
        activeAiJob?.cancel()
        activeAiJob = null
        _uiState.update { current ->
            val prev = current.aiState
            if (prev is AiResultState.Loading) {
                current.copy(aiState = AiResultState.Idle)
            } else if (prev is AiResultState.Success && prev.isStreaming) {
                current.copy(aiState = prev.copy(isStreaming = false, sourceLabel = "${prev.sourceLabel} (Stopped)"))
            } else {
                current
            }
        }
    }

    fun cancelActiveAsk() {
        activeAskJob?.cancel()
        activeAskJob = null
        _uiState.update { current ->
            val prev = current.askState
            if (prev is AiResultState.Loading) {
                current.copy(askState = AiResultState.Idle)
            } else if (prev is AiResultState.Success && prev.isStreaming) {
                current.copy(askState = prev.copy(isStreaming = false, sourceLabel = "${prev.sourceLabel} (Stopped)"))
            } else {
                current
            }
        }
    }

    fun detectCurrencyOrScene(overrideBitmap: Bitmap? = null, quietOnError: Boolean = false) {
        val state = _uiState.value
        if (overrideBitmap == null && state.simForceOfflineAiFallback) {
            triggerOfflineCurrencyFallback()
            return
        }

        if (overrideBitmap != null) {
            _previewBitmap.value = overrideBitmap
            _uiState.update { it.copy(previewSourceLabel = "Live Camera") }
        }

        val bitmap = overrideBitmap ?: _previewBitmap.value
        if (bitmap == null) {
            _uiState.update {
                it.copy(aiState = AiResultState.Error("No camera frame loaded.", null))
            }
            return
        }

        activeAiJob?.cancel()
        _uiState.update { it.copy(aiState = AiResultState.Loading) }
        activeAiJob = viewModelScope.launch {
            // Persist frame into LRU disk cache (safe background eviction).
            runCatching { packManager.frameCache.storeFrame(bitmap) }
            packManager.refreshSummary()

            val enhancedInstalled = packManager.acquireModelHandle("note-condition-audit-fp16")
            // Stage 1: ALWAYS run real multi-stage offline inspection & physical condition audit first.
            val offlineAudit = try {
                OfflineNoteAuditPipeline.inspectBitmap(
                    bitmap = bitmap,
                    language = state.language,
                    enhancedPackInstalled = enhancedInstalled
                )
            } finally {
                if (enhancedInstalled) packManager.releaseAllLoadedHandles()
            }

            if (state.preferOfflineAudit) {
                val noteVal = if (offlineAudit.isCurrencyCandidate && offlineAudit.denominationInr > 0) {
                    offlineAudit.denominationInr
                } else null
                _uiState.update {
                    it.copy(
                        lastNoteValue = noteVal ?: it.lastNoteValue,
                        aiState = AiResultState.Success(
                            text = offlineAudit.spokenSummary,
                            sourceLabel = offlineAudit.engineLabel,
                            isOfflineFallback = true,
                            transliteratedText = offlineAudit.transliteratedSummary,
                            confidenceBadge = offlineAudit.fitnessRating.label,
                            detailNote = "Wear ${offlineAudit.wearScore}/100 • Match ${offlineAudit.confidencePct}%",
                            detailedReport = offlineAudit.formattedReport,
                            isStreaming = false
                        )
                    )
                }
                recordLog(
                    if (noteVal != null) "Offline ₹$noteVal (${offlineAudit.fitnessRating.label})" else "Offline Audit",
                    offlineAudit.spokenSummary.take(56),
                    AlertLogEntry.Kind.INFO
                )
                ttsManager.speak(
                    text = offlineAudit.spokenSummary,
                    urgent = !quietOnError,
                    bypassCooldown = !quietOnError,
                    transliteratedText = offlineAudit.transliteratedSummary
                )
                return@launch
            }

            try {
                val result = geminiClient.detectCurrencyOrScene(
                    bitmap = bitmap,
                    language = state.language,
                    scanMode = state.scanMode
                ) { chars ->
                    _uiState.update { cur ->
                        if (cur.aiState is AiResultState.Loading ||
                            (cur.aiState is AiResultState.Success && cur.aiState.isStreaming)
                        ) {
                            cur.copy(
                                aiState = AiResultState.Success(
                                    text = "Inspecting note & physical condition… ($chars chars)",
                                    sourceLabel = "GEMINI STREAM",
                                    isStreaming = true
                                )
                            )
                        } else cur
                    }
                }
                val validNote = if (result.isIndianCurrency && result.denominationInr > 0) {
                    result.denominationInr
                } else {
                    null
                }
                val combinedReport = buildString {
                    if (result.detailedReport.isNotBlank()) {
                        appendLine("=== CLOUD MULTIMODAL INSPECTION (${result.modelLabel}) ===")
                        if (result.lightingWarning.isNotBlank()) {
                            appendLine("Lighting/Focus Warning: ${result.lightingWarning}")
                        }
                        appendLine("Condition Rating: ${result.conditionRating} (Wear ${result.wearScore}/100)")
                        appendLine(
                            "Defects: tape=${result.tapeDetected}, tear=${result.tearDetected}, " +
                                "crease=${result.creaseDetected}, stain/ink=${result.stainOrInkDetected}"
                        )
                        appendLine()
                        appendLine(result.detailedReport)
                        appendLine()
                    }
                    append(offlineAudit.formattedReport)
                }.trim()

                val badgeText = if (result.isIndianCurrency && result.conditionRating != "NOT_APPLICABLE") {
                    "${result.confidence} • ${result.conditionRating}"
                } else {
                    result.confidence
                }

                _uiState.update {
                    it.copy(
                        lastNoteValue = validNote ?: it.lastNoteValue,
                        aiState = AiResultState.Success(
                            text = result.spokenSummary,
                            sourceLabel = result.modelLabel,
                            isOfflineFallback = false,
                            transliteratedText = result.transliteratedSummary,
                            confidenceBadge = badgeText,
                            detailNote = result.noteDetail.ifBlank {
                                if (validNote != null) "Verified INR ₹$validNote" else result.kind
                            },
                            detailedReport = combinedReport,
                            isStreaming = false
                        )
                    )
                }
                recordLog(
                    if (validNote != null) "Note ₹$validNote (${result.conditionRating})" else "Camera check (${result.confidence})",
                    result.spokenSummary.take(56),
                    AlertLogEntry.Kind.INFO
                )
                ttsManager.speak(
                    text = result.spokenSummary,
                    urgent = !quietOnError,
                    bypassCooldown = !quietOnError,
                    transliteratedText = result.transliteratedSummary
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "Gemini vision unavailable; using real multi-stage offline audit", e)
                val noteVal = if (offlineAudit.isCurrencyCandidate && offlineAudit.denominationInr > 0) {
                    offlineAudit.denominationInr
                } else null
                val realError = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Cloud AI unreachable"
                _uiState.update {
                    it.copy(
                        lastNoteValue = noteVal ?: it.lastNoteValue,
                        aiState = AiResultState.Success(
                            text = offlineAudit.spokenSummary,
                            sourceLabel = "OFFLINE AUDIT (FALLBACK)",
                            isOfflineFallback = true,
                            transliteratedText = offlineAudit.transliteratedSummary,
                            confidenceBadge = offlineAudit.fitnessRating.label,
                            detailNote = "Cloud unavailable ($realError) • Wear ${offlineAudit.wearScore}/100",
                            detailedReport = offlineAudit.formattedReport,
                            isStreaming = false
                        )
                    )
                }
                if (!quietOnError) {
                    ttsManager.speak(
                        text = offlineAudit.spokenSummary,
                        urgent = true,
                        bypassCooldown = true,
                        transliteratedText = offlineAudit.transliteratedSummary
                    )
                }
            }
        }
    }

    fun askPathSense(question: String) {
        val trimmed = question.trim()
        if (trimmed.isBlank()) return
        val lang = _uiState.value.language
        activeAskJob?.cancel()
        _uiState.update { it.copy(askState = AiResultState.Loading) }
        activeAskJob = viewModelScope.launch {
            try {
                val (answer, modelLabel) = geminiClient.askAssistant(trimmed, lang) { partial, label ->
                    _uiState.update {
                        it.copy(
                            askState = AiResultState.Success(
                                text = partial,
                                sourceLabel = label,
                                isOfflineFallback = false,
                                transliteratedText = partial,
                                isStreaming = true
                            )
                        )
                    }
                }
                _uiState.update {
                    it.copy(
                        askState = AiResultState.Success(
                            text = answer,
                            sourceLabel = modelLabel,
                            isOfflineFallback = false,
                            transliteratedText = answer,
                            isStreaming = false
                        )
                    )
                }
                recordLog("Ask PathSense", answer.take(56), AlertLogEntry.Kind.INFO)
                ttsManager.speak(answer, urgent = true, bypassCooldown = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "Ask PathSense failed", e)
                val err = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Unable to reach Gemini right now."
                _uiState.update { it.copy(askState = AiResultState.Error(err, null)) }
            }
        }
    }

    fun speakLastAiResult() {
        val lang = _uiState.value.language
        when (val ai = _uiState.value.aiState) {
            is AiResultState.Success -> ttsManager.speak(
                text = ai.text,
                urgent = true,
                bypassCooldown = true,
                transliteratedText = ai.transliteratedText
            )
            is AiResultState.Error -> ai.fallbackSpoken?.let {
                ttsManager.speak(
                    text = it,
                    urgent = true,
                    bypassCooldown = true,
                    transliteratedText = TtsLocaleManager.buildOfflineCurrencyTranslit(null, lang)
                )
            }
            else -> speakCurrentDistance(urgent = true)
        }
    }

    override fun onCleared() {
        stopAutoSweep()
        burstSosJob?.cancel()
        fallCountdownJob?.cancel()
        activeAiJob?.cancel()
        activeAskJob?.cancel()
        packDownloadJobs.values.forEach { it.cancel() }
        packDownloadJobs.clear()
        nativeAudioEngine.stopAndDiscard()
        deviceRouting.release()
        packManager.releaseAllLoadedHandles()
        fallDetector.stop()
        torchHelper.stopStrobe(restoreOn = false)
        locationHelper.stopUpdates()
        btManager.release()
        ttsManager.release()
        dualAudioController.release()
        super.onCleared()
    }

    companion object {
        private const val TAG = "PathSenseViewModel"
        private const val PREFS_NAME = "pathsense_prefs"
        private const val KEY_SELECTED_LANGUAGE = "selected_language"

        fun classifyHazard(
            meters: Double,
            alertFlag: Boolean,
            settings: CalibrationSettings = CalibrationSettings()
        ): HazardLevel {
            return when {
                meters <= settings.nearThresholdMeters -> HazardLevel.DANGER
                meters <= settings.mediumThresholdMeters || alertFlag -> HazardLevel.CAUTION
                meters > settings.mediumThresholdMeters -> HazardLevel.SAFE
                else -> HazardLevel.UNKNOWN
            }
        }
    }
}
