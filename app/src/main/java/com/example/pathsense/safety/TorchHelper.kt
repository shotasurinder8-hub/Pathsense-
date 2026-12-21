package com.example.pathsense.safety

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Controls the rear camera flashlight (torch) and optional SOS beacon strobe.
 * Uses CameraManager.setTorchMode() which requires zero CAMERA runtime permission on API 23+.
 */
class TorchHelper(context: Context) {

    private val cameraManager = context.applicationContext.getSystemService(CameraManager::class.java)
    private val torchCameraId: String? = findTorchCameraId()
    private var strobeJob: Job? = null

    val hasTorch: Boolean get() = torchCameraId != null

    @Volatile
    var isOn: Boolean = false
        private set

    private fun findTorchCameraId(): String? {
        val manager = cameraManager ?: return null
        return runCatching {
            manager.cameraIdList.firstOrNull { id ->
                val chars = manager.getCameraCharacteristics(id)
                val flash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                flash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull()
    }

    /** Returns true if the torch command succeeded, false if hardware flash is unavailable. */
    fun setTorch(enabled: Boolean): Boolean {
        val manager = cameraManager ?: return false
        val id = torchCameraId ?: return false
        return runCatching {
            manager.setTorchMode(id, enabled)
            isOn = enabled
            true
        }.getOrElse { err ->
            Log.w(TAG, "Unable to toggle torch: ${err.localizedMessage}")
            false
        }
    }

    fun startSosStrobe(scope: CoroutineScope, onStateChanged: (Boolean) -> Unit) {
        stopStrobe()
        if (!hasTorch) return
        strobeJob = scope.launch {
            var lit = false
            while (isActive) {
                lit = !lit
                setTorch(lit)
                onStateChanged(lit)
                delay(if (lit) 260L else 220L)
            }
        }
    }

    fun stopStrobe(restoreOn: Boolean = false) {
        strobeJob?.cancel()
        strobeJob = null
        setTorch(restoreOn)
    }

    companion object {
        private const val TAG = "TorchHelper"
    }
}
