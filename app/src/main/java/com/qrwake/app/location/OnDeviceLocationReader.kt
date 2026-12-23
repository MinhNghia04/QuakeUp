package com.qrwake.app.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat
import com.qrwake.app.domain.model.GeoPoint
import com.qrwake.app.domain.model.LocationReaderContract
import java.util.function.Consumer
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Zero-API, 100% on-device location reader built ONLY on the platform [LocationManager].
 *
 * Privacy / security invariants:
 *  - No Google Play Services, fused location provider API, HTTP client, or network call is used.
 *  - Coordinates are returned ephemerally in memory as a [GeoPoint] and are NEVER logged.
 *  - Mock providers are flagged via [GeoPoint.isMock] so callers can reject spoofed fixes.
 */
class OnDeviceLocationReader(context: Context) : LocationReaderContract {

    private val appContext: Context = context.applicationContext

    private fun locationManager(): LocationManager? =
        appContext.getSystemService(LocationManager::class.java)

    override fun hasFineLocationPermission(): Boolean = runCatching {
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    override fun hasBackgroundLocationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return hasFineLocationPermission()
        }
        return runCatching {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    override suspend fun readSingleHighAccuracyFix(timeoutMs: Long): GeoPoint? {
        if (!hasFineLocationPermission()) return null
        val manager = locationManager() ?: return null

        return withContext(Dispatchers.Main.immediate) {
            try {
                val location = withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                    val provider = selectProvider(manager) ?: return@withTimeoutOrNull null
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        awaitCurrentLocation(manager, provider)
                    } else {
                        awaitSingleUpdate(manager, provider)
                    }
                }
                location?.toGeoPoint()
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                null
            } catch (_: Throwable) {
                null
            }
        }
    }

    /**
     * Prefers GPS (high accuracy). Falls back to the platform fused provider on API 31+ when GPS
     * is switched off, then to the network provider. Returns null when nothing is enabled.
     */
    private fun selectProvider(manager: LocationManager): String? {
        if (isProviderUsable(manager, LocationManager.GPS_PROVIDER)) {
            return LocationManager.GPS_PROVIDER
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (isProviderUsable(manager, LocationManager.FUSED_PROVIDER)) {
                return LocationManager.FUSED_PROVIDER
            }
        }
        if (isProviderUsable(manager, LocationManager.NETWORK_PROVIDER)) {
            return LocationManager.NETWORK_PROVIDER
        }
        return null
    }

    private fun isProviderUsable(manager: LocationManager, provider: String): Boolean = runCatching {
        manager.allProviders.contains(provider) && manager.isProviderEnabled(provider)
    }.getOrDefault(false)

    /**
     * API 30+: uses [LocationManager.getCurrentLocation] with a [CancellationSignal] that is
     * always cancelled in `finally` (and on coroutine cancellation) so no callback is leaked.
     */
    @Suppress("MissingPermission")
    private suspend fun awaitCurrentLocation(manager: LocationManager, provider: String): Location? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val cancellationSignal = CancellationSignal()
        return try {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation {
                    runCatching { cancellationSignal.cancel() }
                }
                try {
                    manager.getCurrentLocation(
                        provider,
                        cancellationSignal,
                        ContextCompat.getMainExecutor(appContext),
                        Consumer<Location> { location ->
                            if (continuation.isActive) {
                                continuation.resume(location)
                            }
                        }
                    )
                } catch (_: SecurityException) {
                    if (continuation.isActive) continuation.resume(null)
                } catch (_: Throwable) {
                    if (continuation.isActive) continuation.resume(null)
                }
            }
        } finally {
            runCatching { cancellationSignal.cancel() }
        }
    }

    /**
     * API 26–29: single-shot [LocationListener] removed in `finally` and on cancellation so the
     * listener is never left registered after a timeout, failure, or fix delivery.
     */
    @Suppress("DEPRECATION", "MissingPermission")
    private suspend fun awaitSingleUpdate(manager: LocationManager, provider: String): Location? {
        var registeredListener: LocationListener? = null
        return try {
            suspendCancellableCoroutine { continuation ->
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (continuation.isActive) {
                            continuation.resume(location)
                        }
                    }

                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
                        // No-op.
                    }

                    override fun onProviderEnabled(provider: String) {
                        // No-op.
                    }

                    override fun onProviderDisabled(provider: String) {
                        // No-op.
                    }
                }
                registeredListener = listener
                continuation.invokeOnCancellation {
                    runCatching { manager.removeUpdates(listener) }
                }
                try {
                    manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                } catch (_: SecurityException) {
                    if (continuation.isActive) continuation.resume(null)
                } catch (_: Throwable) {
                    if (continuation.isActive) continuation.resume(null)
                }
            }
        } finally {
            registeredListener?.let { listener ->
                runCatching { manager.removeUpdates(listener) }
            }
        }
    }

    private fun Location.toGeoPoint(): GeoPoint = GeoPoint(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = if (hasAccuracy()) accuracy else 0f,
        isMock = detectMock(this)
    )

    private fun detectMock(location: Location): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            location.isMock
        } else {
            @Suppress("DEPRECATION")
            location.isFromMockProvider
        }

    // Intentionally no logging of coordinates anywhere in this class.
}
