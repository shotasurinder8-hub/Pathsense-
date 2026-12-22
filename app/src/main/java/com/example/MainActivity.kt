package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.databinding.ActivityMainBinding
import com.example.pathsense.PathSenseViewModel
import com.example.pathsense.audio.TtsLocaleManager
import com.example.pathsense.location.LocationCacheHelper
import com.example.pathsense.model.AiResultState
import com.example.pathsense.model.AppLanguage
import com.example.pathsense.model.BtConnectionState
import com.example.pathsense.model.HazardLevel
import com.example.pathsense.model.LocalizedStrings
import com.example.pathsense.model.PathSenseUiState
import com.example.pathsense.model.ScanMode
import com.example.pathsense.model.VoiceState
import com.example.pathsense.packs.OfflinePackManager
import com.example.pathsense.packs.OfflineStorageSummary
import com.example.pathsense.packs.PackInstallState
import com.example.pathsense.safety.AlertLogEntry
import com.example.pathsense.safety.SavedContact
import com.example.pathsense.ui.VibrationTierBinder
import com.example.pathsense.vision.configureAppCheck
import com.example.pathsense.voice.OfflineVoiceCommandManager
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: PathSenseViewModel by viewModels()
    private lateinit var voiceManager: OfflineVoiceCommandManager
    private lateinit var vibNearBinder: VibrationTierBinder
    private lateinit var vibMediumBinder: VibrationTierBinder
    private lateinit var vibFarBinder: VibrationTierBinder

    private var isListeningVoice = false
    private var suppressSliderCallback = false
    private var suppressLangCallback = false
    private var lastHeroBgRes = 0
    private var currentTabId = 0
    private var lastAlertLogKey = ""
    private var lastContactsKey = ""
    private var lastPackListKey = ""
    private var lastAppliedLang: AppLanguage? = null
    private var isCopiedTemp = false
    private var detailedReportExpanded = false
    private var pendingImportPackId: String? = null
    private var usingNativeExternalMic = false

    // CameraX live real-time capture state
    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var activeCamera: Camera? = null
    private var liveTorchOn = false
    private var autoScanJob: Job? = null
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    // Zero-permission Android Photo Picker fallback for stage demos.
    private val pickPhotoLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.loadPickedPhoto(uri)
        }
    }

    // Zero-permission SAF OpenDocument importer for modular local offline model packs.
    private val importPackLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val packId = pendingImportPackId
        pendingImportPackId = null
        if (uri != null && !packId.isNullOrBlank()) {
            Toast.makeText(this, "Importing & hashing pack…", Toast.LENGTH_SHORT).show()
            viewModel.importLocalPack(packId, uri) { msg ->
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showPairedDeviceDialog()
        } else {
            Toast.makeText(
                this,
                "Bluetooth permission denied. Simulator mode remains available.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            viewModel.refreshLocation()
        } else {
            Toast.makeText(
                this,
                "Location permission denied. Using cached coordinates only.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startVoiceListening()
        } else {
            Toast.makeText(
                this,
                "Microphone permission needed for voice commands.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.setLiveCameraMode(true)
            startCameraPreview()
        } else {
            viewModel.setLiveCameraMode(false)
            Toast.makeText(
                this,
                "Camera permission denied. Photo picker mode remains available.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Configure Firebase App Check with launch intent before any UI or Firebase calls.
        configureAppCheck(this, intent)

        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()

        voiceManager = OfflineVoiceCommandManager(
            context = this,
            onStateChanged = { state ->
                isListeningVoice = state is VoiceState.Listening
                viewModel.setVoiceState(state)
            },
            onCommandMatched = { command, _ ->
                viewModel.handleVoiceCommand(command)
            },
            onMicLevelChanged = { level ->
                viewModel.setMicLevelNormalized(level)
            }
        )

        setupNavigation()
        setupHeaderControls()
        setupLiveTabControls()
        setupCameraTabControls()
        setupSosTabControls()
        setupCalibrationTabControls()
        setupSimulatorTabControls()
        observeState()

        // Try loading live GPS immediately if permission already granted.
        if (viewModel.locationHelper.hasLocationPermission()) {
            viewModel.refreshLocation()
        }
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.headerContainer.updatePadding(top = systemBars.top + dpToPx(12))
            binding.bottomNav.updatePadding(bottom = systemBars.bottom)
            insets
        }
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true
        }
        binding.bottomNav.selectedItemId = R.id.nav_live
    }

    private fun showTab(tabId: Int) {
        val tabViews = mapOf(
            R.id.nav_live to binding.tabLive.root,
            R.id.nav_camera to binding.tabCamera.root,
            R.id.nav_sos to binding.tabSos.root,
            R.id.nav_calibrate to binding.tabCalibrate.root,
            R.id.nav_simulator to binding.tabSimulator.root
        )
        val isSwitch = currentTabId != 0 && currentTabId != tabId
        currentTabId = tabId

        tabViews.forEach { (id, view) ->
            view.animate().cancel()
            if (id == tabId) {
                view.visibility = View.VISIBLE
                if (isSwitch) {
                    view.alpha = 0f
                    view.translationY = dpToPx(10).toFloat()
                    view.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(190L)
                        .start()
                } else {
                    view.alpha = 1f
                    view.translationY = 0f
                }
            } else {
                view.visibility = View.GONE
            }
        }
        if (tabId == R.id.nav_calibrate) {
            viewModel.refreshAudioRoutes()
        }
        if (tabId == R.id.nav_camera && viewModel.uiState.value.liveCameraMode) {
            ensureCameraPermissionAndStart()
        } else {
            stopCameraPreview()
        }
        binding.contentScrollView.scrollTo(0, 0)
    }

    private fun setupHeaderControls() {
        // Hydrate initial persisted language without triggering spoken feedback on launch.
        syncLanguageChip(viewModel.uiState.value.language)
        applyLocalizedStrings(viewModel.uiState.value.language)

        binding.chipGroupLanguage.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressLangCallback) return@setOnCheckedStateChangeListener
            val lang = when (checkedIds.firstOrNull()) {
                R.id.chipLangHi -> AppLanguage.HINDI
                R.id.chipLangPa -> AppLanguage.PUNJABI
                else -> AppLanguage.ENGLISH
            }
            viewModel.setLanguage(lang, speakFeedback = true)
        }
        binding.tvGlobalSosBanner.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_sos
        }
        binding.btnCancelFall.setOnClickListener {
            viewModel.cancelFallCountdown(speak = true)
            Toast.makeText(this, "Fall alert canceled", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupLiveTabControls() {
        val live = binding.tabLive
        live.btnSpeakDistance.setOnClickListener { viewModel.speakCurrentDistance(urgent = true) }

        live.btnVoiceCommand.setOnClickListener {
            hideKeyboardAndClearFocus()
            if (isListeningVoice) {
                if (usingNativeExternalMic) {
                    viewModel.finishNativeMicCapture()
                } else {
                    voiceManager.stopListening()
                }
            } else {
                requestMicAndListen()
            }
        }
        live.btnVoiceCommand.setOnLongClickListener {
            if (isListeningVoice) {
                if (usingNativeExternalMic) {
                    viewModel.cancelNativeMicCapture()
                } else {
                    voiceManager.cancelListening()
                }
                Toast.makeText(this, "Voice capture canceled", Toast.LENGTH_SHORT).show()
                true
            } else {
                false
            }
        }

        live.btnConnectBt.setOnClickListener { requestBluetoothAndConnect() }
        live.btnDisconnectBt.setOnClickListener { viewModel.disconnectBluetooth() }

        live.switchAutoReconnect.setOnCheckedChangeListener { _, checked ->
            viewModel.setAutoReconnect(checked)
        }
        live.switchKeepScreenOn.setOnCheckedChangeListener { _, checked ->
            viewModel.setKeepScreenOn(checked)
        }
        live.switchHaptics.setOnCheckedChangeListener { _, checked ->
            viewModel.setHapticsEnabled(checked)
        }
        live.switchFallDetection.setOnCheckedChangeListener { _, checked ->
            viewModel.setFallDetectionEnabled(checked)
        }
        live.switchSosStrobe.setOnCheckedChangeListener { _, checked ->
            viewModel.setSosStrobeEnabled(checked)
        }
        live.btnToggleTorch.setOnClickListener {
            val ok = viewModel.toggleTorch()
            if (!ok) {
                Toast.makeText(this, "Flashlight not available on this device", Toast.LENGTH_SHORT).show()
            }
        }
        live.btnClearAlertLog.setOnClickListener {
            viewModel.clearAlertLog()
        }
        live.btnOpenSimulatorQuick.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_simulator
        }
    }

    private fun setupCameraTabControls() {
        val cam = binding.tabCamera
        cam.btnCamModeLive.setOnClickListener {
            ensureCameraPermissionAndStart()
        }
        cam.btnCamModePhoto.setOnClickListener {
            viewModel.setLiveCameraMode(false)
            stopCameraPreview()
        }
        cam.chipGroupScanMode.setOnCheckedStateChangeListener { _, checkedIds ->
            val mode = when (checkedIds.firstOrNull()) {
                R.id.chipScanCurrency -> ScanMode.CURRENCY
                R.id.chipScanScene -> ScanMode.SCENE
                else -> ScanMode.AUTO
            }
            viewModel.setScanMode(mode)
        }
        cam.switchAutoScan.setOnCheckedChangeListener { _, checked ->
            viewModel.setAutoScanEnabled(checked)
            updateAutoScanLoop(checked)
        }
        cam.btnLiveTorch.setOnClickListener {
            val camera = activeCamera ?: return@setOnClickListener
            liveTorchOn = !liveTorchOn
            camera.cameraControl.enableTorch(liveTorchOn)
            val tint = if (liveTorchOn) R.color.ps_bg else R.color.ps_amber
            val bgTint = if (liveTorchOn) R.color.ps_amber else R.color.ps_surface_elevated
            cam.btnLiveTorch.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, tint))
            cam.btnLiveTorch.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgTint))
        }
        cam.btnFetchEsp32.setOnClickListener {
            val url = cam.etEsp32Url.text?.toString().orEmpty()
            viewModel.fetchEsp32Snapshot(url)
        }
        cam.btnPickPhoto.setOnClickListener {
            viewModel.setLiveCameraMode(false)
            stopCameraPreview()
            pickPhotoLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        cam.btnUseDemoScene.setOnClickListener {
            viewModel.setLiveCameraMode(false)
            stopCameraPreview()
            viewModel.loadDemoScene()
        }
        cam.btnDetectCurrencyScene.setOnClickListener {
            if (viewModel.uiState.value.liveCameraMode && imageCapture != null) {
                captureAndScanLiveFrame(quietOnError = false)
            } else {
                viewModel.detectCurrencyOrScene()
            }
        }
        cam.btnSpeakAiResult.setOnClickListener {
            viewModel.speakLastAiResult()
        }
        cam.btnToggleCamUrl.setOnClickListener {
            val showing = cam.layoutEsp32UrlContainer.visibility == View.VISIBLE
            cam.layoutEsp32UrlContainer.visibility = if (showing) View.GONE else View.VISIBLE
        }
        cam.btnSelectCamera.setOnClickListener {
            showCameraPickerDialog()
        }
        cam.btnSelectMic.setOnClickListener {
            showMicPickerDialog()
        }
        cam.switchOfflineAudit.setOnCheckedChangeListener { _, checked ->
            viewModel.setPreferOfflineAudit(checked)
        }
        cam.btnToggleDetailedReport.setOnClickListener {
            detailedReportExpanded = !detailedReportExpanded
            cam.tvAiDetailedReport.visibility = if (detailedReportExpanded) View.VISIBLE else View.GONE
            cam.btnToggleDetailedReport.text = if (detailedReportExpanded) "Hide Report" else "Full Report"
        }
        cam.btnCancelAi.setOnClickListener {
            viewModel.cancelActiveAi()
        }
        cam.btnCancelAsk.setOnClickListener {
            viewModel.cancelActiveAsk()
        }
        cam.btnAskSubmit.setOnClickListener {
            val question = cam.etAskQuestion.text?.toString().orEmpty().trim()
            if (question.isNotEmpty()) {
                hideKeyboardAndClearFocus()
                viewModel.askPathSense(question)
            }
        }
    }

    private fun setupSosTabControls() {
        val sos = binding.tabSos
        sos.btnSosToggle.setOnClickListener { viewModel.toggleSos() }

        sos.btnCopyCoords.setOnClickListener {
            val copied = viewModel.copyCurrentCoordinates()
            if (copied) {
                val strings = LocalizedStrings.forLanguage(viewModel.uiState.value.language)
                isCopiedTemp = true
                sos.btnCopyCoords.text = strings.btnCopied
                Toast.makeText(this, "Coordinates copied for Google Maps", Toast.LENGTH_SHORT)
                    .show()
                lifecycleScope.launch {
                    delay(1800L)
                    isCopiedTemp = false
                    sos.btnCopyCoords.text = LocalizedStrings.forLanguage(viewModel.uiState.value.language).btnCopyLocation
                }
            } else {
                Toast.makeText(this, "No coordinates available yet", Toast.LENGTH_SHORT).show()
            }
        }

        sos.btnRefreshGps.setOnClickListener {
            if (viewModel.locationHelper.hasLocationPermission()) {
                viewModel.refreshLocation()
            } else {
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }
        }

        sos.btnSeedDemoGps.setOnClickListener {
            viewModel.seedDemoCoordinateIfMissing()
        }

        sos.btnOpenDialer.setOnClickListener {
            val number = sos.etEmergencyNumber.text?.toString()?.trim().orEmpty()
                .ifEmpty { "112" }
            openDialer(number)
        }
        sos.btnAddContact.setOnClickListener {
            showAddContactDialog()
        }
    }

    private fun openDialer(number: String) {
        // ACTION_DIAL strictly opens the dialer without auto-calling or CALL_PHONE permission.
        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))
        runCatching { startActivity(dialIntent) }
            .onFailure {
                Toast.makeText(this, "No dialer app available", Toast.LENGTH_SHORT).show()
            }
    }

    private fun showAddContactDialog() {
        if (viewModel.uiState.value.savedContacts.size >= 3) {
            Toast.makeText(this, "Remove a contact first (max 3).", Toast.LENGTH_SHORT).show()
            return
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpToPx(20), dpToPx(12), dpToPx(20), dpToPx(4))
        }
        val etName = EditText(this).apply {
            hint = "Name (e.g., Mom, Campus Security)"
        }
        val etPhone = EditText(this).apply {
            hint = "Phone number"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
        }
        container.addView(etName)
        container.addView(etPhone)

        AlertDialog.Builder(this)
            .setTitle("Add Trusted Contact")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val name = etName.text?.toString()?.trim().orEmpty()
                val phone = etPhone.text?.toString()?.trim().orEmpty()
                if (name.isEmpty() || phone.isEmpty()) {
                    Toast.makeText(this, "Enter both a name and phone number.", Toast.LENGTH_SHORT).show()
                } else {
                    viewModel.addSavedContact(name, phone)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setupCalibrationTabControls() {
        val cal = binding.tabCalibrate

        cal.switchDualOutput.setOnCheckedChangeListener { _, checked ->
            if (!suppressSliderCallback) {
                viewModel.updateCalibration { it.copy(dualOutputEnabled = checked) }
            }
        }
        cal.btnTestBothOutputs.setOnClickListener {
            viewModel.testBothOutputs()
            Toast.makeText(this, "Playing synchronized dual test…", Toast.LENGTH_SHORT).show()
        }
        cal.btnRefreshRoutes.setOnClickListener {
            viewModel.refreshAudioRoutes()
        }

        cal.sliderHpGain.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !suppressSliderCallback) {
                viewModel.updateCalibration { it.copy(headphoneGain = value / 100f) }
            }
        }
        cal.sliderHpDelay.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !suppressSliderCallback) {
                viewModel.updateCalibration { it.copy(headphoneDelayMs = value.toInt()) }
            }
        }
        cal.sliderSpkGain.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !suppressSliderCallback) {
                viewModel.updateCalibration { it.copy(speakerGain = value / 100f) }
            }
        }
        cal.sliderSpkDelay.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !suppressSliderCallback) {
                viewModel.updateCalibration { it.copy(speakerDelayMs = value.toInt()) }
            }
        }
        cal.sliderNearThreshold.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !suppressSliderCallback) {
                viewModel.updateCalibration { it.copy(nearThresholdMeters = value.toDouble()) }
            }
        }
        cal.sliderMedThreshold.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !suppressSliderCallback) {
                viewModel.updateCalibration { it.copy(mediumThresholdMeters = value.toDouble()) }
            }
        }
        cal.sliderFarThreshold.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !suppressSliderCallback) {
                viewModel.updateCalibration { it.copy(farThresholdMeters = value.toDouble()) }
            }
        }

        // Customizable per-tier vibration patterns (Near / Medium / Far)
        vibNearBinder = VibrationTierBinder(
            binding = cal.vibTierNear,
            hazard = HazardLevel.DANGER,
            accentColorRes = R.color.ps_red,
            onConfigChanged = { cfg ->
                viewModel.updateCalibration { it.copy(nearVibration = cfg) }
                viewModel.previewVibrationTier(HazardLevel.DANGER, speakAudio = false)
            },
            onTestClicked = {
                viewModel.previewVibrationTier(HazardLevel.DANGER, speakAudio = true)
            }
        )
        vibMediumBinder = VibrationTierBinder(
            binding = cal.vibTierMedium,
            hazard = HazardLevel.CAUTION,
            accentColorRes = R.color.ps_amber,
            onConfigChanged = { cfg ->
                viewModel.updateCalibration { it.copy(mediumVibration = cfg) }
                viewModel.previewVibrationTier(HazardLevel.CAUTION, speakAudio = false)
            },
            onTestClicked = {
                viewModel.previewVibrationTier(HazardLevel.CAUTION, speakAudio = true)
            }
        )
        vibFarBinder = VibrationTierBinder(
            binding = cal.vibTierFar,
            hazard = HazardLevel.SAFE,
            accentColorRes = R.color.ps_green,
            onConfigChanged = { cfg ->
                viewModel.updateCalibration { it.copy(farVibration = cfg) }
                viewModel.previewVibrationTier(HazardLevel.SAFE, speakAudio = false)
            },
            onTestClicked = {
                viewModel.previewVibrationTier(HazardLevel.SAFE, speakAudio = true)
            }
        )
        val strings = LocalizedStrings.forLanguage(viewModel.uiState.value.language)
        vibNearBinder.applyStrings(strings)
        vibMediumBinder.applyStrings(strings)
        vibFarBinder.applyStrings(strings)
        cal.sliderMicTrim.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !suppressSliderCallback) {
                voiceManager.micSensitivityTrim = value
                viewModel.updateCalibration { it.copy(micSensitivityTrim = value) }
            }
        }
        cal.btnResetCalibration.setOnClickListener {
            viewModel.resetCalibrationToDefault()
            voiceManager.micSensitivityTrim = 1.0f
            Toast.makeText(this, "Calibration reset to defaults", Toast.LENGTH_SHORT).show()
        }

        // Offline Packs & Storage Manager card controls
        cal.btnToggleOfflinePacks.setOnClickListener {
            val showing = cal.layoutOfflinePacksContainer.visibility == View.VISIBLE
            cal.layoutOfflinePacksContainer.visibility = if (showing) View.GONE else View.VISIBLE
            cal.btnToggleOfflinePacks.text = if (showing) "Manage" else "Hide"
            if (!showing) {
                cal.etPackBaseUrl.setText(viewModel.packManager.getBaseDownloadUrl())
                viewModel.packManager.refreshSummary()
            }
        }
        cal.btnClearScanCache.setOnClickListener {
            val cleared = viewModel.clearScanCache()
            Toast.makeText(this, "Cleared $cleared cached scan frames", Toast.LENGTH_SHORT).show()
        }
        cal.btnReleaseModels.setOnClickListener {
            viewModel.releaseLoadedModels()
            Toast.makeText(this, "Unloaded lazy model handles from RAM", Toast.LENGTH_SHORT).show()
        }
        cal.btnSavePackBaseUrl.setOnClickListener {
            val url = cal.etPackBaseUrl.text?.toString().orEmpty().trim()
            viewModel.setPackBaseUrl(url)
            Toast.makeText(
                this,
                if (url.isBlank()) "Cleared pack server URL (use Import Pack)" else "Saved pack server URL",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun setupSimulatorTabControls() {
        val sim = binding.tabSimulator
        sim.switchSimulatorMaster.setOnCheckedChangeListener { _, checked ->
            viewModel.setSimulatorEnabled(checked)
        }
        sim.sliderSimDistance.addOnChangeListener { _, value, fromUser ->
            if (fromUser && !suppressSliderCallback) {
                viewModel.setSimulatorEnabled(true)
                viewModel.applySimulatedDistance(value.toDouble(), speakNow = true)
            }
        }
        sim.btnPresetCrit.setOnClickListener { applyPresetDistance(0.15) }
        sim.btnPresetDanger.setOnClickListener { applyPresetDistance(0.50) }
        sim.btnPresetCaution.setOnClickListener { applyPresetDistance(1.20) }
        sim.btnPresetClear.setOnClickListener { applyPresetDistance(2.50) }
        sim.btnPresetFar.setOnClickListener { applyPresetDistance(4.80) }

        sim.btnAutoSweep.setOnClickListener { viewModel.toggleAutoSweep() }
        sim.btnSimToggleSos.setOnClickListener { viewModel.toggleSos() }
        sim.btnSimBurstSos.setOnClickListener { viewModel.runRapidSosBurstTest() }

        sim.chipGroupNotes.setOnCheckedStateChangeListener { _, checkedIds ->
            val value = when (checkedIds.firstOrNull()) {
                R.id.chipNote10 -> 10
                R.id.chipNote20 -> 20
                R.id.chipNote50 -> 50
                R.id.chipNote100 -> 100
                R.id.chipNote200 -> 200
                else -> 500
            }
            viewModel.setSimFallbackNoteValue(value)
        }

        sim.switchForceOfflineAi.setOnCheckedChangeListener { _, checked ->
            viewModel.setForceOfflineAiFallback(checked)
        }
        sim.btnSimTestCurrency.setOnClickListener {
            viewModel.triggerOfflineCurrencyFallback()
            binding.bottomNav.selectedItemId = R.id.nav_camera
        }
        sim.btnInjectSplitPacket.setOnClickListener {
            viewModel.injectSplitSerialPacket()
            Toast.makeText(this, "Split packet buffered & parsed", Toast.LENGTH_SHORT).show()
        }
        sim.btnInjectCmPacket.setOnClickListener {
            viewModel.injectCentimeterPacket()
            Toast.makeText(this, "Test packet read as 0.42 m", Toast.LENGTH_SHORT).show()
        }
        sim.btnToggleDevTests.setOnClickListener {
            val showing = sim.cardDevPacketTests.visibility == View.VISIBLE
            sim.cardDevPacketTests.visibility = if (showing) View.GONE else View.VISIBLE
        }
        sim.btnSimTestFall.setOnClickListener {
            viewModel.setFallDetectionEnabled(true)
            viewModel.triggerFallAlert()
            Toast.makeText(this, "Fall check started — tap I’m Safe above to cancel", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyPresetDistance(meters: Double) {
        viewModel.setSimulatorEnabled(true)
        viewModel.applySimulatedDistance(meters, speakNow = true)
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { renderState(it) }
                }
                launch {
                    viewModel.previewBitmap.collect { bmp ->
                        if (bmp != null) {
                            binding.tabCamera.ivCamPreview.setImageBitmap(bmp)
                        }
                    }
                }
                launch {
                    viewModel.sweepActiveFlow.collect { active ->
                        binding.tabSimulator.btnAutoSweep.setText(
                            if (active) R.string.btn_stop_sweep else R.string.btn_auto_sweep
                        )
                    }
                }
            }
        }
    }

    private fun renderState(state: PathSenseUiState) {
        val strings = LocalizedStrings.forLanguage(state.language)
        if (lastAppliedLang != state.language) {
            syncLanguageChip(state.language)
            applyLocalizedStrings(state.language)
        }

        // Keep Screen On toggle
        if (state.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        // Global SOS Banner & Fall Countdown Banner
        binding.tvGlobalSosBanner.visibility = if (state.sosActive) View.VISIBLE else View.GONE
        binding.tvGlobalSosBanner.text = strings.sosActive
        val countdown = state.fallCountdownSeconds
        if (countdown != null) {
            binding.layoutFallBanner.visibility = View.VISIBLE
            binding.tvFallCountdownText.text = getString(R.string.fall_banner_title, countdown)
        } else {
            binding.layoutFallBanner.visibility = View.GONE
        }

        // Header Bluetooth Badge
        val (btBadgeText, btBadgeColor) = when (state.btState) {
            is BtConnectionState.Connected -> strings.btConnected to R.color.ps_green
            is BtConnectionState.Connecting -> strings.btPairing to R.color.ps_amber
            is BtConnectionState.Reconnecting -> strings.btReconnecting to R.color.ps_amber
            is BtConnectionState.Error -> strings.btError to R.color.ps_red
            BtConnectionState.Disconnected -> strings.btOffline to R.color.ps_text_secondary
        }
        val btColorInt = ContextCompat.getColor(this, btBadgeColor)
        binding.tvHeaderBtBadge.text = btBadgeText
        binding.tvHeaderBtBadge.setTextColor(btColorInt)
        binding.viewHeaderBtDot.backgroundTintList = ColorStateList.valueOf(btColorInt)

        // Live Tab — Distance Hero Card with gradient & animated SonarArcView
        val live = binding.tabLive
        val dist = state.distanceMeters
        val (accentColorRes, heroBgRes) = when (state.hazardLevel) {
            HazardLevel.DANGER -> R.color.ps_red to R.drawable.bg_hero_danger
            HazardLevel.CAUTION -> R.color.ps_amber to R.drawable.bg_hero_caution
            HazardLevel.SAFE -> R.color.ps_green to R.drawable.bg_hero_safe
            HazardLevel.UNKNOWN -> R.color.ps_cyan to R.drawable.bg_hero_idle
        }
        val accentColor = ContextCompat.getColor(this, accentColorRes)
        if (lastHeroBgRes != heroBgRes) {
            lastHeroBgRes = heroBgRes
            live.heroGradientContainer.setBackgroundResource(heroBgRes)
        }
        live.sonarArcView.setTelemetry(dist, state.hazardLevel)
        live.tvHazardBadge.setTextColor(accentColor)
        live.progressProximity.progressTintList = ColorStateList.valueOf(accentColor)

        live.tvHazardBadge.text = when (state.hazardLevel) {
            HazardLevel.DANGER -> strings.statusStop
            HazardLevel.CAUTION -> strings.statusCareful
            HazardLevel.SAFE -> strings.statusSafe
            HazardLevel.UNKNOWN -> strings.statusWaiting
        }

        if (dist != null) {
            live.tvDistanceReadout.text = TtsLocaleManager.formatDistance(dist, state.language)
            live.tvDistanceHint.text = TtsLocaleManager.buildObstacleMessage(
                dist, state.hazardLevel, state.language
            )
            val urgency = ((1.0 - (dist / 5.0)).coerceIn(0.0, 1.0) * 100).toInt()
            live.progressProximity.progress = urgency
        } else {
            live.tvDistanceReadout.text = getString(R.string.distance_placeholder)
            live.tvDistanceHint.text = strings.waitingHint
            live.progressProximity.progress = 0
        }
        live.tvRawPacket.text = getString(R.string.raw_packet_prefix, state.lastRawPacket)

        // Live Tab — Voice Status
        val cyanInt = ContextCompat.getColor(this, R.color.ps_cyan)
        val bgInt = ContextCompat.getColor(this, R.color.ps_bg)
        val redInt = ContextCompat.getColor(this, R.color.ps_red)
        val whiteInt = ContextCompat.getColor(this, R.color.ps_white)
        when (val voice = state.voiceState) {
            is VoiceState.Listening -> {
                isListeningVoice = true
                live.btnVoiceCommand.text = strings.voiceStop
                live.btnVoiceCommand.backgroundTintList = ColorStateList.valueOf(redInt)
                live.btnVoiceCommand.setTextColor(whiteInt)
                live.btnVoiceCommand.iconTint = ColorStateList.valueOf(whiteInt)
                val micTag = if (usingNativeExternalMic) "EXT MIC" else voice.language.displayLabel
                live.tvVoiceStatus.text = "${strings.voiceListening} ($micTag) • Hold to cancel"
                live.tvVoiceStatus.setTextColor(redInt)
            }
            is VoiceState.Processing -> {
                isListeningVoice = false
                live.btnVoiceCommand.text = strings.voiceTapToSpeak
                live.btnVoiceCommand.backgroundTintList = ColorStateList.valueOf(cyanInt)
                live.btnVoiceCommand.setTextColor(bgInt)
                live.btnVoiceCommand.iconTint = ColorStateList.valueOf(bgInt)
                live.tvVoiceStatus.text = voice.label
                live.tvVoiceStatus.setTextColor(cyanInt)
            }
            is VoiceState.Recognized -> {
                isListeningVoice = false
                live.btnVoiceCommand.text = strings.voiceTapToSpeak
                live.btnVoiceCommand.backgroundTintList = ColorStateList.valueOf(cyanInt)
                live.btnVoiceCommand.setTextColor(bgInt)
                live.btnVoiceCommand.iconTint = ColorStateList.valueOf(bgInt)
                live.tvVoiceStatus.text = "✓ \"${voice.transcript}\""
                live.tvVoiceStatus.setTextColor(ContextCompat.getColor(this, R.color.ps_green))
            }
            VoiceState.Canceled -> {
                isListeningVoice = false
                live.btnVoiceCommand.text = strings.voiceTapToSpeak
                live.btnVoiceCommand.backgroundTintList = ColorStateList.valueOf(cyanInt)
                live.btnVoiceCommand.setTextColor(bgInt)
                live.btnVoiceCommand.iconTint = ColorStateList.valueOf(bgInt)
                live.tvVoiceStatus.text = "Canceled • ${strings.voiceReady}"
                live.tvVoiceStatus.setTextColor(ContextCompat.getColor(this, R.color.ps_text_secondary))
            }
            is VoiceState.Error -> {
                isListeningVoice = false
                live.btnVoiceCommand.text = strings.voiceTapToSpeak
                live.btnVoiceCommand.backgroundTintList = ColorStateList.valueOf(cyanInt)
                live.btnVoiceCommand.setTextColor(bgInt)
                live.btnVoiceCommand.iconTint = ColorStateList.valueOf(bgInt)
                live.tvVoiceStatus.text = voice.message
                live.tvVoiceStatus.setTextColor(ContextCompat.getColor(this, R.color.ps_amber))
            }
            VoiceState.Idle -> {
                isListeningVoice = false
                live.btnVoiceCommand.text = strings.voiceTapToSpeak
                live.btnVoiceCommand.backgroundTintList = ColorStateList.valueOf(cyanInt)
                live.btnVoiceCommand.setTextColor(bgInt)
                live.btnVoiceCommand.iconTint = ColorStateList.valueOf(bgInt)
                live.tvVoiceStatus.text = strings.voiceReady
                live.tvVoiceStatus.setTextColor(ContextCompat.getColor(this, R.color.ps_text_secondary))
            }
        }

        // TTS fallback notice
        if (!state.ttsNotice.isNullOrBlank()) {
            live.tvTtsNotice.visibility = View.VISIBLE
            live.tvTtsNotice.text = state.ttsNotice
        } else {
            live.tvTtsNotice.visibility = View.GONE
        }

        // BT Card status detail
        live.tvSimActiveTag.visibility = if (state.simulatorEnabled) View.VISIBLE else View.GONE
        live.tvBtStatusDetail.text = when (val bt = state.btState) {
            is BtConnectionState.Connected -> "${strings.btConnected}: ${bt.deviceName}"
            is BtConnectionState.Connecting -> "${strings.btPairing} ${bt.deviceName}"
            is BtConnectionState.Reconnecting -> "${strings.btReconnecting} ${bt.deviceName}"
            is BtConnectionState.Error -> bt.message
            BtConnectionState.Disconnected -> strings.btDetailOffline
        }

        // Camera Tab — Live vs Photo controls + AI verification badges
        val cam = binding.tabCamera
        val liveMode = state.liveCameraMode
        cam.tvPreviewSource.text = if (liveMode) "LIVE" else state.previewSourceLabel
        cam.cameraPreviewView.visibility = if (liveMode) View.VISIBLE else View.GONE
        cam.btnLiveTorch.visibility = if (liveMode) View.VISIBLE else View.GONE
        cam.switchAutoScan.visibility = if (liveMode) View.VISIBLE else View.GONE
        cam.ivCamPreview.visibility = if (liveMode) View.GONE else View.VISIBLE
        if (cam.switchAutoScan.isChecked != state.autoScanEnabled) {
            cam.switchAutoScan.isChecked = state.autoScanEnabled
        }
        cam.btnDetectCurrencyScene.text = if (liveMode) strings.btnScanNow else strings.btnDescribe

        val elevInt = ContextCompat.getColor(this, R.color.ps_surface_elevated)
        val primaryTextInt = ContextCompat.getColor(this, R.color.ps_text_primary)
        if (liveMode) {
            cam.btnCamModeLive.backgroundTintList = ColorStateList.valueOf(cyanInt)
            cam.btnCamModeLive.setTextColor(bgInt)
            cam.btnCamModeLive.iconTint = ColorStateList.valueOf(bgInt)
            cam.btnCamModePhoto.backgroundTintList = ColorStateList.valueOf(elevInt)
            cam.btnCamModePhoto.setTextColor(primaryTextInt)
        } else {
            cam.btnCamModePhoto.backgroundTintList = ColorStateList.valueOf(cyanInt)
            cam.btnCamModePhoto.setTextColor(bgInt)
            cam.btnCamModeLive.backgroundTintList = ColorStateList.valueOf(elevInt)
            cam.btnCamModeLive.setTextColor(primaryTextInt)
            cam.btnCamModeLive.iconTint = ColorStateList.valueOf(cyanInt)
        }

        // Hardware routing button labels
        val selectedCam = state.hardwareRouting.cameras.firstOrNull { it.cameraId == state.hardwareRouting.selectedCameraId }
        cam.btnSelectCamera.text = "Cam: ${selectedCam?.label?.take(14) ?: "Back"}"
        val selectedMic = state.hardwareRouting.mics.firstOrNull { it.deviceId == state.hardwareRouting.selectedMicId }
        cam.btnSelectMic.text = "Mic: ${selectedMic?.label?.take(14) ?: "Built-in"}"
        if (cam.switchOfflineAudit.isChecked != state.preferOfflineAudit) {
            cam.switchOfflineAudit.isChecked = state.preferOfflineAudit
        }

        when (val ai = state.aiState) {
            AiResultState.Idle -> {
                cam.progressAi.visibility = View.GONE
                cam.btnCancelAi.visibility = View.GONE
                cam.tvAiConfidenceBadge.visibility = View.GONE
                cam.tvAiDetailNote.visibility = View.GONE
                cam.btnToggleDetailedReport.visibility = View.GONE
                cam.tvAiDetailedReport.visibility = View.GONE
                cam.tvAiSourceBadge.text = "READY"
                cam.tvAiSourceBadge.setTextColor(ContextCompat.getColor(this, R.color.ps_text_secondary))
                cam.tvAiResultText.text = strings.resultPlaceholder
            }
            AiResultState.Loading -> {
                cam.progressAi.visibility = View.VISIBLE
                cam.btnCancelAi.visibility = View.VISIBLE
                cam.tvAiConfidenceBadge.visibility = View.GONE
                cam.btnToggleDetailedReport.visibility = View.GONE
                cam.tvAiDetailedReport.visibility = View.GONE
                cam.tvAiSourceBadge.text = if (state.preferOfflineAudit) "OFFLINE AUDIT" else "INSPECTING"
                cam.tvAiSourceBadge.setTextColor(cyanInt)
                cam.tvAiResultText.text = strings.analyzing
            }
            is AiResultState.Success -> {
                cam.progressAi.visibility = if (ai.isStreaming) View.VISIBLE else View.GONE
                cam.btnCancelAi.visibility = if (ai.isStreaming) View.VISIBLE else View.GONE
                cam.tvAiSourceBadge.text = ai.sourceLabel
                val color = if (ai.isOfflineFallback) R.color.ps_amber else R.color.ps_green
                cam.tvAiSourceBadge.setTextColor(ContextCompat.getColor(this, color))
                cam.tvAiResultText.text = ai.text

                if (!ai.confidenceBadge.isNullOrBlank()) {
                    cam.tvAiConfidenceBadge.visibility = View.VISIBLE
                    cam.tvAiConfidenceBadge.text = ai.confidenceBadge
                    val upper = ai.confidenceBadge.uppercase(Locale.US)
                    val confColor = when {
                        "UNFIT" in upper || "LOW" in upper || "UNREADABLE" in upper -> R.color.ps_red
                        "TAPED" in upper || "DAMAGED" in upper || "MEDIUM" in upper || "DEMO" in upper || "MINOR" in upper -> R.color.ps_amber
                        else -> R.color.ps_green
                    }
                    cam.tvAiConfidenceBadge.setTextColor(ContextCompat.getColor(this, confColor))
                } else {
                    cam.tvAiConfidenceBadge.visibility = View.GONE
                }
                if (!ai.detailNote.isNullOrBlank()) {
                    cam.tvAiDetailNote.visibility = View.VISIBLE
                    cam.tvAiDetailNote.text = ai.detailNote
                } else {
                    cam.tvAiDetailNote.visibility = View.GONE
                }
                if (!ai.detailedReport.isNullOrBlank()) {
                    cam.btnToggleDetailedReport.visibility = View.VISIBLE
                    cam.btnToggleDetailedReport.text = if (detailedReportExpanded) "Hide Report" else "Full Report"
                    cam.tvAiDetailedReport.text = ai.detailedReport
                    cam.tvAiDetailedReport.visibility = if (detailedReportExpanded) View.VISIBLE else View.GONE
                } else {
                    cam.btnToggleDetailedReport.visibility = View.GONE
                    cam.tvAiDetailedReport.visibility = View.GONE
                }
            }
            is AiResultState.Error -> {
                cam.progressAi.visibility = View.GONE
                cam.btnCancelAi.visibility = View.GONE
                cam.tvAiConfidenceBadge.visibility = View.GONE
                cam.tvAiDetailNote.visibility = View.GONE
                cam.btnToggleDetailedReport.visibility = View.GONE
                cam.tvAiDetailedReport.visibility = View.GONE
                cam.tvAiSourceBadge.text = "RETRY"
                cam.tvAiSourceBadge.setTextColor(redInt)
                cam.tvAiResultText.text = ai.message
            }
        }

        // Ask PathSense (Full untruncated streaming Gemini Assistant)
        when (val ask = state.askState) {
            AiResultState.Idle -> {
                cam.progressAsk.visibility = View.GONE
                cam.btnCancelAsk.visibility = View.GONE
                cam.tvAskAnswer.visibility = View.GONE
            }
            AiResultState.Loading -> {
                cam.progressAsk.visibility = View.VISIBLE
                cam.btnCancelAsk.visibility = View.VISIBLE
                cam.tvAskAnswer.visibility = View.VISIBLE
                cam.tvAskAnswer.text = strings.analyzing
            }
            is AiResultState.Success -> {
                cam.progressAsk.visibility = if (ask.isStreaming) View.VISIBLE else View.GONE
                cam.btnCancelAsk.visibility = if (ask.isStreaming) View.VISIBLE else View.GONE
                cam.tvAskAnswer.visibility = View.VISIBLE
                cam.tvAskAnswer.text = ask.text
            }
            is AiResultState.Error -> {
                cam.progressAsk.visibility = View.GONE
                cam.btnCancelAsk.visibility = View.GONE
                cam.tvAskAnswer.visibility = View.VISIBLE
                cam.tvAskAnswer.text = ask.message
            }
        }

        // SOS & GPS Tab
        val sos = binding.tabSos
        if (state.sosActive) {
            sos.cardSosPanel.setCardBackgroundColor(ContextCompat.getColor(this, R.color.ps_red_dim))
            sos.cardSosPanel.strokeColor = redInt
            sos.tvSosStatusBadge.text = strings.sosActive
            sos.btnSosToggle.text = strings.btnClearSos
            sos.btnSosToggle.backgroundTintList = ColorStateList.valueOf(primaryTextInt)
            sos.btnSosToggle.setTextColor(bgInt)
        } else {
            sos.cardSosPanel.setCardBackgroundColor(elevInt)
            sos.cardSosPanel.strokeColor = ContextCompat.getColor(this, R.color.ps_stroke)
            sos.tvSosStatusBadge.text = strings.sosReady
            sos.btnSosToggle.text = strings.btnTriggerSos
            sos.btnSosToggle.backgroundTintList = ColorStateList.valueOf(redInt)
            sos.btnSosToggle.setTextColor(whiteInt)
        }

        val loc = state.location
        if (loc != null) {
            val formatted = LocationCacheHelper.formatDecimal(loc)
            sos.tvGpsCoordinates.text = formatted
            sos.tvSosCoordsMirror.text = formatted
            sos.tvGpsBadge.text = if (loc.isLive) strings.gpsLive else strings.gpsSaved
            sos.tvGpsBadge.setTextColor(
                ContextCompat.getColor(this, if (loc.isLive) R.color.ps_green else R.color.ps_amber)
            )
            sos.tvGpsLastUpdated.text = getString(
                R.string.gps_last_updated,
                LocationCacheHelper.formatTimestamp(loc.timestampMs)
            )
        } else {
            sos.tvGpsCoordinates.text = strings.gpsNoFix
            sos.tvSosCoordsMirror.text = strings.gpsNone
            sos.tvGpsBadge.text = strings.gpsNone
            sos.tvGpsBadge.setTextColor(ContextCompat.getColor(this, R.color.ps_amber))
            sos.tvGpsLastUpdated.text = getString(R.string.gps_last_updated, "—")
        }

        // Calibration Tab
        renderCalibration(state)

        // Simulator Tab
        val sim = binding.tabSimulator
        if (sim.switchSimulatorMaster.isChecked != state.simulatorEnabled) {
            sim.switchSimulatorMaster.isChecked = state.simulatorEnabled
        }
        sim.tvSimDistanceValue.text = String.format(Locale.US, "%.2f m", state.simDistanceMeters)
        val sliderTarget = snapToStep(state.simDistanceMeters.toFloat(), 0f, 5f, 0.05f)
        if (kotlin.math.abs(sim.sliderSimDistance.value - sliderTarget) > 0.04f) {
            suppressSliderCallback = true
            sim.sliderSimDistance.value = sliderTarget
            suppressSliderCallback = false
        }
        sim.tvSimSosCount.text = getString(R.string.sim_sos_count, state.rapidSosToggleCount)

        // Flashlight & Safety Switches on Home
        val home = binding.tabLive
        if (home.switchFallDetection.isChecked != state.fallDetectionEnabled) {
            home.switchFallDetection.isChecked = state.fallDetectionEnabled
        }
        if (home.switchSosStrobe.isChecked != state.sosStrobeEnabled) {
            home.switchSosStrobe.isChecked = state.sosStrobeEnabled
        }
        val stringsNow = LocalizedStrings.forLanguage(state.language)
        if (state.torchOn) {
            home.btnToggleTorch.text = stringsNow.torchOff
            home.btnToggleTorch.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ps_amber))
            home.btnToggleTorch.setTextColor(ContextCompat.getColor(this, R.color.ps_bg))
            home.btnToggleTorch.iconTint =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ps_bg))
        } else {
            home.btnToggleTorch.text = stringsNow.torchOn
            home.btnToggleTorch.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ps_surface_elevated))
            home.btnToggleTorch.setTextColor(ContextCompat.getColor(this, R.color.ps_text_primary))
            home.btnToggleTorch.iconTint =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ps_amber))
        }

        // Dynamic Alert Log List (rebuilt only when entries change)
        renderAlertLog(state.alertLog)

        // Dynamic Saved Contacts List (rebuilt only when list changes)
        renderSavedContacts(state.savedContacts)

        // Dynamic Offline Packs & Storage Card
        renderOfflinePacks(state.offlinePackSummary)
    }

    private fun renderOfflinePacks(summary: OfflineStorageSummary) {
        val calView = binding.tabCalibrate
        val manifestStr = OfflinePackManager.formatBytes(summary.manifestTotalBytes)
        val installedStr = OfflinePackManager.formatBytes(summary.installedBytes)
        val cacheStr = OfflinePackManager.formatBytes(summary.scanCacheBytes)
        val freeStr = OfflinePackManager.formatBytes(summary.deviceFreeBytes)
        calView.tvStorageSummary.text =
            "Installed $installedStr / $manifestStr • Cache $cacheStr (${summary.scanCacheFrames} frames) • Free $freeStr"

        val key = summary.packs.joinToString("|") {
            "${it.spec.id}:${it.state}:${it.progressPercent}:${it.installedBytes}:${it.loadedInMemory}:${it.message}"
        }
        if (key == lastPackListKey) return
        lastPackListKey = key

        val container = calView.layoutPackListContainer
        container.removeAllViews()
        val primaryText = ContextCompat.getColor(this, R.color.ps_text_primary)
        val secondaryText = ContextCompat.getColor(this, R.color.ps_text_secondary)
        val cyan = ContextCompat.getColor(this, R.color.ps_cyan)
        val amber = ContextCompat.getColor(this, R.color.ps_amber)
        val green = ContextCompat.getColor(this, R.color.ps_green)
        val red = ContextCompat.getColor(this, R.color.ps_red)
        val elev = ContextCompat.getColor(this, R.color.ps_surface_elevated)

        summary.packs.forEach { pack ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_pill_rounded)
                setPadding(dpToPx(12), dpToPx(10), dpToPx(12), dpToPx(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpToPx(8) }
            }

            val header = TextView(this).apply {
                text = "${pack.spec.title} [${pack.spec.quantization}] • ${OfflinePackManager.formatBytes(pack.spec.sizeBytes)}"
                textSize = 12f
                setTextColor(primaryText)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val desc = TextView(this).apply {
                val ramBadge = if (pack.loadedInMemory) " • IN RAM" else ""
                text = "${pack.state.name}$ramBadge — ${pack.message ?: pack.spec.description}"
                textSize = 11f
                setTextColor(
                    when (pack.state) {
                        PackInstallState.INSTALLED -> green
                        PackInstallState.DOWNLOADING, PackInstallState.VERIFYING -> cyan
                        PackInstallState.PAUSED -> amber
                        PackInstallState.CORRUPTED, PackInstallState.ERROR -> red
                        PackInstallState.NOT_INSTALLED -> secondaryText
                    }
                )
            }
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = pack.progressPercent
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(6)
                ).apply { topMargin = dpToPx(6); bottomMargin = dpToPx(6) }
            }

            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val btnImport = MaterialButton(this).apply {
                text = "Import"
                isAllCaps = false
                textSize = 11f
                minHeight = dpToPx(48)
                backgroundTintList = ColorStateList.valueOf(elev)
                setTextColor(cyan)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dpToPx(4)
                }
                setOnClickListener {
                    pendingImportPackId = pack.spec.id
                    importPackLauncher.launch(arrayOf("*/*"))
                }
            }
            val btnDlOrPause = MaterialButton(this).apply {
                val isDownloading = pack.state == PackInstallState.DOWNLOADING
                text = if (isDownloading) "Pause" else "Download"
                isAllCaps = false
                textSize = 11f
                minHeight = dpToPx(48)
                backgroundTintList = ColorStateList.valueOf(elev)
                setTextColor(if (isDownloading) amber else primaryText)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dpToPx(4)
                    marginEnd = dpToPx(4)
                }
                setOnClickListener {
                    if (isDownloading) {
                        viewModel.pausePack(pack.spec.id)
                    } else {
                        viewModel.downloadPack(pack.spec.id) { msg ->
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            val btnVerifyOrDel = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                val installed = pack.state == PackInstallState.INSTALLED
                text = if (installed) "Verify" else "Clear"
                isAllCaps = false
                textSize = 11f
                minHeight = dpToPx(48)
                setTextColor(if (installed) green else secondaryText)
                setOnClickListener {
                    if (installed) {
                        viewModel.verifyPack(pack.spec.id) { msg ->
                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        viewModel.deletePack(pack.spec.id)
                    }
                }
            }

            actions.addView(btnImport)
            actions.addView(btnDlOrPause)
            actions.addView(btnVerifyOrDel)
            card.addView(header)
            card.addView(desc)
            card.addView(bar)
            card.addView(actions)
            container.addView(card)
        }
    }

    private fun renderAlertLog(entries: List<AlertLogEntry>) {
        val key = entries.joinToString("|") { "${it.timestampMs}:${it.title}" }
        if (key == lastAlertLogKey) return
        lastAlertLogKey = key

        val live = binding.tabLive
        live.tvAlertLogEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        live.layoutAlertLogList.removeAllViews()

        entries.take(6).forEach { entry ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpToPx(8), 0, dpToPx(8))
            }
            val colorRes = when (entry.kind) {
                AlertLogEntry.Kind.SOS -> R.color.ps_red
                AlertLogEntry.Kind.DANGER -> R.color.ps_red
                AlertLogEntry.Kind.WARNING -> R.color.ps_amber
                AlertLogEntry.Kind.INFO -> R.color.ps_cyan
            }
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dpToPx(8), dpToPx(8)).apply {
                    marginEnd = dpToPx(10)
                }
                setBackgroundResource(R.drawable.bg_status_dot)
                backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, colorRes))
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTitle = TextView(this).apply {
                text = entry.title
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ps_text_primary))
            }
            val tvDetail = TextView(this).apply {
                text = entry.detail
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ps_text_muted))
            }
            textCol.addView(tvTitle)
            textCol.addView(tvDetail)

            val tvTime = TextView(this).apply {
                text = entry.formattedTime()
                textSize = 10f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ps_text_secondary))
            }
            row.addView(dot)
            row.addView(textCol)
            row.addView(tvTime)
            live.layoutAlertLogList.addView(row)
        }
    }

    private fun renderSavedContacts(contacts: List<SavedContact>) {
        val key = contacts.joinToString("|") { "${it.name}:${it.phone}" }
        if (key == lastContactsKey) return
        lastContactsKey = key

        val sos = binding.tabSos
        sos.tvContactsEmpty.visibility = if (contacts.isEmpty()) View.VISIBLE else View.GONE
        sos.layoutSavedContactsList.removeAllViews()

        contacts.forEach { contact ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpToPx(6), 0, dpToPx(6))
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(this).apply {
                text = contact.name
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ps_text_primary))
            })
            infoCol.addView(TextView(this).apply {
                text = contact.phone
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ps_text_secondary))
            })
            val btnCall = MaterialButton(this).apply {
                text = "Dial"
                isAllCaps = false
                minHeight = dpToPx(48)
                backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.ps_green_dim))
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ps_green))
                setOnClickListener { openDialer(contact.phone) }
            }
            val btnDel = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = "✕"
                minWidth = dpToPx(48)
                minHeight = dpToPx(48)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ps_text_muted))
                contentDescription = "Remove ${contact.name}"
                setOnClickListener { viewModel.removeSavedContact(contact.phone) }
            }
            row.addView(infoCol)
            row.addView(btnCall)
            row.addView(btnDel)
            sos.layoutSavedContactsList.addView(row)
        }
    }

    private fun renderCalibration(state: PathSenseUiState) {
        val calView = binding.tabCalibrate
        val cal = state.calibration
        voiceManager.micSensitivityTrim = cal.micSensitivityTrim

        suppressSliderCallback = true
        if (calView.switchDualOutput.isChecked != cal.dualOutputEnabled) {
            calView.switchDualOutput.isChecked = cal.dualOutputEnabled
        }
        calView.tvAudioRouteStatus.text = state.dualOutputStatus.activeRouteLabel
        calView.tvAudioRouteStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (state.dualOutputStatus.headsetConnected) R.color.ps_green else R.color.ps_amber
            )
        )

        val hpGainPct = snapToStep(cal.headphoneGain * 100f, 0f, 150f, 5f)
        calView.tvHpGainValue.text = String.format(Locale.US, "%d%%", hpGainPct.toInt())
        if (kotlin.math.abs(calView.sliderHpGain.value - hpGainPct) >= 1f) {
            calView.sliderHpGain.value = hpGainPct
        }

        val hpDelay = snapToStep(cal.headphoneDelayMs.toFloat(), 0f, 300f, 10f)
        calView.tvHpDelayValue.text = String.format(Locale.US, "%d ms", hpDelay.toInt())
        if (kotlin.math.abs(calView.sliderHpDelay.value - hpDelay) >= 1f) {
            calView.sliderHpDelay.value = hpDelay
        }

        val spkGainPct = snapToStep(cal.speakerGain * 100f, 0f, 150f, 5f)
        calView.tvSpkGainValue.text = String.format(Locale.US, "%d%%", spkGainPct.toInt())
        if (kotlin.math.abs(calView.sliderSpkGain.value - spkGainPct) >= 1f) {
            calView.sliderSpkGain.value = spkGainPct
        }

        val spkDelay = snapToStep(cal.speakerDelayMs.toFloat(), 0f, 300f, 10f)
        calView.tvSpkDelayValue.text = String.format(Locale.US, "%d ms", spkDelay.toInt())
        if (kotlin.math.abs(calView.sliderSpkDelay.value - spkDelay) >= 1f) {
            calView.sliderSpkDelay.value = spkDelay
        }

        val nearVal = snapToStep(cal.nearThresholdMeters.toFloat(), 0.20f, 1.50f, 0.05f)
        calView.tvNearThresholdValue.text = String.format(Locale.US, "%.2f m", nearVal)
        if (kotlin.math.abs(calView.sliderNearThreshold.value - nearVal) > 0.01f) {
            calView.sliderNearThreshold.value = nearVal
        }

        val medVal = snapToStep(cal.mediumThresholdMeters.toFloat(), 0.80f, 3.00f, 0.05f)
        calView.tvMedThresholdValue.text = String.format(Locale.US, "%.2f m", medVal)
        if (kotlin.math.abs(calView.sliderMedThreshold.value - medVal) > 0.01f) {
            calView.sliderMedThreshold.value = medVal
        }

        val farVal = snapToStep(cal.farThresholdMeters.toFloat(), 1.80f, 5.00f, 0.10f)
        calView.tvFarThresholdValue.text = String.format(Locale.US, "%.2f m", farVal)
        if (kotlin.math.abs(calView.sliderFarThreshold.value - farVal) > 0.01f) {
            calView.sliderFarThreshold.value = farVal
        }

        val micTrim = snapToStep(cal.micSensitivityTrim, 0.50f, 2.00f, 0.05f)
        calView.tvMicTrimValue.text = String.format(Locale.US, "%.2f×", micTrim)
        if (kotlin.math.abs(calView.sliderMicTrim.value - micTrim) > 0.01f) {
            calView.sliderMicTrim.value = micTrim
        }
        calView.progressMicLevel.progress = (state.micLevelNormalized * 100f).toInt().coerceIn(0, 100)

        // Customizable vibration patterns (Near / Medium / Far)
        val hasVibrator = viewModel.hasVibratorHardware
        val hasAmp = viewModel.hasAmplitudeControl
        val stringsNow = LocalizedStrings.forLanguage(state.language)
        when {
            !hasVibrator -> {
                calView.tvVibHardwareNote.visibility = View.VISIBLE
                calView.tvVibHardwareNote.text = stringsNow.vibNoHardware
            }
            !hasAmp -> {
                calView.tvVibHardwareNote.visibility = View.VISIBLE
                calView.tvVibHardwareNote.text = stringsNow.vibFixedStrengthNote
            }
            else -> calView.tvVibHardwareNote.visibility = View.GONE
        }
        vibNearBinder.render(cal.nearVibration, hasAmp)
        vibMediumBinder.render(cal.mediumVibration, hasAmp)
        vibFarBinder.render(cal.farVibration, hasAmp)

        suppressSliderCallback = false
    }

    private fun snapToStep(value: Float, minVal: Float, maxVal: Float, step: Float): Float {
        val clamped = value.coerceIn(minVal, maxVal)
        val steps = kotlin.math.round((clamped - minVal) / step)
        return (minVal + steps * step).coerceIn(minVal, maxVal)
    }

    private fun requestBluetoothAndConnect() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !viewModel.hasBluetoothPermission()
        ) {
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        showPairedDeviceDialog()
    }

    @SuppressLint("MissingPermission")
    private fun showPairedDeviceDialog() {
        val paired: List<BluetoothDevice> = viewModel.getPairedDevices()
        if (paired.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("No Paired HC-05 Found")
                .setMessage("Pair your HC-05 module in Android Bluetooth Settings first (PIN usually 1234 or 0000), or use Simulator Mode.")
                .setPositiveButton("Open Simulator") { _, _ ->
                    binding.bottomNav.selectedItemId = R.id.nav_simulator
                }
                .setNegativeButton("Close", null)
                .show()
            return
        }

        val names = paired.map { dev ->
            val n = runCatching { dev.name }.getOrNull().takeUnless { it.isNullOrBlank() } ?: "Unknown"
            "$n (${dev.address})"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Select HC-05 / Paired Device")
            .setItems(names) { _, which ->
                viewModel.connectBluetooth(paired[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun requestMicAndListen() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            startVoiceListening()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun hideKeyboardAndClearFocus() {
        val focused = currentFocus ?: binding.root
        focused.clearFocus()
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.root.windowToken, 0)
    }

    private fun startVoiceListening() {
        // Always decouple mic button from text-input focus / OS keyboard voice typing.
        hideKeyboardAndClearFocus()
        if (viewModel.deviceRouting.isExternalMicSelected()) {
            usingNativeExternalMic = true
            viewModel.startNativeMicCapture()
        } else {
            usingNativeExternalMic = false
            voiceManager.startListening(viewModel.uiState.value.language)
        }
    }

    private fun showCameraPickerDialog() {
        viewModel.deviceRouting.refreshDevices()
        val routing = viewModel.deviceRouting.state.value
        if (routing.cameras.isEmpty()) {
            val usbMsg = if (routing.usbVideoDevices.isEmpty()) {
                "No Camera2 or external USB video devices detected."
            } else {
                "Detected USB video device(s): ${routing.usbVideoDevices.joinToString(", ")}"
            }
            AlertDialog.Builder(this)
                .setTitle("Camera Routing")
                .setMessage(usbMsg)
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = routing.cameras.map { cam ->
            val mark = if (cam.cameraId == routing.selectedCameraId) "✓ " else ""
            val tag = if (cam.isExternal) " [EXTERNAL]" else ""
            "$mark${cam.label}$tag"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Select Camera Input")
            .setItems(labels) { _, which ->
                viewModel.deviceRouting.selectCamera(routing.cameras[which].cameraId)
                if (viewModel.uiState.value.liveCameraMode && currentTabId == R.id.nav_camera) {
                    startCameraPreview()
                }
                Toast.makeText(this, "Camera: ${routing.cameras[which].label}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showMicPickerDialog() {
        viewModel.deviceRouting.refreshDevices()
        val routing = viewModel.deviceRouting.state.value
        if (routing.mics.isEmpty()) {
            Toast.makeText(this, "No audio input microphones detected.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = routing.mics.map { mic ->
            val mark = if (mic.deviceId == routing.selectedMicId) "✓ " else ""
            val tag = if (mic.isExternal) " [EXTERNAL]" else ""
            "$mark${mic.label}$tag"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Select Microphone Input")
            .setItems(labels) { _, which ->
                val chosen = routing.mics[which]
                viewModel.deviceRouting.selectMic(chosen.deviceId)
                Toast.makeText(this, "Mic: ${chosen.label}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun syncLanguageChip(language: AppLanguage) {
        val targetId = when (language) {
            AppLanguage.HINDI -> R.id.chipLangHi
            AppLanguage.PUNJABI -> R.id.chipLangPa
            AppLanguage.ENGLISH -> R.id.chipLangEn
        }
        if (binding.chipGroupLanguage.checkedChipId != targetId) {
            suppressLangCallback = true
            binding.chipGroupLanguage.check(targetId)
            suppressLangCallback = false
        }
    }

    private fun applyLocalizedStrings(language: AppLanguage) {
        lastAppliedLang = language
        val s = LocalizedStrings.forLanguage(language)

        // Header & Bottom Nav
        binding.tvAppTagline.text = s.tagline
        binding.btnCancelFall.text = s.btnImSafe
        binding.bottomNav.menu.findItem(R.id.nav_live)?.title = s.navHome
        binding.bottomNav.menu.findItem(R.id.nav_camera)?.title = s.navCamera
        binding.bottomNav.menu.findItem(R.id.nav_sos)?.title = s.navSos
        binding.bottomNav.menu.findItem(R.id.nav_calibrate)?.title = s.navAudio
        binding.bottomNav.menu.findItem(R.id.nav_simulator)?.title = s.navDemo

        // Home Tab
        val home = binding.tabLive
        home.tvDistanceLabel.text = s.distanceLabel
        home.btnSpeakDistance.text = s.readAloud
        home.tvVoiceTitle.text = s.voiceTitle
        home.tvVoiceHint.text = s.voiceHint
        home.tvSettingsTitle.text = s.settingsTitle
        home.btnConnectBt.text = s.btnConnect
        home.btnDisconnectBt.text = s.btnDisconnect
        home.switchAutoReconnect.text = s.switchAutoReconnect
        home.switchKeepScreenOn.text = s.switchKeepScreenOn
        home.switchHaptics.text = s.switchHaptics
        home.switchFallDetection.text = s.switchFallDetection
        home.switchSosStrobe.text = s.switchSosStrobe
        home.btnOpenSimulatorQuick.text = s.quickDemoCta
        home.tvAlertLogTitle.text = s.alertLogTitle
        home.tvAlertLogEmpty.text = s.alertLogEmpty
        home.btnClearAlertLog.text = s.btnClear

        // Camera Tab
        val cam = binding.tabCamera
        cam.tvCameraTitle.text = s.cameraTitle
        cam.tvCameraSubtitle.text = s.cameraSubtitle
        cam.btnCamModeLive.text = s.camModeLive
        cam.btnCamModePhoto.text = s.camModePhoto
        cam.chipScanAuto.text = s.scanAuto
        cam.chipScanCurrency.text = s.scanCurrency
        cam.chipScanScene.text = s.scanScene
        cam.switchAutoScan.text = s.autoScanSwitch
        cam.btnPickPhoto.text = s.btnGallery
        cam.btnUseDemoScene.text = s.btnSample
        cam.btnToggleCamUrl.text = s.btnSensorCamToggle
        cam.btnFetchEsp32.text = s.btnFetchSensorCam
        cam.tvResultTitle.text = s.resultTitle
        cam.btnSpeakAiResult.text = s.btnRepeat
        cam.tvAskTitle.text = s.askTitle
        cam.tilAskQuestion.hint = s.askHint
        cam.btnAskSubmit.text = s.askButton

        // SOS Tab
        val sos = binding.tabSos
        sos.tvSosTitle.text = s.sosTitle
        sos.tvSosHint.text = s.sosHint
        sos.tvGpsTitle.text = s.gpsTitle
        if (!isCopiedTemp) sos.btnCopyCoords.text = s.btnCopyLocation
        sos.btnRefreshGps.text = s.btnUpdateGps
        sos.btnSeedDemoGps.text = s.btnDemoSpot
        sos.tvDialerTitle.text = s.dialerTitle
        sos.btnOpenDialer.text = s.dialerButton
        sos.tvDialerNote.text = s.dialerNote
        sos.tvContactsTitle.text = s.contactsTitle
        sos.tvContactsHint.text = s.contactsHint
        sos.tvContactsEmpty.text = s.contactsEmpty
        sos.btnAddContact.text = s.btnAddContact

        // Audio / Calibration Tab
        val cal = binding.tabCalibrate
        cal.tvAudioTitle.text = s.audioTitle
        cal.tvAudioSubtitle.text = s.audioSubtitle
        cal.switchDualOutput.text = s.audioDualSwitch
        cal.btnTestBothOutputs.text = s.btnTestSound
        cal.btnRefreshRoutes.text = s.btnCheckRoutes
        cal.tvHpSection.text = s.hpSection
        cal.tvSpkSection.text = s.spkSection
        cal.tvDistSection.text = s.distSection
        cal.tvMicSection.text = s.micSection
        cal.tvVibSectionTitle.text = s.vibSection
        cal.tvVibSubtitle.text = s.vibSubtitle
        cal.tvVibHint.text = s.vibHint
        if (::vibNearBinder.isInitialized) {
            vibNearBinder.applyStrings(s)
            vibMediumBinder.applyStrings(s)
            vibFarBinder.applyStrings(s)
        }
        cal.btnResetCalibration.text = s.btnResetDefaults

        // Demo / Simulator Tab
        val sim = binding.tabSimulator
        sim.tvDemoTitle.text = s.demoTitle
        sim.tvDemoSubtitle.text = s.demoSubtitle
        sim.switchSimulatorMaster.text = s.demoMasterSwitch
        sim.tvDemoDistSection.text = s.demoDistSection
        sim.tvDemoSosSection.text = s.demoSosSection
        sim.tvDemoNoteSection.text = s.demoNoteSection
        sim.switchForceOfflineAi.text = s.demoSkipAiSwitch
        sim.btnSimTestCurrency.text = s.demoReadNoteBtn
        sim.btnSimTestFall.text = s.demoTestFallBtn
    }

    // ---- CameraX Real-Time Live Preview & Auto-Scan ----

    private fun ensureCameraPermissionAndStart() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            viewModel.setLiveCameraMode(true)
            startCameraPreview()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCameraPreview() {
        if (currentTabId != R.id.nav_camera) return
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = runCatching { providerFuture.get() }.getOrNull() ?: return@addListener
            cameraProvider = provider
            if (currentTabId != R.id.nav_camera || !viewModel.uiState.value.liveCameraMode) {
                return@addListener
            }

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.tabCamera.cameraPreviewView.surfaceProvider)
            }
            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
            imageCapture = capture

            runCatching {
                provider.unbindAll()
                val selector = viewModel.deviceRouting.buildCameraSelector()
                activeCamera = provider.bindToLifecycle(
                    this,
                    selector,
                    preview,
                    capture
                )
                liveTorchOn = false
                updateAutoScanLoop(viewModel.uiState.value.autoScanEnabled)
            }.onFailure {
                Toast.makeText(this, "Could not start live camera.", Toast.LENGTH_SHORT).show()
                viewModel.setLiveCameraMode(false)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCameraPreview() {
        autoScanJob?.cancel()
        autoScanJob = null
        liveTorchOn = false
        activeCamera?.cameraControl?.enableTorch(false)
        activeCamera = null
        imageCapture = null
        runCatching { cameraProvider?.unbindAll() }
    }

    private fun updateAutoScanLoop(enabled: Boolean) {
        autoScanJob?.cancel()
        autoScanJob = null
        if (!enabled) return
        autoScanJob = lifecycleScope.launch {
            while (isActive) {
                delay(5000L)
                if (currentTabId == R.id.nav_camera &&
                    viewModel.uiState.value.liveCameraMode &&
                    viewModel.uiState.value.aiState !is AiResultState.Loading &&
                    imageCapture != null
                ) {
                    captureAndScanLiveFrame(quietOnError = true)
                }
            }
        }
    }

    private fun captureAndScanLiveFrame(quietOnError: Boolean) {
        val capture = imageCapture ?: return
        capture.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bitmap = runCatching { imageProxyToScaledBitmap(image) }.getOrNull()
                    image.close()
                    if (bitmap != null) {
                        runOnUiThread {
                            viewModel.detectCurrencyOrScene(
                                overrideBitmap = bitmap,
                                quietOnError = quietOnError
                            )
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    if (!quietOnError) {
                        runOnUiThread {
                            Toast.makeText(
                                this@MainActivity,
                                "Capture failed: ${exception.localizedMessage}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        )
    }

    private fun imageProxyToScaledBitmap(image: ImageProxy): Bitmap {
        val raw = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        val rotated = if (rotation != 0) {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                .also { if (it !== raw) raw.recycle() }
        } else {
            raw
        }
        val maxSide = maxOf(rotated.width, rotated.height)
        if (maxSide <= 1600) return rotated
        val scale = 1600f / maxSide
        val w = (rotated.width * scale).toInt().coerceAtLeast(1)
        val h = (rotated.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(rotated, w, h, true)
            .also { if (it !== rotated) rotated.recycle() }
    }

    override fun onPause() {
        stopCameraPreview()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (currentTabId == R.id.nav_camera && viewModel.uiState.value.liveCameraMode) {
            ensureCameraPermissionAndStart()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            viewModel.onLowMemoryOrTrim()
        }
    }

    override fun onDestroy() {
        stopCameraPreview()
        cameraExecutor.shutdown()
        voiceManager.release()
        super.onDestroy()
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
