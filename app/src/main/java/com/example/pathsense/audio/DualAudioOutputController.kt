package com.example.pathsense.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import com.example.pathsense.calibration.CalibrationSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Live telemetry status describing active output routes for Simultaneous Dual Output.
 */
data class DualOutputStatus(
    val headsetConnected: Boolean = false,
    val speakerAvailable: Boolean = true,
    val activeRouteLabel: String = "Dual Ready (checking outputs)"
)

/**
 * Renders a single PCM waveform (synthesized once from TTS) simultaneously to BOTH:
 *   1. Headphone / Headset / USB / Bluetooth A2DP AudioDeviceInfo
 *   2. Built-in Speaker AudioDeviceInfo
 *
 * Applies independent per-path software gain trim and millisecond delay offset,
 * guarded by Android AudioFocus + a single-flight Mutex so speech never drifts or overlaps.
 */
class DualAudioOutputController(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playbackMutex = Mutex()
    private var activePlaybackJob: Job? = null
    private var focusRequest: AudioFocusRequest? = null

    private val _status = MutableStateFlow(inspectDevices())
    val status: StateFlow<DualOutputStatus> = _status.asStateFlow()

    fun refreshDeviceStatus(): DualOutputStatus {
        val current = inspectDevices()
        _status.value = current
        return current
    }

    /**
     * Plays a WAV file synthesized by TextToSpeech simultaneously across Headphone + Speaker.
     * Cancels any in-flight utterance cleanly when [interrupt] is true.
     */
    fun playWavSimultaneous(
        wavFile: File,
        settings: CalibrationSettings,
        interrupt: Boolean,
        onComplete: (() -> Unit)? = null
    ) {
        if (interrupt) {
            activePlaybackJob?.cancel()
        }
        activePlaybackJob = scope.launch {
            playbackMutex.withLock {
                try {
                    val pcm = parseWavFile(wavFile) ?: return@withLock
                    val devices = refreshDeviceStatus()
                    val headset = findHeadsetOutputDevice()
                    val speaker = findSpeakerOutputDevice()

                    requestFocus()
                    coroutineScope {
                        val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()

                        if (headset != null && settings.headphoneGain > 0.01f) {
                            jobs.add(
                                async(Dispatchers.IO) {
                                    playSingleTrack(
                                        pcm = pcm,
                                        targetDevice = headset,
                                        gain = settings.headphoneGain,
                                        delayMs = settings.headphoneDelayMs,
                                        label = "headphone"
                                    )
                                }
                            )
                        }

                        // Always route speaker when dual output is enabled (or if no headset connected).
                        val playSpeaker = settings.dualOutputEnabled || headset == null
                        if (playSpeaker && speaker != null && settings.speakerGain > 0.01f) {
                            jobs.add(
                                async(Dispatchers.IO) {
                                    playSingleTrack(
                                        pcm = pcm,
                                        targetDevice = speaker,
                                        gain = settings.speakerGain,
                                        delayMs = settings.speakerDelayMs,
                                        label = "speaker"
                                    )
                                }
                            )
                        }

                        // Safety fallback if OEM hides explicit speaker device entry.
                        if (jobs.isEmpty()) {
                            playSingleTrack(
                                pcm = pcm,
                                targetDevice = null,
                                gain = settings.speakerGain.coerceAtLeast(settings.headphoneGain),
                                delayMs = 0,
                                label = "default"
                            )
                        } else {
                            jobs.awaitAll()
                        }
                    }

                    Log.d(TAG, "Dual playback complete (${devices.activeRouteLabel})")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.e(TAG, "Simultaneous dual playback error", e)
                } finally {
                    abandonFocus()
                    runCatching { wavFile.delete() }
                    onComplete?.invoke()
                }
            }
        }
    }

    fun stop() {
        activePlaybackJob?.cancel()
        activePlaybackJob = null
        abandonFocus()
    }

    private fun playSingleTrack(
        pcm: WavPcmData,
        targetDevice: AudioDeviceInfo?,
        gain: Float,
        delayMs: Int,
        label: String
    ) {
        val processedBytes = applyGainAndDelay(
            source = pcm.samples,
            sampleRate = pcm.sampleRate,
            channels = pcm.channels,
            gain = gain,
            delayMs = delayMs
        )
        val channelMask = if (pcm.channels == 2) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            pcm.sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(pcm.sampleRate)
            .setChannelMask(channelMask)
            .build()

        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        try {
            if (targetDevice != null) {
                val routed = track.setPreferredDevice(targetDevice)
                if (!routed) {
                    Log.w(TAG, "setPreferredDevice returned false for $label (${targetDevice.productName})")
                }
            }
            track.play()

            var offset = 0
            val chunkSize = 4096
            while (offset < processedBytes.size) {
                val toWrite = min(chunkSize, processedBytes.size - offset)
                val written = track.write(processedBytes, offset, toWrite)
                if (written <= 0) break
                offset += written
            }
            track.stop()
        } finally {
            runCatching { track.release() }
        }
    }

    private fun inspectDevices(): DualOutputStatus {
        val headset = findHeadsetOutputDevice()
        val speaker = findSpeakerOutputDevice()
        val label = when {
            headset != null && speaker != null ->
                "Dual Output: ${headset.productName.ifBlank { "Headset" }} + Speaker"
            headset != null -> "Headset Only (${headset.productName.ifBlank { "Headset" }})"
            speaker != null -> "Speaker Only (connect headset for dual)"
            else -> "Default Audio Route"
        }
        return DualOutputStatus(
            headsetConnected = headset != null,
            speakerAvailable = speaker != null,
            activeRouteLabel = label
        )
    }

    private fun findHeadsetOutputDevice(): AudioDeviceInfo? {
        val outputs = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
        return outputs.firstOrNull { device ->
            when (device.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET -> true
                else -> false
            }
        }
    }

    private fun findSpeakerOutputDevice(): AudioDeviceInfo? {
        val outputs = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
        return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private fun requestFocus() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setWillPauseWhenDucked(false)
                .build()
                .also { focusRequest = it }
            manager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            manager.requestAudioFocus(
                null,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }
    }

    private fun abandonFocus() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { manager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(null)
        }
    }

    fun release() {
        stop()
        scope.cancel()
    }

    data class WavPcmData(
        val sampleRate: Int,
        val channels: Int,
        val samples: ShortArray
    )

    companion object {
        private const val TAG = "DualAudioOutput"

        /**
         * Parses standard RIFF/WAVE 16-bit PCM file produced by TextToSpeech.synthesizeToFile().
         */
        fun parseWavFile(file: File): WavPcmData? {
            if (!file.exists() || file.length() < 44L) return null
            val bytes = file.readBytes()
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

            if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") return null
            if (String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null

            var offset = 12
            var sampleRate = 22050
            var channels = 1
            var dataStart = -1
            var dataSize = 0

            while (offset + 8 <= bytes.size) {
                val chunkId = String(bytes, offset, 4, Charsets.US_ASCII)
                val chunkSize = bb.getInt(offset + 4)
                val bodyStart = offset + 8
                if (chunkSize < 0 || bodyStart > bytes.size) break

                when (chunkId) {
                    "fmt " -> {
                        if (bodyStart + 16 <= bytes.size) {
                            channels = bb.getShort(bodyStart + 2).toInt().coerceIn(1, 2)
                            sampleRate = bb.getInt(bodyStart + 4).coerceIn(8000, 48000)
                        }
                    }
                    "data" -> {
                        dataStart = bodyStart
                        dataSize = min(chunkSize, bytes.size - bodyStart)
                        break
                    }
                }
                offset = bodyStart + chunkSize + (chunkSize and 1)
            }

            if (dataStart < 0 || dataSize <= 0) return null
            val sampleCount = dataSize / 2
            val samples = ShortArray(sampleCount)
            bb.position(dataStart)
            for (i in 0 until sampleCount) {
                samples[i] = bb.short
            }
            return WavPcmData(sampleRate = sampleRate, channels = channels, samples = samples)
        }

        /**
         * Prepends exact silence samples for [delayMs] alignment and applies soft-clamped [gain].
         */
        fun applyGainAndDelay(
            source: ShortArray,
            sampleRate: Int,
            channels: Int,
            gain: Float,
            delayMs: Int
        ): ByteArray {
            val safeDelayMs = delayMs.coerceIn(0, 300)
            val delayFrames = (sampleRate.toLong() * safeDelayMs / 1000L).toInt()
            val delaySamples = delayFrames * channels
            val totalSamples = delaySamples + source.size
            val out = ByteArray(totalSamples * 2)
            val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

            // Silence prefix already zero-initialized in ByteArray.
            bb.position(delaySamples * 2)
            val clampedGain = gain.coerceIn(0.0f, 1.5f)
            for (sample in source) {
                val scaled = (sample * clampedGain).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                bb.putShort(scaled.toShort())
            }
            return out
        }
    }
}
