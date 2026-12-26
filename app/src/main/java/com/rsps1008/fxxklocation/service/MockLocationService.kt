package com.rsps1008.fxxklocation.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.rsps1008.fxxklocation.MainActivity
import com.rsps1008.fxxklocation.R
import com.rsps1008.fxxklocation.data.model.LocationData
import com.rsps1008.fxxklocation.data.state.MockLocationRuntimeState
import com.rsps1008.fxxklocation.data.store.CurrentLocationSnapshotPolicy
import com.rsps1008.fxxklocation.data.store.SettingsStore
import com.rsps1008.fxxklocation.location.MockLocationManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel

@Suppress("LogNotTimber")
class MockLocationService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val stopScopeJob = SupervisorJob()
    private val stopScope = CoroutineScope(Dispatchers.Main + stopScopeJob)
    private val providerDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val providerMutex = Mutex()
    private val cleanupScope = CoroutineScope(providerDispatcher + SupervisorJob())
    private lateinit var mockLocationManager: MockLocationManager
    private lateinit var settingsStore: SettingsStore
    private var mockJob: Job? = null
    private var stopJob: Job? = null
    private var latestMockLocation: LocationData? = null
    private var pendingCenter: LocationData? = null
    private val locationWakeup = Channel<Unit>(Channel.CONFLATED)
    private var notificationRemainingMinutes: Int? = null
    private var stopRequested = false
    private var stoppingStartId = 0
    @Volatile private var isPaused = false
    private var latestStartId = 0
    private val snapshotPolicy = CurrentLocationSnapshotPolicy(LOCATION_SNAPSHOT_INTERVAL_MILLIS)

    companion object {
        const val ACTION_START_MOCK = "ACTION_START_MOCK"
        const val ACTION_STOP_MOCK = "ACTION_STOP_MOCK"
        const val ACTION_PAUSE_MOCK = "ACTION_PAUSE_MOCK"
        const val ACTION_RESUME_MOCK = "ACTION_RESUME_MOCK"
        const val EXTRA_LATITUDE = "EXTRA_LATITUDE"
        const val EXTRA_LONGITUDE = "EXTRA_LONGITUDE"
        const val EXTRA_ALTITUDE = "EXTRA_ALTITUDE"
        private const val CHANNEL_ID = "MockLocationChannel"
        private const val NOTIFICATION_ID = 1
        private const val LOCATION_SNAPSHOT_INTERVAL_MILLIS = 30_000L
        private const val FIRST_FUSED_LOCATION_TIMEOUT_MILLIS = 5_000L
        private const val TAG = "MockLocationService"
    }

    override fun onCreate() {
        super.onCreate()
        mockLocationManager = MockLocationManager(this)
        settingsStore = SettingsStore(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        latestStartId = startId

        when (intent.action) {
            ACTION_STOP_MOCK -> {
                stopMocking(startId)
                return START_NOT_STICKY
            }
            ACTION_START_MOCK -> {
                try {
                    val notification = createNotification(notificationRemainingMinutes)
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                } catch (e: Exception) {
                    Log.e(TAG, "Unable to promote mock location service to foreground", e)
                    MockLocationRuntimeState.reportStartFailure()
                    stopMocking(startId)
                    return START_NOT_STICKY
                }

                val lat = intent.getDoubleExtra(EXTRA_LATITUDE, 0.0)
                val lng = intent.getDoubleExtra(EXTRA_LONGITUDE, 0.0)
                val alt = intent.getDoubleExtra(EXTRA_ALTITUDE, 0.0)
                startMocking(LocationData(lat, lng, alt))
            }
            ACTION_PAUSE_MOCK -> {
                isPaused = true
                enqueueProviderOperation("pause") {
                    mockLocationManager.stopMock()
                }
            }
            ACTION_RESUME_MOCK -> {
                isPaused = false
                locationWakeup.trySend(Unit)
                enqueueProviderOperation("resume") {
                    mockLocationManager.startMock()
                }
            }
        }
        return START_STICKY
    }

    private fun startMocking(initialCenter: LocationData) {
        if (mockJob?.isActive == true && !stopRequested && !isPaused) {
            pendingCenter = initialCenter
            locationWakeup.trySend(Unit)
            return
        }
        pendingCenter = null
        var center = initialCenter
        var currentPosition = initialCenter
        val driftConfigFlow = combine(
            settingsStore.enableDrift,
            settingsStore.driftRadius
        ) { enabled, radius ->
            DriftConfig(enabled, radius)
        }.distinctUntilChanged()

        mockJob?.cancel()
        isPaused = false
        stopRequested = false
        MockLocationRuntimeState.clearStopRequest()
        snapshotPolicy.reset()

        mockJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var startupComplete = false
            try {
                val useFusedMock = settingsStore.useGooglePlayServices.first()
                var driftConfig = driftConfigFlow.first()
                val firstLocation = pendingCenter ?: initialCenter
                pendingCenter = null
                center = firstLocation
                currentPosition = firstLocation
                val (androidDelivered, fusedDelivery) = runProviderOperation {
                    mockLocationManager.setUseFusedMock(useFusedMock)
                    val fusedDelivery = mockLocationManager.startMock()
                    mockLocationManager.updateMockLocation(firstLocation) to fusedDelivery
                }
                if (!androidDelivered &&
                    withTimeoutOrNull(FIRST_FUSED_LOCATION_TIMEOUT_MILLIS) { fusedDelivery.await() } != true
                ) {
                    Log.w(TAG, "No location provider accepted the initial mock location")
                    MockLocationRuntimeState.reportStartFailure()
                    stopMocking()
                    return@launch
                }

                latestMockLocation = firstLocation
                settingsStore.setIsMocking(true)
                MockLocationRuntimeState.update(firstLocation)
                MockLocationRuntimeState.finishStart()
                startupComplete = true
                persistCurrentLocationIfDue(firstLocation)

                supervisorScope {
                    launch {
                        try {
                            driftConfigFlow.collect { config ->
                                driftConfig = config
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Drift settings observation stopped", e)
                        }
                    }

                    // Auto-stop logic
                    launch {
                        try {
                            settingsStore.useGooglePlayServices.distinctUntilChanged().collect { enabled ->
                                runProviderOperation { mockLocationManager.setUseFusedMock(enabled) }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Fused Location setting observation stopped", e)
                        }
                    }

                    launch {
                        try {
                            combine(
                                settingsStore.enableAutoStop,
                                settingsStore.autoStopMinutes
                            ) { enabled, minutes -> enabled to minutes }
                                .distinctUntilChanged()
                                .collectLatest { (enabled, minutes) ->
                                    if (!enabled || minutes !in 1..1440) {
                                        updateNotification()
                                        return@collectLatest
                                    }
                                    for (remaining in minutes downTo 1) {
                                        updateNotification(remaining)
                                        delay(60L * 1000L)
                                    }
                                    stopMocking()
                                }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Auto-stop observation stopped", e)
                        }
                    }

                    // Dynamically update altitude if it's changed in Settings or via real-refresh while mocking
                    launch {
                        try {
                            settingsStore.lastAltitudeValue
                                .distinctUntilChanged()
                                .collect { alt ->
                                    center = center.copy(altitude = alt)
                                    currentPosition = currentPosition.copy(altitude = alt)
                                    pendingCenter = pendingCenter?.copy(altitude = alt)
                                }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Altitude observation stopped", e)
                        }
                    }

                    while (true) {
                        withTimeoutOrNull(2000) { locationWakeup.receive() }
                        pendingCenter?.let { updated ->
                            center = updated
                            currentPosition = updated
                            pendingCenter = null
                        }
                        if (isPaused) {
                            continue
                        }
                        val anchor = center
                        val previous = currentPosition
                        val enabled = driftConfig.enabled
                        val radius = driftConfig.radius
                        val calculatedLocation = if (enabled) {
                            withContext(Dispatchers.Default) {
                                mockLocationManager.generateRandomWalkLocation(anchor, previous, radius)
                            }
                        } else {
                            anchor
                        }
                        if (pendingCenter != null || isPaused) continue
                        val locationToMock = preserveUpdatedAltitude(calculatedLocation, previous, currentPosition)
                        currentPosition = locationToMock
                        runProviderOperation {
                            mockLocationManager.updateMockLocation(locationToMock)
                        }
                        latestMockLocation = locationToMock
                        MockLocationRuntimeState.update(locationToMock)
                        persistCurrentLocationIfDue(locationToMock)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Mock location loop stopped unexpectedly", e)
                if (!startupComplete) MockLocationRuntimeState.reportStartFailure()
                stopMocking()
            }
        }
    }

    private fun stopMocking(stopStartId: Int = latestStartId) {
        stoppingStartId = stopStartId
        if (stopRequested) return
        stopRequested = true
        notificationRemainingMinutes = null
        mockJob?.cancel()
        MockLocationRuntimeState.requestStop()
        val finalLocation = latestMockLocation
        latestMockLocation = null
        stopJob = stopScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                providerMutex.withLock {
                    withContext(providerDispatcher) {
                        mockLocationManager.stopMock()
                    }
                    try {
                        settingsStore.setCurrentLocationAndStopMocking(finalLocation)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to persist the final mock location", e)
                        try {
                            settingsStore.setIsMocking(false)
                        } catch (fallbackError: CancellationException) {
                            throw fallbackError
                        } catch (fallbackError: Exception) {
                            Log.e(TAG, "Failed to clear the mocking state after persistence failure", fallbackError)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop the mock location provider", e)
                try {
                    settingsStore.setIsMocking(false)
                } catch (fallbackError: CancellationException) {
                    throw fallbackError
                } catch (fallbackError: Exception) {
                    Log.e(TAG, "Failed to clear the mocking state after persistence failure", fallbackError)
                }
            }
            // The stop transaction (or its fallback) has completed. A new
            // ViewModel may now evaluate auto-start again.
            if (stopRequested) {
                stopSelfResult(stoppingStartId)
                MockLocationRuntimeState.clear()
                MockLocationRuntimeState.finishStart()
                MockLocationRuntimeState.clearStopRequest()
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private suspend fun persistCurrentLocationIfDue(location: LocationData) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!snapshotPolicy.shouldPersist(now)) return

        try {
            settingsStore.setCurrentLocation(location)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist a mock location snapshot", e)
        }
        // Throttle failed attempts too, so a persistent DataStore error does
        // not turn the two-second mock loop into repeated I/O and logging.
        snapshotPolicy.markAttempted(now)
    }

    private fun enqueueProviderOperation(name: String, operation: () -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                runProviderOperation(operation)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Provider operation failed: $name", e)
            }
        }
    }

    private suspend fun <T> runProviderOperation(operation: () -> T): T =
        providerMutex.withLock {
            withContext(providerDispatcher) {
                operation()
            }
        }

    private fun createNotification(remainingMinutes: Int? = null): Notification {
        val stopIntent = Intent(this, MockLocationService::class.java).apply {
            action = ACTION_STOP_MOCK
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val mainIntent = Intent(this, MainActivity::class.java)
        val mainPendingIntent = PendingIntent.getActivity(
            this, 0, mainIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (remainingMinutes != null) {
            getString(R.string.notification_text_auto_stop, remainingMinutes)
        } else {
            getString(R.string.notification_text)
        }

        // 取得 App 圖示作為大圖標
        //val appIcon = android.graphics.BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_stat_name)
            //.setLargeIcon(appIcon)
            .setContentIntent(mainPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.stop), stopPendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(remainingMinutes: Int? = null) {
        notificationRemainingMinutes = remainingMinutes
        val notification = createNotification(remainingMinutes)
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        mockJob?.cancel()
        scope.cancel()
        MockLocationRuntimeState.clear()
        MockLocationRuntimeState.finishStart()
        val activeStopJob = stopJob
        if (activeStopJob?.isActive == true) {
            activeStopJob.invokeOnCompletion {
                stopScopeJob.cancel()
            }
        } else {
            stopScopeJob.cancel()
        }
        cleanupScope.launch {
            try {
                providerMutex.withLock {
                    mockLocationManager.stopMock()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Provider cleanup failed while destroying service", e)
            } finally {
                cleanupScope.cancel()
            }
        }
        super.onDestroy()
    }

    private data class DriftConfig(
        val enabled: Boolean = false,
        val radius: Double = 10.0
    )
}

// Only discard the calculated altitude if settings changed the position while drift was suspended.
internal fun preserveUpdatedAltitude(calculated: LocationData, previous: LocationData, current: LocationData) =
    if (current === previous) calculated else calculated.copy(altitude = current.altitude)
