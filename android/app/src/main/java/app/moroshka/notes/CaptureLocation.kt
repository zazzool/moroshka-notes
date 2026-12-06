package app.moroshka.notes

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.Locale

/** Foreground-only, bounded location lookup. Captures are saved before this starts. */
internal class CaptureLocation(private val activity: Activity) : LocationListener {
    private val manager = activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val handler = Handler(Looper.getMainLooper())
    private val preferences = activity.getSharedPreferences("capture_location", Context.MODE_PRIVATE)
    private val callbacks = mutableListOf<(String) -> Unit>()
    private val timeout = Runnable { finish(null) }
    private var active = false
    private var waitingPermission = false
    private var nextAttemptAt = 0L
    private var cached: Location? = null

    private fun fine() = activity.checkSelfPermission(ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun permitted() = fine() || activity.checkSelfPermission(ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    private fun acceptable(location: Location) = usable(location, if (fine()) 50f else 3000f)

    /** Read only system-cached positions on foreground entry; never start sensors here. */
    @Suppress("MissingPermission")
    fun warmUp() {
        if (!permitted()) return
        cached = runCatching {
            manager.getProviders(true).mapNotNull { provider ->
                runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            }.filter(::acceptable).minByOrNull { it.accuracy }
        }.getOrNull()
    }

    /** Ask at most once; a declined or unavailable fix never prevents saving. */
    fun request(callback: (String) -> Unit) {
        if (callbacks.size >= 16) return
        callbacks.add(callback)
        if (active || waitingPermission) return
        if (permitted()) findFix()
        else if (!preferences.getBoolean("asked", false)) {
            preferences.edit().putBoolean("asked", true).apply()
            waitingPermission = true
            activity.requestPermissions(arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION), REQUEST)
        } else finish(null)
    }

    fun permissionResult() {
        waitingPermission = false
        if (callbacks.isEmpty()) return
        if (permitted()) findFix() else finish(null)
    }

    @Suppress("MissingPermission", "DEPRECATION")
    private fun findFix() {
        warmUp()
        val known = cached?.takeIf(::acceptable)
        if (known != null) return finish(known)
        if (SystemClock.elapsedRealtime() < nextAttemptAt) return finish(null, retryLater = false)
        try {
            val providers = manager.getProviders(true)
            // A single provider and a short timeout avoid simultaneous GPS and network polling.
            val provider = listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                .firstOrNull { it in providers && (fine() || it != LocationManager.GPS_PROVIDER) }
                ?: return finish(null)
            active = true
            manager.requestSingleUpdate(provider, this, Looper.getMainLooper())
            handler.postDelayed(timeout, 8000)
        } catch (_: SecurityException) { finish(null) }
          catch (_: IllegalArgumentException) { finish(null) }
    }

    override fun onLocationChanged(location: Location) { finish(location.takeIf(::acceptable)) }
    override fun onProviderDisabled(provider: String) { finish(null) }
    override fun onProviderEnabled(provider: String) = Unit
    @Deprecated("Legacy Android callback")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    private fun finish(location: Location?, retryLater: Boolean = true) {
        val pending = callbacks.toList()
        callbacks.clear()
        active = false
        handler.removeCallbacks(timeout)
        runCatching { manager.removeUpdates(this) }
        if (location != null) { cached = Location(location); nextAttemptAt = 0L }
        else if (retryLater) nextAttemptAt = SystemClock.elapsedRealtime() + 60_000L
        val result = location?.let(::suffix).orEmpty()
        pending.forEach { it(result) }
    }

    /** Stop active sensor requests when the app leaves the foreground. */
    fun close() {
        callbacks.clear()
        active = false
        handler.removeCallbacks(timeout)
        runCatching { manager.removeUpdates(this) }
    }

    companion object {
        const val REQUEST = 41
        val coordinateLine = Regex("""Место записи: -?\d{1,2}\.\d{6}, -?\d{1,3}\.\d{6}""")
        fun suffix(location: Location) =
            String.format(Locale.ROOT, "\n\nМесто записи: %.6f, %.6f", location.latitude, location.longitude)
        fun usable(location: Location, maxAccuracy: Float = 50f): Boolean {
            val age = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
            return age in 0L..30_000_000_000L && location.hasAccuracy() && location.accuracy <= maxAccuracy &&
                location.latitude in -90.0..90.0 && location.longitude in -180.0..180.0
        }
    }
}
