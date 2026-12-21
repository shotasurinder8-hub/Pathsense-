package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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
import com.example.pathsense.model.PathSenseUiState
import com.example.pathsense.model.VoiceState
import com.example.pathsense.safety.AlertLogEntry
import com.example.pathsense.safety.SavedContact
import com.example.pathsense.vision.configureAppCheck
import com.example.pathsense.voice.OfflineVoiceCommandManager
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: PathSenseViewModel by viewModels()
    private lateinit var voiceManager: OfflineVoiceCommandManager

    private var isListeningVoice = false
    private var suppressSliderCallback = false
    private var lastHeroBgRes = 0
    private var currentTabId = 0
    private var lastAlertLogKey = ""
    private var lastContactsKey = ""

    // Zero-permission Android Photo Picker fallback for stage demos.
    private val pickPhotoLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.loadPickedPhoto(uri)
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
                "Microphone permission needed for offline voice commands.",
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
        binding.contentScrollView.scrollTo(0, 0)
    }

    private fun setupHeaderControls() {
        binding.chipGroupLanguage.setOnCheckedStateChangeListener { _, checkedIds ->
            when (checkedIds.firstOrNull()) {
                R.id.chipLangHi -> viewModel.setLanguage(AppLanguage.HINDI)
                R.id.chipLangPa -> viewModel.setLanguage(AppLanguage.PUNJABI)
                else -> viewModel.setLanguage(AppLanguage.ENGLISH)
            }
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
            if (isListeningVoice) {
                voiceManager.stopListening()
            } else {
                requestMicAndListen()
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
        cam.btnFetchEsp32.setOnClickListener {
            val url = cam.etEsp32Url.text?.toString().orEmpty()
            viewModel.fetchEsp32Snapshot(url)
        }
        cam.btnPickPhoto.setOnClickListener {
            pickPhotoLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        cam.btnUseDemoScene.setOnClickListener {
            viewModel.loadDemoScene()
        }
        cam.btnDetectCurrencyScene.setOnClickListener {
            viewModel.detectCurrencyOrScene()
        }
        cam.btnSpeakAiResult.setOnClickListener {
            viewModel.speakLastAiResult()
        }
        cam.btnToggleCamUrl.setOnClickListener {
            val showing = cam.layoutEsp32UrlContainer.visibility == View.VISIBLE
            cam.layoutEsp32UrlContainer.visibility = if (showing) View.GONE else View.VISIBLE
        }
    }

    private fun setupSosTabControls() {
        val sos = binding.tabSos
        sos.btnSosToggle.setOnClickListener { viewModel.toggleSos() }

        sos.btnCopyCoords.setOnClickListener {
            val copied = viewModel.copyCurrentCoordinates()
            if (copied) {
                sos.btnCopyCoords.setText(R.string.btn_copied_coords)
                Toast.makeText(this, "Coordinates copied for Google Maps", Toast.LENGTH_SHORT)
                    .show()
                lifecycleScope.launch {
                    delay(1800L)
                    sos.btnCopyCoords.setText(R.string.btn_copy_coords)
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
        // Keep Screen On toggle
        if (state.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        // Global SOS Banner & Fall Countdown Banner
        binding.tvGlobalSosBanner.visibility = if (state.sosActive) View.VISIBLE else View.GONE
        val countdown = state.fallCountdownSeconds
        if (countdown != null) {
            binding.layoutFallBanner.visibility = View.VISIBLE
            binding.tvFallCountdownText.text = getString(R.string.fall_banner_title, countdown)
        } else {
            binding.layoutFallBanner.visibility = View.GONE
        }

        // Header Bluetooth Badge
        val (btBadgeText, btBadgeColor) = when (val bt = state.btState) {
            is BtConnectionState.Connected -> "Connected" to R.color.ps_green
            is BtConnectionState.Connecting -> "Pairing…" to R.color.ps_amber
            is BtConnectionState.Reconnecting -> "Reconnecting…" to R.color.ps_amber
            is BtConnectionState.Error -> "Link Error" to R.color.ps_red
            BtConnectionState.Disconnected -> getString(R.string.bt_disconnected) to R.color.ps_text_secondary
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
            HazardLevel.DANGER -> getString(R.string.status_danger)
            HazardLevel.CAUTION -> getString(R.string.status_caution)
            HazardLevel.SAFE -> getString(R.string.status_clear)
            HazardLevel.UNKNOWN -> getString(R.string.status_waiting)
        }

        if (dist != null) {
            live.tvDistanceReadout.text = TtsLocaleManager.formatDistance(dist, state.language)
            live.tvDistanceHint.text = TtsLocaleManager.buildObstacleMessage(
                dist, state.hazardLevel, state.language
            )
            // Inverse progress bar: closer obstacle = fuller urgency bar.
            val urgency = ((1.0 - (dist / 5.0)).coerceIn(0.0, 1.0) * 100).toInt()
            live.progressProximity.progress = urgency
        } else {
            live.tvDistanceReadout.text = getString(R.string.distance_placeholder)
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
                live.btnVoiceCommand.setText(R.string.voice_stop)
                live.btnVoiceCommand.backgroundTintList = ColorStateList.valueOf(redInt)
                live.btnVoiceCommand.setTextColor(whiteInt)
                live.btnVoiceCommand.iconTint = ColorStateList.valueOf(whiteInt)
                live.tvVoiceStatus.text = "Listening (${voice.language.displayLabel})… say SOS, Distance, or Note"
                live.tvVoiceStatus.setTextColor(redInt)
            }
            is VoiceState.Recognized -> {
                live.btnVoiceCommand.setText(R.string.voice_tap_to_speak)
                live.btnVoiceCommand.backgroundTintList = ColorStateList.valueOf(cyanInt)
                live.btnVoiceCommand.setTextColor(bgInt)
                live.btnVoiceCommand.iconTint = ColorStateList.valueOf(bgInt)
                live.tvVoiceStatus.text = "Heard: \"${voice.transcript}\""
                live.tvVoiceStatus.setTextColor(ContextCompat.getColor(this, R.color.ps_green))
            }
            is VoiceState.Error -> {
                live.btnVoiceCommand.setText(R.string.voice_tap_to_speak)
                live.btnVoiceCommand.backgroundTintList = ColorStateList.valueOf(cyanInt)
                live.btnVoiceCommand.setTextColor(bgInt)
                live.btnVoiceCommand.iconTint = ColorStateList.valueOf(bgInt)
                live.tvVoiceStatus.text = voice.message
                live.tvVoiceStatus.setTextColor(ContextCompat.getColor(this, R.color.ps_amber))
            }
            VoiceState.Idle -> {
                live.btnVoiceCommand.setText(R.string.voice_tap_to_speak)
                live.btnVoiceCommand.backgroundTintList = ColorStateList.valueOf(cyanInt)
                live.btnVoiceCommand.setTextColor(bgInt)
                live.btnVoiceCommand.iconTint = ColorStateList.valueOf(bgInt)
                live.tvVoiceStatus.text = "Ready • Works offline in all 3 languages"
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
            is BtConnectionState.Connected -> "Connected to ${bt.deviceName}"
            is BtConnectionState.Connecting -> "Connecting to ${bt.deviceName}…"
            is BtConnectionState.Reconnecting -> "Reconnecting to ${bt.deviceName}…"
            is BtConnectionState.Error -> bt.message
            BtConnectionState.Disconnected -> "No sensor connected. Turn on Practice Mode below to test."
        }

        // Camera Tab
        val cam = binding.tabCamera
        cam.tvPreviewSource.text = state.previewSourceLabel
        when (val ai = state.aiState) {
            AiResultState.Idle -> {
                cam.progressAi.visibility = View.GONE
                cam.tvAiSourceBadge.text = "READY"
                cam.tvAiSourceBadge.setTextColor(ContextCompat.getColor(this, R.color.ps_text_secondary))
            }
            AiResultState.Loading -> {
                cam.progressAi.visibility = View.VISIBLE
                cam.tvAiSourceBadge.text = "ANALYZING"
                cam.tvAiSourceBadge.setTextColor(ContextCompat.getColor(this, R.color.ps_cyan))
                cam.tvAiResultText.text = getString(R.string.ai_analyzing)
            }
            is AiResultState.Success -> {
                cam.progressAi.visibility = View.GONE
                cam.tvAiSourceBadge.text = ai.sourceLabel
                val color = if (ai.isOfflineFallback) R.color.ps_amber else R.color.ps_green
                cam.tvAiSourceBadge.setTextColor(ContextCompat.getColor(this, color))
                cam.tvAiResultText.text = ai.text
            }
            is AiResultState.Error -> {
                cam.progressAi.visibility = View.GONE
                cam.tvAiSourceBadge.text = "OFFLINE FALLBACK"
                cam.tvAiSourceBadge.setTextColor(ContextCompat.getColor(this, R.color.ps_red))
                cam.tvAiResultText.text = buildString {
                    append(ai.message)
                    if (!ai.fallbackSpoken.isNullOrBlank()) {
                        append("\n\nSpoken fallback: ")
                        append(ai.fallbackSpoken)
                    }
                }
            }
        }

        // SOS & GPS Tab
        val sos = binding.tabSos
        if (state.sosActive) {
            sos.cardSosPanel.setCardBackgroundColor(ContextCompat.getColor(this, R.color.ps_red_dim))
            sos.cardSosPanel.strokeColor = ContextCompat.getColor(this, R.color.ps_red)
            sos.tvSosStatusBadge.text = getString(R.string.sos_status_active)
            sos.btnSosToggle.text = getString(R.string.btn_clear_sos)
            sos.btnSosToggle.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ps_text_primary))
            sos.btnSosToggle.setTextColor(ContextCompat.getColor(this, R.color.ps_bg))
        } else {
            sos.cardSosPanel.setCardBackgroundColor(ContextCompat.getColor(this, R.color.ps_surface_elevated))
            sos.cardSosPanel.strokeColor = ContextCompat.getColor(this, R.color.ps_stroke)
            sos.tvSosStatusBadge.text = getString(R.string.sos_status_standby)
            sos.btnSosToggle.text = getString(R.string.btn_trigger_sos)
            sos.btnSosToggle.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ps_red))
            sos.btnSosToggle.setTextColor(ContextCompat.getColor(this, R.color.ps_white))
        }

        val loc = state.location
        if (loc != null) {
            val formatted = LocationCacheHelper.formatDecimal(loc)
            sos.tvGpsCoordinates.text = formatted
            sos.tvSosCoordsMirror.text = formatted
            sos.tvGpsBadge.text = getString(if (loc.isLive) R.string.gps_badge_live else R.string.gps_badge_cached)
            sos.tvGpsBadge.setTextColor(
                ContextCompat.getColor(this, if (loc.isLive) R.color.ps_green else R.color.ps_amber)
            )
            sos.tvGpsLastUpdated.text = getString(
                R.string.gps_last_updated,
                LocationCacheHelper.formatTimestamp(loc.timestampMs)
            )
        } else {
            sos.tvGpsCoordinates.text = getString(R.string.gps_no_fix)
            sos.tvSosCoordsMirror.text = "No GPS fix cached"
            sos.tvGpsBadge.text = getString(R.string.gps_badge_none)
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
        if (state.torchOn) {
            home.btnToggleTorch.setText(R.string.torch_turn_off)
            home.btnToggleTorch.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ps_amber))
            home.btnToggleTorch.setTextColor(ContextCompat.getColor(this, R.color.ps_bg))
            home.btnToggleTorch.iconTint =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ps_bg))
        } else {
            home.btnToggleTorch.setText(R.string.torch_turn_on)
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

    private fun startVoiceListening() {
        voiceManager.startListening(viewModel.uiState.value.language)
    }

    override fun onDestroy() {
        voiceManager.release()
        super.onDestroy()
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
