package com.example.pathsense.hardware

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.CameraSelector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CameraInputOption(
    val cameraId: String,
    val label: String,
    val isExternal: Boolean,
    val isBackFacing: Boolean
)

data class MicInputOption(
    val deviceId: Int,
    val label: String,
    val isExternal: Boolean,
    val type: Int
)

data class HardwareRoutingState(
    val cameras: List<CameraInputOption> = emptyList(),
    val selectedCameraId: String? = null,
    val usbVideoDevices: List<String> = emptyList(),
    val mics: List<MicInputOption> = emptyList(),
    val selectedMicId: Int? = null
)

/**
 * Native hardware routing manager for built-in AND external/connected Camera2/USB/UVC cameras
 * and built-in/wired/Bluetooth/USB microphones.
 */
class DeviceRoutingManager(context: Context) {

    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(HardwareRoutingState())
    val state: StateFlow<HardwareRoutingState> = _state.asStateFlow()

    private val cameraCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) = refreshDevices()
        override fun onCameraUnavailable(cameraId: String) = Unit
    }

    private val audioCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refreshDevices()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refreshDevices()
    }

    init {
        runCatching { cameraManager?.registerAvailabilityCallback(cameraCallback, mainHandler) }
        runCatching { audioManager?.registerAudioDeviceCallback(audioCallback, mainHandler) }
        refreshDevices()
    }

    fun refreshDevices() {
        val cameras = enumerateCameras()
        val usbVideo = enumerateUsbVideoDevices()
        val mics = enumerateMics()

        val prev = _state.value
        val nextCamId = prev.selectedCameraId?.takeIf { id -> cameras.any { it.cameraId == id } }
            ?: cameras.firstOrNull { it.isBackFacing }?.cameraId
            ?: cameras.firstOrNull()?.cameraId
        val nextMicId = prev.selectedMicId?.takeIf { id -> mics.any { it.deviceId == id } }
            ?: mics.firstOrNull { it.isExternal }?.deviceId
            ?: mics.firstOrNull()?.deviceId

        _state.value = HardwareRoutingState(
            cameras = cameras,
            selectedCameraId = nextCamId,
            usbVideoDevices = usbVideo,
            mics = mics,
            selectedMicId = nextMicId
        )
    }

    fun selectCamera(cameraId: String) {
        if (_state.value.cameras.any { it.cameraId == cameraId }) {
            _state.value = _state.value.copy(selectedCameraId = cameraId)
        }
    }

    fun selectMic(deviceId: Int) {
        if (_state.value.mics.any { it.deviceId == deviceId }) {
            _state.value = _state.value.copy(selectedMicId = deviceId)
            applyCommunicationMicRoute(deviceId)
        }
    }

    fun selectedAudioDeviceInfo(): AudioDeviceInfo? {
        val id = _state.value.selectedMicId ?: return null
        return audioManager
            ?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            ?.firstOrNull { it.id == id }
    }

    fun isExternalMicSelected(): Boolean {
        val id = _state.value.selectedMicId ?: return false
        return _state.value.mics.firstOrNull { it.deviceId == id }?.isExternal == true
    }

    /**
     * Builds an exact CameraX CameraSelector pinned to the chosen built-in or external Camera2/UVC ID.
     */
    @Suppress("UnsafeOptInUsageError")
    fun buildCameraSelector(): CameraSelector {
        val targetId = _state.value.selectedCameraId
        if (targetId != null) {
            return CameraSelector.Builder()
                .addCameraFilter { infos ->
                    infos.filter { Camera2CameraInfo.from(it).cameraId == targetId }
                        .ifEmpty { infos }
                }
                .build()
        }
        return CameraSelector.DEFAULT_BACK_CAMERA
    }

    private fun applyCommunicationMicRoute(deviceId: Int) {
        val am = audioManager ?: return
        val dev = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == deviceId } ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                dev.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                dev.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
            ) {
                runCatching { am.setCommunicationDevice(dev) }
            } else {
                runCatching { am.clearCommunicationDevice() }
            }
        }
    }

    private fun enumerateCameras(): List<CameraInputOption> {
        val cm = cameraManager ?: return emptyList()
        return runCatching {
            cm.cameraIdList.mapNotNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: return@mapNotNull null
                val (label, isExt, isBack) = when (facing) {
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> Triple("USB / External Cam ($id)", true, false)
                    CameraCharacteristics.LENS_FACING_FRONT -> Triple("Front Camera ($id)", false, false)
                    else -> Triple("Back Camera ($id)", false, true)
                }
                CameraInputOption(cameraId = id, label = label, isExternal = isExt, isBackFacing = isBack)
            }
        }.getOrDefault(emptyList())
    }

    private fun enumerateUsbVideoDevices(): List<String> {
        val um = usbManager ?: return emptyList()
        return runCatching {
            um.deviceList.values.filter { dev ->
                dev.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
                    (0 until dev.interfaceCount).any { idx ->
                        dev.getInterface(idx).interfaceClass == UsbConstants.USB_CLASS_VIDEO
                    }
            }.map { dev ->
                val name = dev.productName?.takeIf { it.isNotBlank() } ?: "UVC Camera"
                "$name (VID:${"%04X".format(dev.vendorId)} PID:${"%04X".format(dev.productId)})"
            }
        }.getOrDefault(emptyList())
    }

    private fun enumerateMics(): List<MicInputOption> {
        val am = audioManager ?: return emptyList()
        return runCatching {
            am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }
                .map { dev ->
                    val (label, ext) = when (dev.type) {
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Mic (${dev.productName})" to true
                        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset Mic" to true
                        AudioDeviceInfo.TYPE_USB_DEVICE,
                        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Mic (${dev.productName})" to true
                        else -> "Built-in Phone Mic" to false
                    }
                    MicInputOption(
                        deviceId = dev.id,
                        label = label,
                        isExternal = ext,
                        type = dev.type
                    )
                }
        }.getOrDefault(emptyList())
    }

    fun release() {
        runCatching { cameraManager?.unregisterAvailabilityCallback(cameraCallback) }
        runCatching { audioManager?.unregisterAudioDeviceCallback(audioCallback) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager?.clearCommunicationDevice() }
        }
    }
}
