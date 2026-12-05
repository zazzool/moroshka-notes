package app.moroshka.notes

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.Activity
import android.app.AlertDialog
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

/** One foreground fix at capture time. The note can always be saved without it. */
internal class CaptureLocation(private val activity: Activity) : LocationListener {
    private val manager = activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { finish(null) }
    private val activeProviders = mutableSetOf<String>()
    private var dialog: AlertDialog? = null
    private var pending: ((String) -> Unit)? = null
    private val preferences = activity.getSharedPreferences("capture_location", Context.MODE_PRIVATE)

    fun capture(save: (String) -> Unit) {
        if (pending != null) return
        pending = save
        if (precise()) findFix()
        else if (!preferences.getBoolean("asked", false)) {
            preferences.edit().putBoolean("asked", true).apply()
            activity.requestPermissions(arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION), REQUEST)
        } else finish(null)
    }

    private fun precise() = activity.checkSelfPermission(ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun permissionResult() {
        if (pending == null) return
        if (precise()) findFix() else finish(null)
    }

    @Suppress("MissingPermission")
    private fun findFix() {
        try {
            val enabled = manager.getProviders(true)
            val providers = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter { it in enabled }
            if (providers.isEmpty()) return finish(null)
            val cached = providers.mapNotNull { manager.getLastKnownLocation(it) }
                .filter(::usable).minByOrNull { it.accuracy }
            if (cached != null) return finish(cached)
            dialog = AlertDialog.Builder(activity).setMessage("Определяем координаты…")
                .setNegativeButton("Сохранить без координат") { _, _ -> finish(null) }
                .setOnCancelListener { finish(null) }.show()
            for (provider in providers) {
                manager.requestLocationUpdates(provider, 0L, 0f, this, Looper.getMainLooper())
                activeProviders.add(provider)
            }
            handler.postDelayed(timeout, 8000)
        } catch (_: SecurityException) { finish(null) }
          catch (_: IllegalArgumentException) { finish(null) }
    }

    override fun onLocationChanged(location: Location) { if (usable(location)) finish(location) }
    override fun onProviderDisabled(provider: String) {
        activeProviders.remove(provider)
        if (activeProviders.isEmpty()) finish(null)
    }
    override fun onProviderEnabled(provider: String) = Unit
    @Deprecated("Legacy Android callback")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    private fun finish(location: Location?) {
        val save = pending ?: return
        close()
        save(location?.let { suffix(it) }.orEmpty())
    }

    fun close() {
        pending = null
        activeProviders.clear()
        handler.removeCallbacks(timeout)
        runCatching { manager.removeUpdates(this) }
        dialog?.dismiss()
        dialog = null
    }

    companion object {
        const val REQUEST = 41
        val coordinateLine = Regex("""Место записи: -?\d{1,2}\.\d{6}, -?\d{1,3}\.\d{6}""")

        fun suffix(location: Location) =
            String.format(Locale.ROOT, "\n\nМесто записи: %.6f, %.6f", location.latitude, location.longitude)

        fun usable(location: Location): Boolean {
            val age = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
            return age in 0L..30_000_000_000L && location.hasAccuracy() && location.accuracy <= 50f
        }
    }
}
