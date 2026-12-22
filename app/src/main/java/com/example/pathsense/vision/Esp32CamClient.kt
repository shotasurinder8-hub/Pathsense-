package com.example.pathsense.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max

/**
 * Lightweight ESP32-CAM snapshot & image loader using stdlib HttpURLConnection.
 * Preserves sharp resolution (1600px) and fixes EXIF orientation so currency numerals
 * and text are never sent upside-down or sideways to Gemini Vision.
 */
class Esp32CamClient {

    suspend fun fetchSnapshotFromUrl(rawUrl: String): Result<Bitmap> = withContext(Dispatchers.IO) {
        val urlText = rawUrl.trim()
        if (!urlText.startsWith("http://", ignoreCase = true) &&
            !urlText.startsWith("https://", ignoreCase = true)
        ) {
            return@withContext Result.failure(IllegalArgumentException("Enter a valid http:// or https:// ESP32-CAM URL."))
        }

        var connection: HttpURLConnection? = null
        try {
            val url = URL(urlText)
            connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                doInput = true
                instanceFollowRedirects = true
            }
            connection.connect()
            val code = connection.responseCode
            if (code !in 200..299) {
                return@withContext Result.failure(IOException("ESP32-CAM returned HTTP $code"))
            }
            val bytes = connection.inputStream.use { it.readBytes() }
            val bitmap = decodeScaledBitmap(bytes)
                ?: return@withContext Result.failure(IOException("Invalid image bytes from ESP32-CAM."))
            Result.success(bitmap)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    fun decodeBase64Frame(base64Data: String): Bitmap? {
        return runCatching {
            val clean = base64Data.substringAfter("base64,", base64Data).trim()
            val bytes = Base64.decode(clean, Base64.DEFAULT)
            decodeScaledBitmap(bytes)
        }.getOrNull()
    }

    suspend fun loadBitmapFromUri(context: Context, uri: Uri): Result<Bitmap> =
        withContext(Dispatchers.IO) {
            runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IOException("Unable to read selected image.")
                decodeScaledBitmap(bytes) ?: throw IOException("Unsupported image format.")
            }
        }

    suspend fun loadDrawableSample(context: Context, resId: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeResource(context.resources, resId, options)
            val sample = calculateInSampleSize(options.outWidth, options.outHeight, MAX_DIMENSION_PX)
            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeResource(context.resources, resId, decodeOptions)
        }

    private fun decodeScaledBitmap(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_DIMENSION_PX)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return fixExifRotation(decoded, bytes)
    }

    private fun fixExifRotation(bitmap: Bitmap, bytes: ByteArray): Bitmap {
        val rotationDegrees = runCatching {
            val exif = ExifInterface(ByteArrayInputStream(bytes))
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)

        if (rotationDegrees == 0f) return bitmap
        return runCatching {
            val matrix = Matrix().apply { postRotate(rotationDegrees) }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                .also { if (it !== bitmap) bitmap.recycle() }
        }.getOrDefault(bitmap)
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var inSampleSize = 1
        val largest = max(width, height)
        while (largest / inSampleSize > maxDim) {
            inSampleSize *= 2
        }
        return inSampleSize
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 4_500
        private const val READ_TIMEOUT_MS = 6_000
        // Higher resolution keeps currency note numerals & micro-text razor sharp for Gemini Vision.
        private const val MAX_DIMENSION_PX = 1600
    }
}
