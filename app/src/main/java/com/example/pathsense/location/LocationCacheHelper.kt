package com.example.pathsense.location

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import com.example.pathsense.model.CachedLocation
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight GPS coordinate helper backed by Android's built-in LocationManager
 * (no Play Services Location SDK or Map SDK overhead).
 *
 * Persists last-known coordinates so indoor cold-starts never show blank / 0.0.
 * Strictly clean coordinates only (no SMS sending, no share-sheet workflows).
 */
class LocationCacheHelper(
    context: Context,
    private val onLocationUpdated: (CachedLocation) -> Unit
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    private var activeListener: LocationListener? = null

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    /**
     * Loads the persisted coordinate cache if present (otherwise returns null).
     */
    fun getCachedLocation(): CachedLocation? {
        if (!prefs.contains(KEY_LAT) || !prefs.contains(KEY_LON)) return null
        val lat = prefs.getString(KEY_LAT, null)?.toDoubleOrNull() ?: return null
        val lon = prefs.getString(KEY_LON, null)?.toDoubleOrNull() ?: return null
        val ts = prefs.getLong(KEY_TS, 0L)
        if (!isValidCoordinate(lat, lon)) return null
        return CachedLocation(lat, lon, ts, isLive = false)
    }

    @SuppressLint("MissingPermission")
    fun startUpdates() {
        // Immediately emit cached coordinates so UI is populated indoors on cold-start.
        getCachedLocation()?.let(onLocationUpdated)

        if (!hasLocationPermission()) return
        val manager = locationManager ?: return

        // Try Android's built-in last-known fix if fresher than cache.
        val lastBest = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        ).mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        }.maxByOrNull { it.time }

        if (lastBest != null && isValidCoordinate(lastBest.latitude, lastBest.longitude)) {
            val cachedTs = prefs.getLong(KEY_TS, 0L)
            if (lastBest.time >= cachedTs) {
                val loc = CachedLocation(
                    latitude = lastBest.latitude,
                    longitude = lastBest.longitude,
                    timestampMs = lastBest.time,
                    isLive = (System.currentTimeMillis() - lastBest.time) < LIVE_FRESHNESS_MS
                )
                saveToCache(loc)
                onLocationUpdated(loc)
            }
        }

        stopUpdates()
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (!isValidCoordinate(location.latitude, location.longitude)) return
                val live = CachedLocation(
                    latitude = location.latitude,
                    longitude = location.longitude,
                    timestampMs = if (location.time > 0L) location.time else System.currentTimeMillis(),
                    isLive = true
                )
                saveToCache(live)
                onLocationUpdated(live)
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }
        activeListener = listener

        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        for (provider in providers) {
            runCatching {
                if (manager.isProviderEnabled(provider)) {
                    manager.requestLocationUpdates(
                        provider,
                        MIN_TIME_MS,
                        MIN_DISTANCE_M,
                        listener,
                        Looper.getMainLooper()
                    )
                }
            }
        }
    }

    fun stopUpdates() {
        val listener = activeListener ?: return
        runCatching { locationManager?.removeUpdates(listener) }
        activeListener = null
    }

    fun saveToCache(location: CachedLocation) {
        if (!isValidCoordinate(location.latitude, location.longitude)) return
        prefs.edit()
            .putString(KEY_LAT, String.format(Locale.US, "%.6f", location.latitude))
            .putString(KEY_LON, String.format(Locale.US, "%.6f", location.longitude))
            .putLong(KEY_TS, location.timestampMs)
            .apply()
    }

    /**
     * Seeds a simulator coordinate only when user explicitly clicks a simulator action,
     * so indoor stage demos can verify Copy Coordinates / SOS formatting cleanly.
     */
    fun seedDemoCoordinateIfMissing(lat: Double, lon: Double): CachedLocation {
        val existing = getCachedLocation()
        if (existing != null) return existing
        val seeded = CachedLocation(lat, lon, System.currentTimeMillis(), isLive = false)
        saveToCache(seeded)
        onLocationUpdated(seeded)
        return seeded
    }

    fun copyCoordinatesToClipboard(location: CachedLocation): Boolean {
        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        val formatted = formatDecimal(location)
        clipboard.setPrimaryClip(ClipData.newPlainText("PathSense Coordinates", formatted))
        return true
    }

    companion object {
        private const val PREFS_NAME = "pathsense_location_cache"
        private const val KEY_LAT = "last_lat"
        private const val KEY_LON = "last_lon"
        private const val KEY_TS = "last_ts"
        private const val MIN_TIME_MS = 4_000L
        private const val MIN_DISTANCE_M = 2.0f
        private const val LIVE_FRESHNESS_MS = 60_000L

        private fun isValidCoordinate(lat: Double, lon: Double): Boolean {
            return lat.isFinite() && lon.isFinite() &&
                !(lat == 0.0 && lon == 0.0) &&
                lat in -90.0..90.0 &&
                lon in -180.0..180.0
        }

        fun formatDecimal(location: CachedLocation): String {
            return String.format(Locale.US, "%.6f, %.6f", location.latitude, location.longitude)
        }

        fun formatTimestamp(timestampMs: Long): String {
            if (timestampMs <= 0L) return "—"
            val fmt = SimpleDateFormat("dd MMM HH:mm:ss", Locale.getDefault())
            return fmt.format(Date(timestampMs))
        }
    }
}
