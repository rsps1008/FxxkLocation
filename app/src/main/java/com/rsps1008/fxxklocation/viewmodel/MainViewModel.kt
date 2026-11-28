package com.rsps1008.fxxklocation.viewmodel

import android.annotation.SuppressLint
import android.app.Application
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.LocaleManagerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.rsps1008.fxxklocation.R
import com.rsps1008.fxxklocation.data.model.LocationData
import com.rsps1008.fxxklocation.data.state.MockLocationRuntimeState
import com.rsps1008.fxxklocation.data.store.SettingsStore
import com.rsps1008.fxxklocation.service.MockLocationService
import com.rsps1008.fxxklocation.util.SystemCheckUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MainViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private val autoStartClaimed = AtomicBoolean(false)
    }

    private val context = application.applicationContext
    private val settingsStore = SettingsStore(context)
    val driftEnabled = settingsStore.enableDrift.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val driftRadius = settingsStore.driftRadius.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 10.0)

    var selectedLocation by mutableStateOf(LocationData(25.0330, 121.5654)) // Default to Taipei 101
        private set

    private val _hasLoadedInitialSelectedLocation = MutableStateFlow(false)
    val hasLoadedInitialSelectedLocation = _hasLoadedInitialSelectedLocation.asStateFlow()

    private val _hasCompletedInitialLocationLoad = MutableStateFlow(false)
    private val _hasCheckedSystemStatus = MutableStateFlow(false)
    private val autoStartReadiness = combine(
        _hasCompletedInitialLocationLoad,
        _hasCheckedSystemStatus
    ) { locationLoadCompleted, systemStatusChecked ->
        locationLoadCompleted && systemStatusChecked
    }
    private val _isMocking = MutableStateFlow(false)
    val isMocking = _isMocking.asStateFlow()

    private val _isApplied = MutableStateFlow(false)
    val isApplied = _isApplied.asStateFlow()

    private val _hasPermission = MutableStateFlow(false)
    val hasPermission = _hasPermission.asStateFlow()

    private val _isGpsEnabled = MutableStateFlow(false)
    val isGpsEnabled = _isGpsEnabled.asStateFlow()

    private val _isMockAppSet = MutableStateFlow(false)
    val isMockAppSet = _isMockAppSet.asStateFlow()

    private val _hasNotificationPermission = MutableStateFlow(false)
    val hasNotificationPermission = _hasNotificationPermission.asStateFlow()

    private val _isIgnoringBatteryOptimizations = MutableStateFlow(false)
    val isIgnoringBatteryOptimizations = _isIgnoringBatteryOptimizations.asStateFlow()

    private val _messages = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val messages = _messages.asSharedFlow()

    private val _cameraLocations = MutableSharedFlow<Location>(extraBufferCapacity = 1)
    val cameraLocations = _cameraLocations.asSharedFlow()
    private val _isSearching = MutableStateFlow(false)
    val isSearching = _isSearching.asStateFlow()

    private val _currentLocation = MutableStateFlow<LocationData?>(null)
    val currentLocation = _currentLocation.asStateFlow()
    private var searchJob: Job? = null
    private val searchGeneration = AtomicLong(0L)

    init {
        checkStatus()
        loadLastLocation()
        syncMockingStatus()
        syncCurrentLocation()
        refreshCurrentLocationSnapshot()
        checkAutoStart()
    }

    private fun checkAutoStart() {
        viewModelScope.launch {
            val autoStart = settingsStore.autoStartOnLaunch.first()
            if (!autoStart) return@launch

            autoStartReadiness.first { it }

            // A persisted true value may be stale after the process or service
            // was killed. Only live in-process state can suppress a duplicate
            // start; the service will restore the durable flag when it starts.
            if (!canAutoStart(
                    autoStartEnabled = autoStart,
                    initialLocationLoaded = _hasLoadedInitialSelectedLocation.value,
                    systemStatusChecked = _hasCheckedSystemStatus.value,
                    isApplied = _isApplied.value,
                    hasRuntimeMockLocation = MockLocationRuntimeState.currentLocation.value != null,
                    isStopRequested = MockLocationRuntimeState.isStopRequested.value,
                    isMockAppSet = _isMockAppSet.value,
                    hasPermission = _hasPermission.value,
                    isGpsEnabled = _isGpsEnabled.value,
                    isIgnoringBatteryOptimizations = _isIgnoringBatteryOptimizations.value,
                    hasNotificationPermission = _hasNotificationPermission.value
                )
            ) {
                return@launch
            }

            if (!autoStartClaimed.compareAndSet(false, true)) return@launch
            startMock()
        }
    }

    private fun syncMockingStatus() {
        viewModelScope.launch {
            var previousMocking = false
            settingsStore.isMocking.collect { mocking ->
                val serviceRunning = if (mocking) isMockServiceRunning() else false
                val activeMocking = mocking && serviceRunning
                _isMocking.value = activeMocking
                if (!activeMocking) {
                    _isApplied.value = false
                } else if (_hasLoadedInitialSelectedLocation.value) {
                    _isApplied.value = true
                }
                if (mocking && !serviceRunning) {
                    viewModelScope.launch { settingsStore.setIsMocking(false) }
                }
                if (previousMocking && !activeMocking) {
                    refreshRealLocationAfterMockStopped()
                }
                previousMocking = activeMocking
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun isMockServiceRunning(): Boolean {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return activityManager.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == MockLocationService::class.java.name
        }
    }

    private fun loadLastLocation() {
        viewModelScope.launch {
            try {
                val lastLat = settingsStore.lastLatitude.first()
                val lastLng = settingsStore.lastLongitude.first()
                val lastAltitude = settingsStore.lastAltitudeValue.first()
                selectedLocation = selectedLocation.copy(altitude = lastAltitude)
                if (lastLat != null && lastLng != null) {
                    selectedLocation = selectedLocation.copy(latitude = lastLat, longitude = lastLng)
                }
                _hasLoadedInitialSelectedLocation.value = true
                if (_isMocking.value) _isApplied.value = true

                // If "use real altitude" is enabled, refresh it on start
                if (settingsStore.useRealAltitude.first() && !_isMocking.value) {
                    refreshRealAltitude()
                }
            } finally {
                _hasCompletedInitialLocationLoad.value = true
            }
        }

        // Observe altitude updates from settings (manual or real)
        viewModelScope.launch {
            settingsStore.lastAltitudeValue.collect { alt ->
                selectedLocation = selectedLocation.copy(altitude = alt)
            }
        }
    }

    private fun syncCurrentLocation() {
        viewModelScope.launch {
            settingsStore.currentLocation.collect { location ->
                // While mocking, the in-process runtime state is fresher than the
                // periodic DataStore snapshot. DataStore remains the fallback for
                // process/UI recreation when no live service state is available.
                if (MockLocationRuntimeState.currentLocation.value == null) {
                    location?.let {
                        _currentLocation.value = it
                    }
                }
            }
        }

        viewModelScope.launch {
            MockLocationRuntimeState.currentLocation.collect { location ->
                location?.let { _currentLocation.value = it }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshCurrentLocationSnapshot() {
        if (!_hasPermission.value || !_isGpsEnabled.value) return

        viewModelScope.launch {
            if (settingsStore.isMocking.first()) return@launch

            val useFLP = settingsStore.useGooglePlayServices.first()
            if (useFLP) {
                val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)
                try {
                    fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                        .addOnSuccessListener { location ->
                            location?.let { updateCurrentLocation(it) }
                        }.addOnFailureListener {
                            applyBestLastKnownCurrentLocation()
                        }
                } catch (e: SecurityException) {
                    applyBestLastKnownCurrentLocation()
                }
            } else {
                applyBestLastKnownCurrentLocation()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun applyBestLastKnownCurrentLocation() {
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            val providers = locationManager.getProviders(true)
            var bestLocation: Location? = null

            for (provider in providers) {
                val location = try {
                    locationManager.getLastKnownLocation(provider)
                } catch (e: SecurityException) {
                    null
                } ?: continue

                if (bestLocation == null || location.accuracy < bestLocation.accuracy) {
                    bestLocation = location
                }
            }

            bestLocation?.let { updateCurrentLocation(it) }
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshRealAltitude() {
        if (!_hasPermission.value || _isMocking.value) return
        
        viewModelScope.launch {
            if (settingsStore.isMocking.first()) return@launch
            val wasMocking = _isMocking.value
            if (wasMocking) {
                // To get real location, we need to pause mock (remove test provider)
                val pauseIntent = Intent(context, MockLocationService::class.java).apply {
                    action = MockLocationService.ACTION_PAUSE_MOCK
                }
                context.startService(pauseIntent)
                delay(1000) // Brief delay to let provider removal take effect
            }

            val useFLP = settingsStore.useGooglePlayServices.first()
            if (useFLP) {
                val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)
                try {
                    fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                        .addOnSuccessListener { location ->
                            location?.let {
                                updateAltitude(it.altitude)
                            }
                            if (wasMocking) resumeMockAfterRefresh()
                        }.addOnFailureListener {
                            if (wasMocking) resumeMockAfterRefresh()
                        }
                } catch (e: SecurityException) {
                    if (wasMocking) resumeMockAfterRefresh()
                }
            } else {
                val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
                try {
                    locationManager.getCurrentLocation(
                        android.location.LocationManager.GPS_PROVIDER,
                        null,
                        context.mainExecutor
                    ) { location ->
                        location?.let {
                            updateAltitude(it.altitude)
                        }
                        if (wasMocking) resumeMockAfterRefresh()
                    }
                } catch (e: Exception) {
                    // Fallback to last known if getCurrentLocation fails
                    try {
                        val providers = locationManager.getProviders(true)
                        for (provider in providers) {
                            val l = locationManager.getLastKnownLocation(provider) ?: continue
                            updateAltitude(l.altitude)
                            break
                        }
                    } catch (e: SecurityException) {}
                    if (wasMocking) resumeMockAfterRefresh()
                }
            }
        }
    }

    private fun resumeMockAfterRefresh() {
        viewModelScope.launch {
            if (MockLocationRuntimeState.isStopRequested.value) return@launch

            val lastLat = settingsStore.lastLatitude.first() ?: return@launch
            val lastLng = settingsStore.lastLongitude.first() ?: return@launch
            val lastAlt = settingsStore.lastAltitudeValue.first()
            if (MockLocationRuntimeState.isStopRequested.value) return@launch
            
            val intent = Intent(context, MockLocationService::class.java).apply {
                action = MockLocationService.ACTION_START_MOCK
                putExtra(MockLocationService.EXTRA_LATITUDE, lastLat)
                putExtra(MockLocationService.EXTRA_LONGITUDE, lastLng)
                putExtra(MockLocationService.EXTRA_ALTITUDE, lastAlt)
            }
            context.startForegroundService(intent)
        }
    }

    private fun updateAltitude(altitude: Double) {
        selectedLocation = selectedLocation.copy(altitude = altitude)
        viewModelScope.launch {
            settingsStore.setLastAltitudeValue(altitude)
        }
    }

    private fun updateCurrentLocation(location: Location) {
        // A real-location callback may have been queued before mocking started.
        // Do not let it overwrite the live mock state or its durable snapshot.
        if (MockLocationRuntimeState.currentLocation.value != null) return

        val currentLocation = LocationData(location.latitude, location.longitude, location.altitude)
        _currentLocation.value = currentLocation
        viewModelScope.launch {
            if (MockLocationRuntimeState.currentLocation.value == null) {
                settingsStore.setCurrentLocation(currentLocation)
            }
        }
    }

    fun checkStatus() {
        try {
            _hasPermission.value = SystemCheckUtil.hasLocationPermission(context)
            _isGpsEnabled.value = SystemCheckUtil.isGpsEnabled(context)
            _isMockAppSet.value = SystemCheckUtil.isMockLocationEnabled(context)
            _hasNotificationPermission.value = SystemCheckUtil.hasNotificationPermission(context)
            _isIgnoringBatteryOptimizations.value = SystemCheckUtil.isIgnoringBatteryOptimizations(context)
        } finally {
            _hasCheckedSystemStatus.value = true
        }
    }

    fun refreshStatusAfterTransition() {
        viewModelScope.launch {
            delay(300)
            checkStatus()
        }
    }

    fun refreshBatteryOptimizationStatusAfterTransition() {
        viewModelScope.launch {
            delay(1200)
            _isIgnoringBatteryOptimizations.value = SystemCheckUtil.isIgnoringBatteryOptimizations(context)
        }
    }

    fun updateSelectedLocation(lat: Double, lng: Double) {
        selectedLocation = selectedLocation.copy(latitude = lat, longitude = lng)
        _isApplied.value = false
        viewModelScope.launch {
            settingsStore.setLastLocation(lat, lng)
        }
    }

    fun setTargetCoordinates(input: String) {
        val parts = input.trim().split(Regex("[,\\s]+"))
        val latitude = parts.getOrNull(0)?.toDoubleOrNull()
        val longitude = parts.getOrNull(1)?.toDoubleOrNull()
        if (parts.size != 2 || latitude == null || longitude == null ||
            !latitude.isFinite() || !longitude.isFinite() || latitude !in -90.0..90.0 || longitude !in -180.0..180.0
        ) {
            _messages.tryEmit(R.string.invalid_coordinates)
            return
        }
        updateSelectedLocation(latitude, longitude)
        emitCameraLocation(Location("coordinates").apply {
            this.latitude = latitude
            this.longitude = longitude
        })
    }

    fun searchPlace(query: String) {
        searchJob?.cancel()
        searchJob = null
        val generation = searchGeneration.incrementAndGet()
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) {
            _messages.tryEmit(R.string.search_place_empty)
            return
        }

        _isSearching.value = true
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                ensureActive()
                val location = searchPlaceOnNominatim(trimmedQuery)
                ensureActive()
                publishSearchResultIfLatest(generation, location, failed = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                publishSearchResultIfLatest(generation, location = null, failed = true)
            } finally {
                withContext(Dispatchers.Main) {
                    if (generation == searchGeneration.get()) _isSearching.value = false
                }
            }
        }
    }

    private suspend fun publishSearchResultIfLatest(
        generation: Long,
        location: Location?,
        failed: Boolean
    ) {
        withContext(Dispatchers.Main.immediate) {
            if (generation != searchGeneration.get()) return@withContext

            when {
                location != null -> {
                    emitCameraLocation(location)
                    _messages.tryEmit(R.string.search_result_shown)
                }
                failed -> _messages.tryEmit(R.string.search_place_failed)
                else -> _messages.tryEmit(R.string.search_place_not_found)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun centerMapOnCurrentLocation() {
        if (!_hasPermission.value) {
            _messages.tryEmit(R.string.location_permission_required)
            return
        }
        if (!_isGpsEnabled.value) {
            _messages.tryEmit(R.string.enable_gps_first)
            return
        }

        viewModelScope.launch {
            val isMocking = settingsStore.isMocking.first()
            if (isMocking) {
                val currentMockLocation = _currentLocation.value
                    ?: settingsStore.currentLocation.first()
                    ?: return@launch

                val mockedLocation = Location("mock").apply {
                    latitude = currentMockLocation.latitude
                    longitude = currentMockLocation.longitude
                    altitude = currentMockLocation.altitude
                }
                emitCameraLocation(mockedLocation)
                return@launch
            }

            val useFLP = settingsStore.useGooglePlayServices.first()
            requestCurrentLocationForCamera(useFLP = useFLP)
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestCurrentLocationForCamera(useFLP: Boolean) {
        if (useFLP) {
            val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)
            try {
                fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                    .addOnSuccessListener { location ->
                        if (location != null) {
                            applyLocatedPosition(
                                location,
                                successMessageRes = null,
                                updateSelectedTarget = false,
                                updateAltitudeFromLocation = false
                            )
                        } else {
                            applyBestLastKnownLocation(
                                emitFailureMessage = true,
                                successMessageRes = null,
                                updateSelectedTarget = false,
                                updateAltitudeFromLocation = false,
                                resumeMockAfterLocate = false
                            )
                        }
                    }
                    .addOnFailureListener {
                        applyBestLastKnownLocation(
                            emitFailureMessage = true,
                            successMessageRes = null,
                            updateSelectedTarget = false,
                            updateAltitudeFromLocation = false,
                            resumeMockAfterLocate = false
                        )
                    }
            } catch (_: SecurityException) {
                applyBestLastKnownLocation(
                    emitFailureMessage = true,
                    successMessageRes = null,
                    updateSelectedTarget = false,
                    updateAltitudeFromLocation = false,
                    resumeMockAfterLocate = false
                )
            }
            return
        }

        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            locationManager.getCurrentLocation(
                LocationManager.GPS_PROVIDER,
                null,
                context.mainExecutor
            ) { location ->
                if (location != null) {
                    applyLocatedPosition(
                        location,
                        successMessageRes = null,
                        updateSelectedTarget = false,
                        updateAltitudeFromLocation = false
                    )
                } else {
                    applyBestLastKnownLocation(
                        emitFailureMessage = true,
                        successMessageRes = null,
                        updateSelectedTarget = false,
                        updateAltitudeFromLocation = false,
                        resumeMockAfterLocate = false
                    )
                }
            }
        } catch (_: Exception) {
            applyBestLastKnownLocation(
                emitFailureMessage = true,
                successMessageRes = null,
                updateSelectedTarget = false,
                updateAltitudeFromLocation = false,
                resumeMockAfterLocate = false
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun locateFromLastKnownLocation(
        fusedLocationClient: com.google.android.gms.location.FusedLocationProviderClient? = null,
        emitFailureMessage: Boolean = true,
        @StringRes successMessageRes: Int? = null,
        updateSelectedTarget: Boolean = false,
        updateAltitudeFromLocation: Boolean = false,
        resumeMockAfterLocate: Boolean = false
    ) {
        fusedLocationClient?.lastLocation
            ?.addOnSuccessListener { location ->   
                if (location != null) {
                    applyLocatedPosition(location, successMessageRes, updateSelectedTarget, updateAltitudeFromLocation)
                    if (resumeMockAfterLocate) resumeMockAfterRefresh()
                } else {
                    applyBestLastKnownLocation(
                        emitFailureMessage,
                        successMessageRes,
                        updateSelectedTarget,
                        updateAltitudeFromLocation,
                        resumeMockAfterLocate
                    )
                }
            }
            ?.addOnFailureListener {
                applyBestLastKnownLocation(
                    emitFailureMessage,
                    successMessageRes,
                    updateSelectedTarget,
                    updateAltitudeFromLocation,
                    resumeMockAfterLocate
                )
            }
            ?: applyBestLastKnownLocation(
                emitFailureMessage,
                successMessageRes,
                updateSelectedTarget,
                updateAltitudeFromLocation,
                resumeMockAfterLocate
            )
    }

    @SuppressLint("MissingPermission")
    private fun applyBestLastKnownLocation(
        emitFailureMessage: Boolean = true,
        @StringRes successMessageRes: Int? = null,
        updateSelectedTarget: Boolean = false,
        updateAltitudeFromLocation: Boolean = false,
        resumeMockAfterLocate: Boolean = false
    ) {
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = locationManager.getProviders(true)
        var bestLocation: Location? = null

        for (provider in providers) {
            val location = try {
                locationManager.getLastKnownLocation(provider)
            } catch (e: SecurityException) {
                null
            } ?: continue

            if (bestLocation == null || location.accuracy < bestLocation.accuracy) {
                bestLocation = location
            }
        }

        if (bestLocation != null) {
            applyLocatedPosition(bestLocation, successMessageRes, updateSelectedTarget, updateAltitudeFromLocation)
            if (resumeMockAfterLocate) resumeMockAfterRefresh()
        } else if (emitFailureMessage) {
            _messages.tryEmit(R.string.unable_to_get_current_location)
            if (resumeMockAfterLocate) resumeMockAfterRefresh()
        }
    }

    private fun applyLocatedPosition(
        location: Location,
        @StringRes successMessageRes: Int? = null,
        updateSelectedTarget: Boolean = false,
        updateAltitudeFromLocation: Boolean = false
    ) {
        // Ignore real-location callbacks that were queued before mocking began;
        // they must not move the camera away from the active mock position.
        if (MockLocationRuntimeState.currentLocation.value != null) return

        emitCameraLocation(location)
        updateCurrentLocation(location)
        if (updateSelectedTarget) {
            updateSelectedLocation(location.latitude, location.longitude)
        }
        if (updateSelectedTarget || updateAltitudeFromLocation) {
            updateAltitude(location.altitude)
        }
        if (successMessageRes != null) {
            _messages.tryEmit(successMessageRes)
        }
    }

    private fun emitCameraLocation(location: Location) {
        _cameraLocations.tryEmit(location)
    }

    private suspend fun searchPlaceOnNominatim(query: String): Location? {
        val encodedQuery = URLEncoder.encode(query, Charsets.UTF_8.name())
        val url = URL(
            "https://nominatim.openstreetmap.org/search?q=$encodedQuery&format=jsonv2&limit=1"
        )
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 10000
            requestMethod = "GET"
            setRequestProperty(
                "User-Agent",
                "${context.packageName}/1.0 (Fake Location)"
            )
            setRequestProperty("Accept", "application/json")
            val systemLocale = LocaleManagerCompat.getSystemLocales(context).get(0)
                ?: java.util.Locale.getDefault()
            val searchLanguage = if (systemLocale.language.equals("zh", ignoreCase = true)) {
                "zh-TW"
            } else {
                systemLocale.toLanguageTag().ifBlank { "en" }
            }
            setRequestProperty("Accept-Language", searchLanguage)
        }
        return try {
            val response = readCancellableHttpResponse(connection)
            val firstPlace = JSONArray(response).optJSONObject(0) ?: return null
            val latitude = firstPlace.optString("lat").toDoubleOrNull() ?: return null
            val longitude = firstPlace.optString("lon").toDoubleOrNull() ?: return null
            Location("nominatim").apply {
                this.latitude = latitude
                this.longitude = longitude
            }
        } catch (e: Exception) {
            if (e is CancellationException || e is IOException || e is SecurityException) {
                throw e
            }
            throw IOException("Failed to search place", e)
        }
    }


    fun startMock() {
        if (!_isMockAppSet.value || !_hasPermission.value || !_isGpsEnabled.value || !_isIgnoringBatteryOptimizations.value || !_hasNotificationPermission.value) return
        
        val intent = Intent(context, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_START_MOCK
            putExtra(MockLocationService.EXTRA_LATITUDE, selectedLocation.latitude)
            putExtra(MockLocationService.EXTRA_LONGITUDE, selectedLocation.longitude)
            putExtra(MockLocationService.EXTRA_ALTITUDE, selectedLocation.altitude)
        }
        context.startForegroundService(intent)
        _isApplied.value = true
    }

    fun stopMock() {
        MockLocationRuntimeState.requestStop()
        val intent = Intent(context, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_STOP_MOCK
        }
        context.startService(intent)
        // Let the service atomically persist its final location and clear the
        // mocking flag. Writing the flag here could race that final snapshot.
        _isApplied.value = false
    }

    @SuppressLint("MissingPermission")
    private fun refreshRealLocationAfterMockStopped() {
        if (!_hasPermission.value || !_isGpsEnabled.value) return

        viewModelScope.launch {
            val updateAltitudeFromLocation = settingsStore.useRealAltitude.first()
            val useFLP = settingsStore.useGooglePlayServices.first()
            if (useFLP) {
                val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)
                try {
                    fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                        .addOnSuccessListener { location ->
                            if (location != null) {
                                applyLocatedPosition(
                                    location = location,
                                    successMessageRes = null,
                                    updateSelectedTarget = false,
                                    updateAltitudeFromLocation = updateAltitudeFromLocation
                                )
                            } else {
                                applyBestLastKnownLocation(
                                    emitFailureMessage = false,
                                    successMessageRes = null,
                                    updateSelectedTarget = false,
                                    updateAltitudeFromLocation = updateAltitudeFromLocation,
                                    resumeMockAfterLocate = false
                                )
                            }
                        }.addOnFailureListener {
                            applyBestLastKnownLocation(
                                emitFailureMessage = false,
                                successMessageRes = null,
                                updateSelectedTarget = false,
                                updateAltitudeFromLocation = updateAltitudeFromLocation,
                                resumeMockAfterLocate = false
                            )
                        }
                } catch (e: SecurityException) {
                    applyBestLastKnownLocation(
                        emitFailureMessage = false,
                        successMessageRes = null,
                        updateSelectedTarget = false,
                        updateAltitudeFromLocation = updateAltitudeFromLocation,
                        resumeMockAfterLocate = false
                    )
                }
            } else {
                val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                try {
                    locationManager.getCurrentLocation(
                        LocationManager.GPS_PROVIDER,
                        null,
                        context.mainExecutor
                    ) { location ->
                        if (location != null) {
                            applyLocatedPosition(
                                location = location,
                                successMessageRes = null,
                                updateSelectedTarget = false,
                                updateAltitudeFromLocation = updateAltitudeFromLocation
                            )
                        } else {
                            applyBestLastKnownLocation(
                                emitFailureMessage = false,
                                successMessageRes = null,
                                updateSelectedTarget = false,
                                updateAltitudeFromLocation = updateAltitudeFromLocation,
                                resumeMockAfterLocate = false
                            )
                        }
                    }
                } catch (e: Exception) {
                    applyBestLastKnownLocation(
                        emitFailureMessage = false,
                        successMessageRes = null,
                        updateSelectedTarget = false,
                        updateAltitudeFromLocation = updateAltitudeFromLocation,
                        resumeMockAfterLocate = false
                    )
                }
            }
        }
    }
}

internal suspend fun readCancellableHttpResponse(connection: HttpURLConnection): String {
    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { connection.disconnect() }
        try {
            val response = connection.inputStream.bufferedReader().use { it.readText() }
            if (continuation.isActive) {
                continuation.resume(response) { _, _, _ -> }
            }
        } catch (e: Exception) {
            if (continuation.isActive) continuation.resumeWith(Result.failure(e))
        } finally {
            connection.disconnect()
        }
    }
}

internal fun canAutoStart(
    autoStartEnabled: Boolean,
    initialLocationLoaded: Boolean,
    systemStatusChecked: Boolean,
    isApplied: Boolean,
    hasRuntimeMockLocation: Boolean,
    isStopRequested: Boolean,
    isMockAppSet: Boolean,
    hasPermission: Boolean,
    isGpsEnabled: Boolean = true,
    isIgnoringBatteryOptimizations: Boolean,
    hasNotificationPermission: Boolean
): Boolean = autoStartEnabled &&
    initialLocationLoaded &&
    systemStatusChecked &&
    !isApplied &&
    !hasRuntimeMockLocation &&
    !isStopRequested &&
    isMockAppSet &&
    hasPermission &&
    isGpsEnabled &&
    isIgnoringBatteryOptimizations &&
    hasNotificationPermission
