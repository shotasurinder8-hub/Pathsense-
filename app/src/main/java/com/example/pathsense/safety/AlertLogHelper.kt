package com.example.pathsense.safety

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AlertLogEntry(
    val timestampMs: Long,
    val title: String,
    val detail: String,
    val kind: Kind = Kind.INFO
) {
    enum class Kind { DANGER, WARNING, SOS, INFO }

    fun formattedTime(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMs))
}

/**
 * Lightweight SharedPreferences ring buffer storing the last 15 key PathSense events.
 */
class AlertLogHelper(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val entries = ArrayDeque<AlertLogEntry>()

    init {
        load()
    }

    fun getAll(): List<AlertLogEntry> = entries.toList()

    fun add(title: String, detail: String, kind: AlertLogEntry.Kind = AlertLogEntry.Kind.INFO): List<AlertLogEntry> {
        val entry = AlertLogEntry(
            timestampMs = System.currentTimeMillis(),
            title = title,
            detail = detail,
            kind = kind
        )
        entries.addFirst(entry)
        while (entries.size > MAX_ENTRIES) {
            entries.removeLast()
        }
        save()
        return getAll()
    }

    fun clear(): List<AlertLogEntry> {
        entries.clear()
        prefs.edit().remove(KEY_LOG).apply()
        return emptyList()
    }

    private fun load() {
        val raw = prefs.getString(KEY_LOG, null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val kindName = obj.optString("kind", AlertLogEntry.Kind.INFO.name)
                val kind = runCatching { AlertLogEntry.Kind.valueOf(kindName) }
                    .getOrDefault(AlertLogEntry.Kind.INFO)
                entries.addLast(
                    AlertLogEntry(
                        timestampMs = obj.optLong("ts", 0L),
                        title = obj.optString("title", ""),
                        detail = obj.optString("detail", ""),
                        kind = kind
                    )
                )
            }
        }
    }

    private fun save() {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("ts", e.timestampMs)
                    .put("title", e.title)
                    .put("detail", e.detail)
                    .put("kind", e.kind.name)
            )
        }
        prefs.edit().putString(KEY_LOG, arr.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "pathsense_alert_log"
        private const val KEY_LOG = "entries_json"
        const val MAX_ENTRIES = 15
    }
}
