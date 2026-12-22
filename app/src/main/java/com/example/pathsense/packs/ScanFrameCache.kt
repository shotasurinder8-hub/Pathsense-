package com.example.pathsense.packs

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream

/**
 * Memory-safe LRU disk cache for temporary scan frames captured from built-in/external cameras.
 * Prevents heavy inspection sessions from exhausting phone storage.
 */
class ScanFrameCache(
    context: Context,
    private val maxBytes: Long = DEFAULT_MAX_BYTES
) {
    private val cacheDir = File(context.applicationContext.cacheDir, "scan_frames").apply {
        if (!exists()) mkdirs()
    }

    @Synchronized
    fun storeFrame(bitmap: Bitmap, tag: String = "scan"): File? {
        return runCatching {
            val file = File(cacheDir, "${tag}_${System.currentTimeMillis()}.jpg")
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            evictIfNeeded()
            file
        }.getOrNull()
    }

    @Synchronized
    fun totalBytes(): Long = cacheDir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L

    @Synchronized
    fun frameCount(): Int = cacheDir.listFiles()?.count { it.isFile } ?: 0

    @Synchronized
    fun evictIfNeeded(): Int {
        val files = cacheDir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return 0
        var total = files.sumOf { it.length() }
        var removed = 0
        for (file in files) {
            if (total <= maxBytes) break
            val len = file.length()
            if (file.delete()) {
                total -= len
                removed++
            }
        }
        return removed
    }

    @Synchronized
    fun clear(): Int {
        val files = cacheDir.listFiles() ?: return 0
        var removed = 0
        for (file in files) {
            if (file.isFile && file.delete()) removed++
        }
        return removed
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 64L * 1024L * 1024L // 64 MB LRU frame budget
    }
}
