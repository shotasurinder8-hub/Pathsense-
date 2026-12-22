package com.example.pathsense.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * App-owned native PCM audio capture engine routed explicitly to a chosen AudioDeviceInfo
 * (built-in, wired headset, Bluetooth SCO/LE, or USB mic). Never touches keyboard/IME focus.
 */
class NativeAudioCaptureEngine(context: Context) {

    private val appContext = context.applicationContext
    private var captureJob: Job? = null
    @Volatile private var audioRecord: AudioRecord? = null
    private val finishRequested = AtomicBoolean(false)
    @Volatile var micSensitivityTrim: Float = 1.0f

    @SuppressLint("MissingPermission")
    fun startCapture(
        scope: CoroutineScope,
        preferredDevice: AudioDeviceInfo?,
        onLevelChanged: (Float) -> Unit,
        onCapturedWav: (File) -> Unit,
        onError: (String) -> Unit
    ) {
        stopAndDiscard()
        finishRequested.set(false)
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (e: Exception) {
            onError("Could not initialize native mic: ${e.localizedMessage ?: "error"}")
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            onError("Native microphone hardware failed to initialize.")
            return
        }

        if (preferredDevice != null) {
            runCatching { record.setPreferredDevice(preferredDevice) }
        }

        audioRecord = record
        captureJob = scope.launch(Dispatchers.IO) {
            val pcmOut = ByteArrayOutputStream()
            val buf = ShortArray(1024)
            var silenceFrames = 0
            var heardSpeech = false
            val startMs = System.currentTimeMillis()
            try {
                record.startRecording()
                while (isActive && !finishRequested.get()) {
                    val read = record.read(buf, 0, buf.size)
                    if (read <= 0) {
                        if (finishRequested.get()) break
                        continue
                    }

                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = buf[i].toDouble() / 32768.0
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read.coerceAtLeast(1)).toFloat()
                    val level = (rms * 5.0f * micSensitivityTrim).coerceIn(0f, 1f)
                    onLevelChanged(level)

                    val bytes = ByteBuffer.allocate(read * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until read) bytes.putShort(buf[i])
                    pcmOut.write(bytes.array())

                    if (rms > 0.025f) {
                        heardSpeech = true
                        silenceFrames = 0
                    } else if (heardSpeech) {
                        silenceFrames++
                    }

                    // Auto-stop after ~1.6s trailing silence or 12s max utterance cap
                    val elapsed = System.currentTimeMillis() - startMs
                    if ((heardSpeech && silenceFrames >= 25) || elapsed >= 12_000L) {
                        break
                    }
                }
                val wavFile = File(appContext.cacheDir, "native_voice_${System.currentTimeMillis()}.wav")
                writeWavFile(wavFile, pcmOut.toByteArray(), sampleRate)
                onLevelChanged(0f)
                onCapturedWav(wavFile)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                onError("Native audio capture error: ${e.localizedMessage ?: "error"}")
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
                if (audioRecord === record) audioRecord = null
            }
        }
    }

    fun finishCapture() {
        finishRequested.set(true)
    }

    fun stopAndDiscard() {
        captureJob?.cancel()
        captureJob = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

    private fun writeWavFile(file: File, pcmData: ByteArray, sampleRate: Int) {
        val totalAudioLen = pcmData.size.toLong()
        val totalDataLen = totalAudioLen + 36L
        val channels = 1
        val byteRate = (sampleRate * channels * 2).toLong()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(totalDataLen.toInt())
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate.toInt())
            putShort((channels * 2).toShort())
            putShort(16)
            put("data".toByteArray())
            putInt(totalAudioLen.toInt())
        }.array()

        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(pcmData)
        }
    }
}
