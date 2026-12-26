package com.rsps1008.fxxklocation.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.rsps1008.fxxklocation.data.model.LocationData
import android.location.provider.ProviderProperties
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlin.math.hypot
import kotlin.math.cos
import kotlin.math.sin

@Suppress("LogNotTimber")
class MockLocationManager(private val context: Context) {
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val fusedLocationClient: FusedLocationProviderClient = LocationServices.getFusedLocationProviderClient(context)
    private val providers = listOf(
        LocationManager.GPS_PROVIDER,
        LocationManager.NETWORK_PROVIDER,
        LocationManager.PASSIVE_PROVIDER,
        "fused" // 許多 WebView 會直接使用融合定位來源
    )
    private val activeProviders = mutableListOf<String>()
    private var fusedMockModeEnabled = false
    private var useFusedMock = true
    private var providersStarted = false
    private var fusedOperationPending = false
    private var pendingFusedLocation: Location? = null
    private var fusedModeFailedFor: Boolean? = null
    private var firstFusedDelivery: CompletableDeferred<Boolean>? = null
    private val directExecutor = java.util.concurrent.Executor { command -> command.run() }

    companion object {
        private const val TAG = "MockLocationManager"
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun startMock(): Deferred<Boolean> {
        activeProviders.clear()
        providersStarted = true
        fusedModeFailedFor = null
        firstFusedDelivery?.complete(false)
        val delivery = CompletableDeferred<Boolean>()
        firstFusedDelivery = delivery
        if (!useFusedMock) delivery.complete(false)
        reconcileFused()
        providers.forEach { provider ->
            var providerAdded = false
            try {
                // 確保先移除舊的，重新建立乾淨的 Test Provider
                try {
                    locationManager.removeTestProvider(provider)
                } catch (e: Exception) {}

                val properties = ProviderProperties.Builder()
                    .setHasNetworkRequirement(provider == LocationManager.NETWORK_PROVIDER || provider == "fused")
                    .setHasSatelliteRequirement(provider == LocationManager.GPS_PROVIDER || provider == "fused")
                    .setHasCellRequirement(provider == LocationManager.NETWORK_PROVIDER)
                    .setHasMonetaryCost(false)
                    .setHasAltitudeSupport(true)
                    .setHasSpeedSupport(true)
                    .setHasBearingSupport(true)
                    .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                    .setAccuracy(ProviderProperties.ACCURACY_FINE)
                    .build()
                locationManager.addTestProvider(provider, properties)
                providerAdded = true
                locationManager.setTestProviderEnabled(provider, true)
                activeProviders += provider
            } catch (e: Exception) {
                Log.w(TAG, "Unable to initialize mock provider: $provider", e)
                if (providerAdded) {
                    try {
                        locationManager.removeTestProvider(provider)
                    } catch (_: Exception) {
                        // Provider cleanup is best effort after an incomplete setup.
                    }
                }
            }
        }
        return delivery
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun setUseFusedMock(enabled: Boolean) {
        if (useFusedMock == enabled) return
        useFusedMock = enabled
        fusedModeFailedFor = null
        if (!enabled) {
            pendingFusedLocation = null
            firstFusedDelivery?.complete(false)
        }
        reconcileFused()
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun stopMock() {
        val providersToStop = activeProviders.toList()
        activeProviders.clear()
        providersToStop.forEach { provider ->
            try {
                locationManager.removeTestProvider(provider)
            } catch (e: Exception) {
                // Provider not found
            }
        }
        providersStarted = false
        pendingFusedLocation = null
        firstFusedDelivery?.complete(false)
        firstFusedDelivery = null
        fusedModeFailedFor = null
        reconcileFused()
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun updateMockLocation(locationData: LocationData): Boolean {
        val currentTime = System.currentTimeMillis()
        val elapsedNanos = SystemClock.elapsedRealtimeNanos()

        if (useFusedMock && providersStarted) {
            pendingFusedLocation = createMockLocation("fused", locationData, currentTime, elapsedNanos)
            reconcileFused()
        }

        var androidLocationDelivered = false
        activeProviders.forEach { provider ->
            val mockLocation = createMockLocation(provider, locationData, currentTime, elapsedNanos)
            try {
                locationManager.setTestProviderLocation(provider, mockLocation)
                androidLocationDelivered = true
            } catch (e: Exception) {
                // A different provider can still deliver this location.
            }
        }
        return androidLocationDelivered
    }

    // At most one GMS operation is in flight. A late enable is followed by
    // disable if the service was stopped while the task was pending.
    @SuppressLint("MissingPermission")
    @Synchronized
    private fun reconcileFused() {
        if (fusedOperationPending) return
        val desired = providersStarted && useFusedMock
        if (fusedMockModeEnabled != desired) {
            if (fusedModeFailedFor == desired) return
            fusedOperationPending = true
            try {
                fusedLocationClient.setMockMode(desired).addOnCompleteListener(directExecutor) { task ->
                    synchronized(this) {
                        fusedOperationPending = false
                        if (task.isSuccessful) {
                            fusedMockModeEnabled = desired
                            fusedModeFailedFor = null
                        } else {
                            fusedModeFailedFor = desired
                            if (desired) firstFusedDelivery?.complete(false)
                            Log.w(TAG, "Unable to change Fused Location mock mode", task.exception)
                        }
                        reconcileFused()
                    }
                }
            } catch (e: Exception) {
                fusedOperationPending = false
                fusedModeFailedFor = desired
                if (desired) firstFusedDelivery?.complete(false)
                Log.w(TAG, "Unable to change Fused Location mock mode", e)
            }
            return
        }
        if (!desired) return
        val location = pendingFusedLocation ?: return
        val delivery = firstFusedDelivery
        pendingFusedLocation = null
        fusedOperationPending = true
        try {
            fusedLocationClient.setMockLocation(location).addOnCompleteListener(directExecutor) { task ->
                synchronized(this) {
                    fusedOperationPending = false
                    delivery?.complete(task.isSuccessful)
                    if (!task.isSuccessful) Log.w(TAG, "Unable to update Fused Location mock", task.exception)
                    reconcileFused()
                }
            }
        } catch (e: Exception) {
            fusedOperationPending = false
            delivery?.complete(false)
            Log.w(TAG, "Unable to update Fused Location mock", e)
        }
    }

    private fun createMockLocation(
        provider: String,
        locationData: LocationData,
        timeMillis: Long,
        elapsedRealtimeNanos: Long
    ) = Location(provider).apply {
        latitude = locationData.latitude
        longitude = locationData.longitude
        altitude = locationData.altitude
        time = timeMillis
        this.elapsedRealtimeNanos = elapsedRealtimeNanos
        accuracy = 1.0f
        try { setVerticalAccuracyMeters(1.0f) } catch (_: NoSuchMethodError) { }
        speed = 0.0f
        bearing = 0.0f
        isMock = true
        extras = android.os.Bundle().apply { putBoolean("mockLocation", true) }
    }

    fun generateRandomWalkLocation(
        anchor: LocationData,
        previous: LocationData,
        radiusInMeters: Double
    ): LocationData {
        val safeRadius = radiusInMeters.takeIf { it.isFinite() }?.coerceIn(1.0, 10_000.0) ?: 10.0
        val maxStepMeters = (safeRadius * 0.18).coerceAtLeast(minOf(2.0, safeRadius * 0.5))
        val stepMeters = maxStepMeters * (0.35 + Math.random() * 0.65)
        val angle = 2 * Math.PI * Math.random()

        val metersPerLatDegree = 111320.0
        val metersPerLngDegree = (111320.0 * cos(Math.toRadians(anchor.latitude))).coerceAtLeast(1.0)

        val dxFromAnchor = (previous.longitude - anchor.longitude) * metersPerLngDegree
        val dyFromAnchor = (previous.latitude - anchor.latitude) * metersPerLatDegree

        var candidateDx = dxFromAnchor + (stepMeters * cos(angle))
        var candidateDy = dyFromAnchor + (stepMeters * sin(angle))
        val distanceFromAnchor = hypot(candidateDx, candidateDy)

        if (distanceFromAnchor > safeRadius) {
            val inwardScale = (safeRadius * 0.98) / distanceFromAnchor
            candidateDx *= inwardScale
            candidateDy *= inwardScale
        }

        val nextLatitude = anchor.latitude + (candidateDy / metersPerLatDegree)
        val nextLongitude = anchor.longitude + (candidateDx / metersPerLngDegree)

        // Add a small random altitude drift (±0.2 meters)
        val altDrift = (Math.random() - 0.5) * 0.4
        val nextAltitude = previous.altitude + altDrift

        return LocationData(nextLatitude, nextLongitude, nextAltitude)
    }
}
