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
import com.example.pathsense.model.AiResultState
import com.example.pathsense.model.AppLanguage
import com.example.pathsense.model.BtConnectionState
import com.example.pathsense.model.CachedLocation
import com.example.pathsense.model.HazardLevel
import com.example.pathsense.model.PathSenseUiState
import com.example.pathsense.model.TelemetryPacket
import com.example.pathsense.model.VoiceCommand
import com.example.pathsense.model.VoiceState
import com.example.pathsense.safety.AlertLogEntry
import com.example.pathsense.safety.AlertLogHelper
import com.example.pathsense.safety.EmergencyContactsHelper
import com.example.pathsense.safety.FallDetector
import com.example.pathsense.safety.TorchHelper
import com.example.pathsense.vision.Esp32CamClient
import com.example.pathsense.vision.GeminiVisionClient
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
    private var isSweeping = false
    private var lastDangerLogMs = 0L
    val sweepActiveFlow = MutableStateFlow(false)

    init {
        // Hydrate cached location, alert log, saved contacts, and torch capability immediately.
        locationHelper.getCachedLocation()?.let { cached ->
            _uiState.update { it.copy(location = cached) }
        }
        _uiState.update {
            it.copy(
                torchAvailable = torchHelper.hasTorch,
                alertLog = alertLogHelper.getAll(),
                savedContacts = contactsHelper.load()
            )
        }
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

        // Observe live parsed serial telemetry from HC-05.
        viewModelScope.launch {
            btManager.packets.collect { packet ->
                applyTelemetryPacket(packet, speakRoutine = true)
            }
        }

        // Seed initial simulator reading so demo UI is immediately alive on launch.
        applySimulatedDistance(1.45, speakNow = false)
    }

    fun setLanguage(language: AppLanguage) {
        _uiState.update { it.copy(language = language) }
        ttsManager.setLanguage(language)
        val dist = _uiState.value.distanceMeters
        if (dist != null) {
            val hazard = classifyHazard(dist, _uiState.value.alertActive, calibrationManager.current)
            ttsManager.speak(
                TtsLocaleManager.buildObstacleMessage(dist, hazard, language),
                urgent = true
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

    fun testBothOutputs() {
        dualAudioController.refreshDeviceStatus()
        val msg = TtsLocaleManager.buildDualTestMessage(_uiState.value.language)
        ttsManager.speak(msg, urgent = true, bypassCooldown = true)
    }

    fun handleVoiceCommand(command: VoiceCommand) {
        if (_uiState.value.hapticsEnabled) haptics.triggerVoiceTick()
        recordLog("Voice command", command.name.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }, AlertLogEntry.Kind.INFO)
        when (command) {
            VoiceCommand.TRIGGER_SOS -> setSosActive(true)
            VoiceCommand.CANCEL_SOS -> setSosActive(false)
            VoiceCommand.CHECK_DISTANCE -> speakCurrentDistance(urgent = true)
            VoiceCommand.DETECT_CURRENCY -> detectCurrencyOrScene()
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
            _uiState.update { it.copy(torchOn = target) }
            ttsManager.speak(TtsLocaleManager.buildTorchMessage(target, _uiState.value.language), urgent = true, bypassCooldown = true)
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
        ttsManager.speak(
            TtsLocaleManager.buildFallWarningMessage(_uiState.value.language),
            urgent = true,
            bypassCooldown = true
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
                ttsManager.speak("Glad you are safe. Alert canceled.", urgent = true, bypassCooldown = true)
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
                TtsLocaleManager.buildSosMessage(nextSos, current.language),
                urgent = true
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
                haptics.triggerDistanceFeedback(nextDist, nextHazard)
            }
            if (speakRoutine && nextDist <= cal.farThresholdMeters) {
                val msg = TtsLocaleManager.buildObstacleMessage(nextDist, nextHazard, current.language)
                val urgent = nextHazard == HazardLevel.DANGER
                val cooldown = when (nextHazard) {
                    HazardLevel.DANGER -> 1400L
                    HazardLevel.CAUTION -> 2400L
                    else -> 4200L
                }
                ttsManager.speak(msg, urgent = urgent, minIntervalMs = cooldown)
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
        ttsManager.speak(msg, urgent = urgent)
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
        ttsManager.speak(
            TtsLocaleManager.buildSosMessage(active, _uiState.value.language),
            urgent = true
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
        _uiState.update {
            it.copy(
                aiState = AiResultState.Success(
                    text = msg,
                    sourceLabel = "OFFLINE FALLBACK",
                    isOfflineFallback = true
                )
            )
        }
        recordLog("Offline note read", msg.take(48), AlertLogEntry.Kind.INFO)
        ttsManager.speak(msg, urgent = true)
    }

    fun detectCurrencyOrScene() {
        val state = _uiState.value
        if (state.simForceOfflineAiFallback) {
            triggerOfflineCurrencyFallback()
            return
        }

        val bitmap = _previewBitmap.value
        if (bitmap == null) {
            val fallbackMsg = TtsLocaleManager.buildOfflineCurrencyFallback(
                state.lastNoteValue ?: state.simFallbackNoteValue,
                state.language
            )
            _uiState.update {
                it.copy(aiState = AiResultState.Error("No camera frame loaded.", fallbackMsg))
            }
            ttsManager.speak(fallbackMsg, urgent = true)
            return
        }

        _uiState.update { it.copy(aiState = AiResultState.Loading) }
        viewModelScope.launch {
            try {
                val (description, modelLabel) = geminiClient.detectCurrencyOrScene(
                    bitmap = bitmap,
                    language = state.language
                )
                _uiState.update {
                    it.copy(
                        aiState = AiResultState.Success(
                            text = description,
                            sourceLabel = modelLabel,
                            isOfflineFallback = false
                        )
                    )
                }
                recordLog("Camera check", description.take(56), AlertLogEntry.Kind.INFO)
                ttsManager.speak(description, urgent = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "Gemini vision detection failed; speaking offline fallback", e)
                val fallback = TtsLocaleManager.buildOfflineCurrencyFallback(
                    state.lastNoteValue ?: state.simFallbackNoteValue,
                    state.language
                )
                _uiState.update {
                    it.copy(
                        aiState = AiResultState.Error(
                            message = e.localizedMessage ?: "Cloud AI unavailable",
                            fallbackSpoken = fallback
                        )
                    )
                }
                ttsManager.speak(fallback, urgent = true)
            }
        }
    }

    fun speakLastAiResult() {
        when (val ai = _uiState.value.aiState) {
            is AiResultState.Success -> ttsManager.speak(ai.text, urgent = true)
            is AiResultState.Error -> ai.fallbackSpoken?.let { ttsManager.speak(it, urgent = true) }
            else -> speakCurrentDistance(urgent = true)
        }
    }

    override fun onCleared() {
        stopAutoSweep()
        burstSosJob?.cancel()
        fallCountdownJob?.cancel()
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
