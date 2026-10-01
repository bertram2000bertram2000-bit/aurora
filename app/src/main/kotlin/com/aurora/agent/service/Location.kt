package com.aurora.agent.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import com.aurora.agent.model.GeoPoint
import com.aurora.agent.tools.GeoFix
import com.aurora.agent.tools.LocationSource
import com.aurora.agent.tools.ToolError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Asks for Android's location permission from wherever it's needed (a tool call, the attach
 * button): the app's root screen sees [pending], shows the system dialog and reports back.
 */
object LocationAccess {
    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()
    private val mutex = Mutex()
    @Volatile private var waiter: CompletableDeferred<Boolean>? = null

    fun granted(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Shows the permission dialog and waits for the answer (false if nobody answers in time). */
    suspend fun request(timeoutMs: Long = 90_000): Boolean = mutex.withLock {
        val d = CompletableDeferred<Boolean>()
        waiter = d
        _pending.value = true
        try {
            withTimeoutOrNull(timeoutMs) { d.await() } ?: false
        } finally {
            _pending.value = false
            waiter = null
        }
    }

    /** Called by the UI with the dialog's result. */
    fun result(granted: Boolean) {
        waiter?.complete(granted)
    }
}

/**
 * The phone's position from Android's LocationManager (no Google Play services needed, so it works
 * on LineageOS). A recent, accurate fix is reused; otherwise a fresh one is requested from the fused,
 * network and GPS providers in turn, falling back to the last known position.
 */
class AndroidLocationSource(context: Context) : LocationSource {
    private val app = context.applicationContext
    @Volatile private var cached: GeoFix? = null

    override suspend fun current(): GeoFix {
        if (!LocationAccess.granted(app)) {
            val ok = LocationAccess.request()
            if (!ok && !LocationAccess.granted(app)) {
                throw ToolError(
                    "The user didn't allow location access. If they want this, they can allow it when asked again, or in " +
                        "Android Settings → Apps → Aurora → Permissions → Location.",
                )
            }
        }
        val lm = app.getSystemService(LocationManager::class.java) ?: throw ToolError("This phone has no location service.")
        if (!lm.isLocationEnabled) throw ToolError("Location is turned off on the phone. Ask the user to turn it on in quick settings, then try again.")

        val now = System.currentTimeMillis()
        cached?.let { if (now - it.time < 60_000 && (it.accuracyM ?: 999f) < 150f) return it }

        val enabled = try {
            lm.getProviders(true)
        } catch (e: SecurityException) {
            throw ToolError("Android refused location access: ${e.message}")
        }
        val last = enabled.mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }.maxByOrNull { it.time }
        if (last != null && now - last.time < 120_000 && last.hasAccuracy() && last.accuracy < 100f) return remember(last)

        val order = listOf(FUSED, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).filter { it in enabled }
        for (p in order) {
            val timeout = if (p == LocationManager.GPS_PROVIDER) 25_000L else 12_000L
            val loc = withTimeoutOrNull(timeout) { fresh(lm, p) }
            if (loc != null) return remember(loc)
        }
        if (last != null) return remember(last)
        throw ToolError(
            "Couldn't get a location fix (no GPS signal and no network location). Ask the user to go near a window or " +
                "outside, check that location is on, and try again.",
        )
    }

    private suspend fun fresh(lm: LocationManager, provider: String): Location? = suspendCancellableCoroutine { cont ->
        val signal = CancellationSignal()
        cont.invokeOnCancellation { signal.cancel() }
        try {
            lm.getCurrentLocation(provider, signal, app.mainExecutor) { loc -> if (cont.isActive) cont.resume(loc) }
        } catch (e: Exception) {
            if (cont.isActive) cont.resume(null)
        }
    }

    private fun remember(l: Location): GeoFix {
        val fix = GeoFix(GeoPoint(l.latitude, l.longitude), if (l.hasAccuracy()) l.accuracy else null, l.provider ?: "location", l.time)
        cached = fix
        return fix
    }

    private companion object {
        const val FUSED = "fused"
    }
}
