package com.example.pathsense.bluetooth

import com.example.pathsense.model.TelemetryPacket
import java.util.Locale

/**
 * Line-buffered serial packet parser for HC-05 / Arduino Uno R3 telemetry.
 * Buffers incoming byte chunks by '\n' so partial RFCOMM reads never break parsing.
 *
 * Supported formats:
 *   DIST:1.45,ALERT:1,SOS:0,NOTE:500
 *   DIST_CM:145,ALERT:0
 *   DIST:0.62
 *   SOS:1
 */
class SerialPacketParser {

    private val lineBuffer = StringBuilder(128)

    @Synchronized
    fun feed(chunk: String): List<TelemetryPacket> {
        if (chunk.isEmpty()) return emptyList()
        val parsed = mutableListOf<TelemetryPacket>()
        for (ch in chunk) {
            if (ch == '\n') {
                val completeLine = lineBuffer.toString().trim('\r', ' ', '\t')
                lineBuffer.setLength(0)
                if (completeLine.isNotEmpty()) {
                    parseLine(completeLine)?.let { parsed.add(it) }
                }
            } else if (ch != '\r') {
                // Cap runaway garbage lines to prevent unbounded memory growth.
                if (lineBuffer.length < MAX_LINE_LENGTH) {
                    lineBuffer.append(ch)
                }
            }
        }
        return parsed
    }

    @Synchronized
    fun resetBuffer() {
        lineBuffer.setLength(0)
    }

    fun parseLine(line: String): TelemetryPacket? {
        val cleaned = line.trim()
        if (cleaned.isEmpty()) return null

        var distanceMeters: Double? = null
        var alertActive: Boolean? = null
        var sosActive: Boolean? = null
        var noteValue: Int? = null
        var matchedAny = false

        val tokens = cleaned.split(',', ';')
        for (token in tokens) {
            val parts = token.split(':', limit = 2)
            if (parts.size != 2) continue
            val key = parts[0].trim().uppercase(Locale.US)
            val value = parts[1].trim()
            when (key) {
                "DIST", "DIST_M", "DISTANCE", "DISTANCE_M" -> {
                    value.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..20.0 }?.let {
                        distanceMeters = it
                        matchedAny = true
                    }
                }
                "DIST_CM", "DISTANCE_CM", "CM" -> {
                    value.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..2000.0 }?.let {
                        distanceMeters = it / 100.0
                        matchedAny = true
                    }
                }
                "ALERT", "WARN" -> {
                    parseBoolFlag(value)?.let {
                        alertActive = it
                        matchedAny = true
                    }
                }
                "SOS", "EMERGENCY" -> {
                    parseBoolFlag(value)?.let {
                        sosActive = it
                        matchedAny = true
                    }
                }
                "NOTE", "CURRENCY", "INR" -> {
                    value.toIntOrNull()?.takeIf { it >= 0 }?.let {
                        noteValue = it
                        matchedAny = true
                    }
                }
            }
        }

        if (!matchedAny) return null
        return TelemetryPacket(
            distanceMeters = distanceMeters,
            alertActive = alertActive,
            sosActive = sosActive,
            noteValue = noteValue,
            rawLine = cleaned,
            timestampMs = System.currentTimeMillis()
        )
    }

    private fun parseBoolFlag(raw: String): Boolean? {
        return when (raw.trim().uppercase(Locale.US)) {
            "1", "TRUE", "ON", "YES" -> true
            "0", "FALSE", "OFF", "NO" -> false
            else -> null
        }
    }

    companion object {
        private const val MAX_LINE_LENGTH = 512
    }
}
