package com.wearosios.companion

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.wearosios.companion.ancs.AncsClient
import com.wearosios.companion.ancs.AncsNotification
import com.wearosios.companion.ancs.NotificationCategory
import com.wearosios.companion.ancs.NotificationEvent
import com.wearosios.companion.ble.CentralManager
import com.wearosios.companion.data.AncsState
import com.wearosios.companion.data.HealthAcknowledgement
import com.wearosios.companion.data.WatchHealthState
import com.wearosios.companion.health.HealthServicesManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import wearosios.HealthData
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.floor
import org.json.JSONArray
import org.json.JSONObject

class BridgeService : Service(), AncsClient.Listener {

    companion object {
        private const val TAG = "BridgeService"
        private const val CHANNEL_ID = "wearos_bridge_connection"
        private const val NOTIFICATION_ID = 1001
        private const val IPHONE_CHANNEL_ID = "iphone_notifications"
        private const val STATUS_GROUP = "bridge_status"
        private const val ACTION_IPHONE_NOTIFICATION_ACTION =
            "com.wearosios.companion.action.IPHONE_NOTIFICATION_ACTION"
        private const val EXTRA_ANCS_UID = "ancs_uid"
        private const val EXTRA_POSITIVE = "positive"
        // ANCS EventFlags (Apple Notification Center Service spec).
        private const val ANCS_FLAG_SILENT = 1 shl 0
        private const val ANCS_FLAG_PRE_EXISTING = 1 shl 2
        private const val PREFS_NAME = "wearos_bridge_sync"
        private const val PREF_LAST_IPHONE_ADDRESS = "last_iphone_address"
        private const val IPHONE_ADVERTISED_NAME = "WearOS Bridge"
        private const val ANCS_RETRY_INTERVAL_MS = 20_000L
        private val CUMULATIVE_METRIC_KEYS = listOf("steps", "calories", "distance", "floors")
        private const val SLEEP_START_KEY = "sleep_started_at"
        private const val SLEEP_QUEUE_KEY = "sleep_sessions_pending"
        private const val LAST_SLEEP_MINUTES_KEY = "sleep_last_minutes"
        // Ignore brief dozes and implausible spans (missed wake-up events).
        private const val MIN_SLEEP_MILLIS = 20 * 60_000L
        private const val MAX_SLEEP_MILLIS = 18 * 60 * 60_000L
        // The iPhone rejects health events older than 30 days.
        private const val MAX_SLEEP_AGE_MILLIS = 29L * 24 * 60 * 60_000L
    }

    private data class PendingHealthEvent(
        val key: String,
        val syncID: String,
        val eventType: HealthData.HealthEvent.EventType,
        val value: Double,
        val targetValue: Double,
        val startTimestampMillis: Long,
        val endTimestampMillis: Long,
        val timestampMillis: Long
    )

    inner class LocalBinder : Binder() {
        fun getService(): BridgeService = this@BridgeService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var centralManager: CentralManager
    private lateinit var ancsClient: AncsClient
    private lateinit var healthServicesManager: HealthServicesManager

    private val _notifications = MutableStateFlow<List<AncsNotification>>(emptyList())
    val notifications: StateFlow<List<AncsNotification>> = _notifications.asStateFlow()

    private val _ancsState = MutableStateFlow(AncsState())
    val ancsState: StateFlow<AncsState> = _ancsState.asStateFlow()

    private val _healthState = MutableStateFlow(WatchHealthState())
    val healthState: StateFlow<WatchHealthState> = _healthState.asStateFlow()

    private val _connectionStatus = MutableStateFlow("Starting bridge...")
    val connectionStatus: StateFlow<String> = _connectionStatus.asStateFlow()

    val connectionState get() = centralManager.connectionState
    val isScanning get() = centralManager.isScanning
    val mediaState get() = centralManager.mediaState
    val callState get() = centralManager.callState
    val contactSyncState get() = centralManager.contactSyncState
    val appIcons get() = centralManager.appIcons

    private var connectionAttemptInProgress = false
    // Touched from the main thread and from ANCS Bluetooth callback threads.
    private val mirroredNotificationIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    // Alternate between connecting straight to the remembered iPhone and scanning.
    // A backgrounded iOS app's advertisement hides its service UUID from non-Apple
    // scanners, but iOS still accepts connections to the app's GATT service.
    private var tryDirectNext = true
    private var lastHeartRateSent = 0.0
    private var lastHeartRateTimestamp = 0L
    private var pendingAncsAddress: String? = null
    private var lastAncsAttemptMillis = 0L
    private val healthEventsSentThisSession = mutableSetOf<String>()
    private var healthMonitoringStarted = false
    private val reconnectRunnable = Runnable {
        if (!centralManager.isReady() && !connectionAttemptInProgress) startDiscovery()
    }

    private val bondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            } ?: return
            if (device.address != pendingAncsAddress) return

            when (device.bondState) {
                BluetoothDevice.BOND_BONDED -> {
                    _connectionStatus.value = "Paired, enabling notifications..."
                    centralManager.resumeAfterBond(device.address)
                    connectAncsIfNeeded(force = true)
                }
                BluetoothDevice.BOND_NONE -> {
                    _ancsState.value = AncsState(false, "Bluetooth pairing was not completed")
                    centralManager.sendSystemShareStatus(false)
                    centralManager.disconnect()
                    connectionAttemptInProgress = false
                    scheduleReconnect()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        updateForegroundService("Starting bridge", includeHealth = false)

        centralManager = CentralManager(this)
        ancsClient = AncsClient(this).also { it.listener = this }
        healthServicesManager = HealthServicesManager(this)
        healthServicesManager.onSleepStateChanged = { asleep, changedAt ->
            handler.post { handleSleepStateChange(asleep, changedAt) }
        }
        restoreSleepState()
        // Bond broadcasts come from the Bluetooth stack's own UID, not the system, so a
        // non-exported receiver never sees them on API 33+ and pairing would hang in AwaitingBond.
        // The action is a protected broadcast, so exporting adds no attack surface.
        ContextCompat.registerReceiver(
            this,
            bondStateReceiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED
        )
        observeBridgeState()
        startHealthMonitoringIfAllowed()
        startDiscovery()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_IPHONE_NOTIFICATION_ACTION && ::ancsClient.isInitialized) {
            val uid = intent.getIntExtra(EXTRA_ANCS_UID, -1)
            if (uid >= 0) {
                val positive = intent.getBooleanExtra(EXTRA_POSITIVE, true)
                if (!ancsClient.performAction(uid, positive)) {
                    Log.w(TAG, "iPhone notification action failed for uid=$uid")
                }
                cancelMirroredNotification(uid)
            }
        }
        if (::healthServicesManager.isInitialized) startHealthMonitoringIfAllowed()
        if (::centralManager.isInitialized && !centralManager.isReady() &&
            !centralManager.isScanning.value && !connectionAttemptInProgress
        ) {
            startDiscovery()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        cancelAllMirroredNotifications()
        if (::healthServicesManager.isInitialized && healthMonitoringStarted) {
            healthServicesManager.stopMonitoring()
        }
        if (::ancsClient.isInitialized) ancsClient.disconnect()
        if (::centralManager.isInitialized) centralManager.disconnect()
        unregisterReceiver(bondStateReceiver)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onAvailabilityChanged(enabled: Boolean, reason: String?) {
        Log.d(TAG, "iPhone notification sharing enabled=$enabled reason=$reason")
        _ancsState.value = AncsState(
            enabled = enabled,
            reason = reason ?: if (enabled) "iPhone notifications are available" else "Notification sharing unavailable"
        )
        if (::centralManager.isInitialized) centralManager.sendSystemShareStatus(enabled)
        // iOS re-sends every current notification (flagged pre-existing) after
        // re-subscribing, so clearing here keeps the watch from showing stale ones.
        if (!enabled) cancelAllMirroredNotifications()
    }

    override fun onNotification(notification: AncsNotification) {
        val current = _notifications.value.toMutableList()
        val existing = current.indexOfFirst { it.uid == notification.uid }
        if (existing >= 0) current[existing] = notification else current.add(0, notification)
        _notifications.value = current.take(30)

        val appName = notification.appIdentifier.substringAfterLast('.').ifBlank { "iPhone" }
        postMirroredNotification(notification, appName)
        centralManager.sendNotificationHistory(
            uid = notification.uid,
            appBundleId = notification.appIdentifier,
            appName = appName,
            title = notification.title,
            message = notification.message,
            category = notification.category.name.lowercase(),
            timestamp = System.currentTimeMillis()
        )
        if (notification.appIdentifier.isNotBlank()) centralManager.requestIcon(notification.appIdentifier)
    }

    override fun onNotificationRemoved(uid: Int) {
        _notifications.value = _notifications.value.filterNot { it.uid == uid }
        cancelMirroredNotification(uid)
        centralManager.sendNotificationRemoved(uid)
    }

    fun retryConnection() {
        if (centralManager.isReady()) {
            centralManager.ping()
            return
        }
        connectionAttemptInProgress = false
        startDiscovery()
    }

    fun syncNow() {
        if (!centralManager.isReady()) {
            _healthState.value = _healthState.value.copy(status = "Connect to iPhone first")
            return
        }
        syncAllHealthMetrics()
        centralManager.requestContactSync()
    }

    fun performNotificationAction(uid: Int, positive: Boolean) {
        ancsClient.performAction(uid, positive)
    }

    fun sendMediaCommand(command: String) {
        centralManager.sendMediaCommand(command)
    }

    private fun startDiscovery() {
        if (!hasBluetoothPermissions()) {
            _connectionStatus.value = "Bluetooth permission required"
            return
        }
        handler.removeCallbacks(reconnectRunnable)

        val savedAddress = savedIphoneAddress()
        if (tryDirectNext && savedAddress != null && !connectionAttemptInProgress && !centralManager.isReady()) {
            tryDirectNext = false
            Log.d(TAG, "Reconnecting directly to remembered iPhone")
            connectToIphone(savedAddress, "iPhone")
            return
        }
        tryDirectNext = true
        _connectionStatus.value = "Looking for iPhone..."
        centralManager.startScanning()
    }

    /**
     * Connects the ANCS client to the iPhone unless it's already working or was tried
     * very recently, so a working notification connection is never torn down.
     */
    private fun connectAncsIfNeeded(force: Boolean = false) {
        if (!::ancsClient.isInitialized) return
        if (_ancsState.value.enabled) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastAncsAttemptMillis < ANCS_RETRY_INTERVAL_MS) return
        val address = pendingAncsAddress ?: savedIphoneAddress() ?: return
        val device = getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address) ?: return
        if (device.bondState != BluetoothDevice.BOND_BONDED) return
        lastAncsAttemptMillis = now
        Log.d(TAG, "Connecting to iPhone notification service")
        ancsClient.connect(device)
    }

    private fun savedIphoneAddress(): String? {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return null
        val saved = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_LAST_IPHONE_ADDRESS, null)
        // Only reconnect directly to an iPhone that is still paired.
        if (saved != null && BluetoothAdapter.checkBluetoothAddress(saved) &&
            adapter.getRemoteDevice(saved).bondState == BluetoothDevice.BOND_BONDED
        ) {
            return saved
        }
        // Nothing remembered yet: fall back to the paired device that was bonded
        // from the iPhone app's advertisement (it carries the app's local name).
        return adapter.bondedDevices
            ?.firstOrNull { it.name == IPHONE_ADVERTISED_NAME }
            ?.address
    }

    private fun rememberIphoneAddress(address: String) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_LAST_IPHONE_ADDRESS, address)
            .apply()
    }

    private fun connectToIphone(address: String, name: String) {
        connectionAttemptInProgress = true
        _connectionStatus.value = "Connecting to $name..."
        centralManager.connectToDevice(address)
        val bluetoothDevice = getSystemService(BluetoothManager::class.java)
            .adapter
            .getRemoteDevice(address)
        pendingAncsAddress = address
        // ANCS is started once this bridge attempt settles (see connectAncsIfNeeded):
        // running both GATT clients' discovery and descriptor writes at the same time
        // made operations fail as busy.
        if (bluetoothDevice.bondState != BluetoothDevice.BOND_BONDED) {
            _connectionStatus.value = "Confirm Bluetooth pairing on iPhone"
            if (!bluetoothDevice.createBond()) {
                _ancsState.value = AncsState(false, "Could not start Bluetooth pairing")
            }
        }
    }

    private fun scheduleReconnect(delayMillis: Long = 3_000) {
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delayMillis)
    }

    private fun observeBridgeState() {
        serviceScope.launch {
            centralManager.discoveredDevices.collect { devices ->
                val device = devices.firstOrNull() ?: return@collect
                if (connectionAttemptInProgress || centralManager.isReady()) return@collect
                connectToIphone(device.address, device.name ?: "iPhone")
            }
        }

        serviceScope.launch {
            centralManager.connectionState.collect { state ->
                val status = when (state) {
                    CentralManager.ConnectionState.Disconnected -> "Disconnected"
                    CentralManager.ConnectionState.Connecting -> "Connecting..."
                    CentralManager.ConnectionState.Connected -> "Connected, checking services..."
                    CentralManager.ConnectionState.AwaitingBond -> "Waiting for Bluetooth pairing..."
                    CentralManager.ConnectionState.PerformingKeyExchange -> "Securing connection..."
                    CentralManager.ConnectionState.Ready -> "Connected securely"
                    is CentralManager.ConnectionState.Error -> friendlyError(state.message)
                }
                _connectionStatus.value = status
                updateStatusNotification(status)

                when (state) {
                    CentralManager.ConnectionState.Ready -> {
                        handler.removeCallbacks(reconnectRunnable)
                        connectionAttemptInProgress = false
                        tryDirectNext = true
                        pendingAncsAddress?.let(::rememberIphoneAddress)
                        connectAncsIfNeeded()
                        centralManager.sendSystemShareStatus(_ancsState.value.enabled)
                        syncAllHealthMetrics()
                    }
                    CentralManager.ConnectionState.Disconnected,
                    is CentralManager.ConnectionState.Error -> {
                        connectionAttemptInProgress = false
                        healthEventsSentThisSession.clear()
                        // Notification sharing works even when the iPhone app isn't running.
                        connectAncsIfNeeded()
                        scheduleReconnect()
                    }
                    else -> Unit
                }
            }
        }

        serviceScope.launch {
            centralManager.isScanning.collect { scanning ->
                if (!scanning && !centralManager.isReady() && !connectionAttemptInProgress) {
                    scheduleReconnect(5_000)
                }
            }
        }

        serviceScope.launch {
            healthServicesManager.stepsFlow.collect { value ->
                _healthState.value = _healthState.value.copy(steps = value)
                syncCumulativeMetric("steps", value, HealthData.HealthEvent.EventType.STEP_COUNT)
            }
        }
        serviceScope.launch {
            healthServicesManager.caloriesFlow.collect { value ->
                _healthState.value = _healthState.value.copy(calories = value)
                syncCumulativeMetric("calories", value, HealthData.HealthEvent.EventType.CALORIES)
            }
        }
        serviceScope.launch {
            healthServicesManager.distanceFlow.collect { value ->
                _healthState.value = _healthState.value.copy(distanceMeters = value)
                syncCumulativeMetric("distance", value, HealthData.HealthEvent.EventType.DISTANCE)
            }
        }
        serviceScope.launch {
            healthServicesManager.floorsFlow.collect { value ->
                // Floors arrive as fractions; only whole floors go to Apple Health.
                val floors = floor(value)
                _healthState.value = _healthState.value.copy(floors = floors)
                syncCumulativeMetric("floors", floors, HealthData.HealthEvent.EventType.FLIGHTS_CLIMBED)
            }
        }
        serviceScope.launch {
            healthServicesManager.heartRateFlow.collect { value ->
                _healthState.value = _healthState.value.copy(heartRate = value)
                syncHeartRate(value)
            }
        }
        serviceScope.launch {
            centralManager.healthImportStatus.collect { status ->
                _healthState.value = _healthState.value.copy(status = status)
            }
        }
        serviceScope.launch {
            centralManager.healthAcknowledgement.collect(::handleHealthAcknowledgement)
        }
    }

    private fun syncAllHealthMetrics() {
        val state = _healthState.value
        syncCumulativeMetric("steps", state.steps, HealthData.HealthEvent.EventType.STEP_COUNT)
        syncCumulativeMetric("calories", state.calories, HealthData.HealthEvent.EventType.CALORIES)
        syncCumulativeMetric("distance", state.distanceMeters, HealthData.HealthEvent.EventType.DISTANCE)
        syncCumulativeMetric("floors", state.floors, HealthData.HealthEvent.EventType.FLIGHTS_CLIMBED)
        syncHeartRate(state.heartRate, force = true)
        sendPendingSleepSessions()
    }

    private fun syncCumulativeMetric(
        key: String,
        currentValue: Double,
        eventType: HealthData.HealthEvent.EventType
    ) {
        if (!centralManager.isReady()) return
        val preferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        loadPendingHealthEvent(preferences, key)?.let { pending ->
            sendPendingHealthEvent(pending)
            return
        }
        if (currentValue <= 0) return

        val today = LocalDate.now().toString()
        if (preferences.getString("sync_day", null) != today) {
            val editor = preferences.edit().putString("sync_day", today)
            CUMULATIVE_METRIC_KEYS.forEach { metricKey ->
                editor.remove("${metricKey}_value")
                editor.remove("${metricKey}_timestamp")
            }
            editor.apply()
        }

        val previous = preferences.getString("${key}_value", null)?.toDoubleOrNull() ?: 0.0
        val delta = if (currentValue >= previous) currentValue - previous else currentValue
        if (delta <= 0) return

        val now = System.currentTimeMillis()
        val start = preferences.getLong("${key}_timestamp", startOfTodayMillis())
        val pending = PendingHealthEvent(
            key = key,
            syncID = UUID.randomUUID().toString(),
            eventType = eventType,
            value = delta,
            targetValue = currentValue,
            startTimestampMillis = start,
            endTimestampMillis = now,
            timestampMillis = now
        )
        persistPendingHealthEvent(preferences, pending)
        sendPendingHealthEvent(pending)
    }

    private fun syncHeartRate(value: Double, force: Boolean = false) {
        if (!centralManager.isReady() || value !in 20.0..240.0) return
        val now = System.currentTimeMillis()
        if (!force && abs(value - lastHeartRateSent) < 1 && now - lastHeartRateTimestamp < 60_000) return
        if (centralManager.sendHealthEvent(
                HealthData.HealthEvent.EventType.HEART_RATE,
                value,
                now,
                now,
                now,
                UUID.randomUUID().toString()
            )
        ) {
            lastHeartRateSent = value
            lastHeartRateTimestamp = now
            _healthState.value = _healthState.value.copy(status = "Sent to iPhone")
        }
    }

    private fun sendPendingHealthEvent(pending: PendingHealthEvent) {
        if (!centralManager.isReady() || pending.syncID in healthEventsSentThisSession) return
        if (centralManager.sendHealthEvent(
                type = pending.eventType,
                value = pending.value,
                startTimestampMillis = pending.startTimestampMillis,
                endTimestampMillis = pending.endTimestampMillis,
                timestampMillis = pending.timestampMillis,
                syncID = pending.syncID
            )
        ) {
            healthEventsSentThisSession.add(pending.syncID)
            _healthState.value = _healthState.value.copy(status = "Waiting for Apple Health")
        }
    }

    private fun handleHealthAcknowledgement(acknowledgement: HealthAcknowledgement) {
        if (acknowledgement.syncID.isBlank()) return
        if (handleSleepAcknowledgement(acknowledgement)) return
        val preferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pending = CUMULATIVE_METRIC_KEYS.firstNotNullOfOrNull { key ->
            loadPendingHealthEvent(preferences, key)?.takeIf { it.syncID == acknowledgement.syncID }
        } ?: return

        healthEventsSentThisSession.remove(pending.syncID)
        clearPendingHealthEvent(preferences, pending.key)
        if (!acknowledgement.success) {
            _healthState.value = _healthState.value.copy(
                status = acknowledgement.message.ifBlank { "Apple Health import failed" }
            )
            return
        }

        preferences.edit()
            .putString("${pending.key}_value", pending.targetValue.toString())
            .putLong("${pending.key}_timestamp", pending.endTimestampMillis)
            .apply()
        _healthState.value = _healthState.value.copy(status = "Saved to Apple Health")
        syncCurrentCumulativeMetric(pending.key)
    }

    private fun syncCurrentCumulativeMetric(key: String) {
        val state = _healthState.value
        when (key) {
            "steps" -> syncCumulativeMetric(key, state.steps, HealthData.HealthEvent.EventType.STEP_COUNT)
            "calories" -> syncCumulativeMetric(key, state.calories, HealthData.HealthEvent.EventType.CALORIES)
            "distance" -> syncCumulativeMetric(key, state.distanceMeters, HealthData.HealthEvent.EventType.DISTANCE)
            "floors" -> syncCumulativeMetric(key, state.floors, HealthData.HealthEvent.EventType.FLIGHTS_CLIMBED)
        }
    }

    // region Sleep
    // Health Services reports asleep/awake transitions. A completed sleep is queued on the
    // watch (it may end while the iPhone app is suspended) and sent until Apple Health
    // confirms it. All of this runs on the main thread.

    private fun restoreSleepState() {
        val preferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _healthState.value = _healthState.value.copy(
            isAsleep = preferences.getLong(SLEEP_START_KEY, 0L) > 0L,
            lastSleepMinutes = preferences.getLong(LAST_SLEEP_MINUTES_KEY, 0L)
        )
    }

    private fun handleSleepStateChange(asleep: Boolean, changedAtMillis: Long) {
        val preferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val changedAt = changedAtMillis.coerceAtMost(now)
        val sleepStart = preferences.getLong(SLEEP_START_KEY, 0L)

        if (asleep) {
            // Keep the earliest start if the state is re-reported during the same sleep.
            if (sleepStart == 0L || changedAt < sleepStart) {
                preferences.edit().putLong(SLEEP_START_KEY, changedAt).apply()
            }
            _healthState.value = _healthState.value.copy(isAsleep = true)
            return
        }

        _healthState.value = _healthState.value.copy(isAsleep = false)
        if (sleepStart == 0L) return
        preferences.edit().remove(SLEEP_START_KEY).apply()

        val duration = changedAt - sleepStart
        if (duration !in MIN_SLEEP_MILLIS..MAX_SLEEP_MILLIS) {
            Log.d(TAG, "Ignoring sleep of ${duration / 60_000} min")
            return
        }
        val minutes = duration / 60_000
        Log.d(TAG, "Sleep finished: $minutes min")
        preferences.edit().putLong(LAST_SLEEP_MINUTES_KEY, minutes).apply()
        _healthState.value = _healthState.value.copy(lastSleepMinutes = minutes)

        val queue = loadSleepQueue(preferences)
        queue.put(
            JSONObject()
                .put("id", UUID.randomUUID().toString())
                .put("start", sleepStart)
                .put("end", changedAt)
        )
        saveSleepQueue(preferences, queue)
        sendPendingSleepSessions()
    }

    private fun sendPendingSleepSessions() {
        if (!::centralManager.isInitialized || !centralManager.isReady()) return
        val preferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val queue = loadSleepQueue(preferences)
        val now = System.currentTimeMillis()
        val kept = JSONArray()
        for (index in 0 until queue.length()) {
            val session = queue.optJSONObject(index) ?: continue
            val id = session.optString("id")
            val start = session.optLong("start")
            val end = session.optLong("end")
            if (id.isBlank() || end <= start || now - end > MAX_SLEEP_AGE_MILLIS) continue
            kept.put(session)
            if (id in healthEventsSentThisSession) continue
            if (centralManager.sendHealthEvent(
                    type = HealthData.HealthEvent.EventType.SLEEP_ENDED,
                    value = (end - start) / 60_000.0,
                    startTimestampMillis = start,
                    endTimestampMillis = end,
                    timestampMillis = end,
                    syncID = id
                )
            ) {
                healthEventsSentThisSession.add(id)
            }
        }
        if (kept.length() != queue.length()) saveSleepQueue(preferences, kept)
    }

    /** Returns true if [acknowledgement] was for a queued sleep session. */
    private fun handleSleepAcknowledgement(acknowledgement: HealthAcknowledgement): Boolean {
        val preferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val queue = loadSleepQueue(preferences)
        val remaining = JSONArray()
        var matched = false
        for (index in 0 until queue.length()) {
            val session = queue.optJSONObject(index) ?: continue
            if (session.optString("id") == acknowledgement.syncID) matched = true else remaining.put(session)
        }
        if (!matched) return false

        healthEventsSentThisSession.remove(acknowledgement.syncID)
        if (acknowledgement.success) {
            saveSleepQueue(preferences, remaining)
            _healthState.value = _healthState.value.copy(status = "Sleep saved to Apple Health")
        } else {
            // Kept in the queue and retried on the next connection (for example once
            // Apple Health sleep access is granted).
            _healthState.value = _healthState.value.copy(
                status = acknowledgement.message.ifBlank { "Apple Health sleep import failed" }
            )
        }
        return true
    }

    private fun loadSleepQueue(preferences: android.content.SharedPreferences): JSONArray =
        runCatching { JSONArray(preferences.getString(SLEEP_QUEUE_KEY, "[]")) }.getOrDefault(JSONArray())

    private fun saveSleepQueue(preferences: android.content.SharedPreferences, queue: JSONArray) {
        preferences.edit().putString(SLEEP_QUEUE_KEY, queue.toString()).commit()
    }
    // endregion

    private fun persistPendingHealthEvent(
        preferences: android.content.SharedPreferences,
        pending: PendingHealthEvent
    ) {
        val prefix = "${pending.key}_pending_"
        preferences.edit()
            .putString("${prefix}id", pending.syncID)
            .putString("${prefix}type", pending.eventType.name)
            .putString("${prefix}value", pending.value.toString())
            .putString("${prefix}target", pending.targetValue.toString())
            .putLong("${prefix}start", pending.startTimestampMillis)
            .putLong("${prefix}end", pending.endTimestampMillis)
            .putLong("${prefix}timestamp", pending.timestampMillis)
            .commit()
    }

    private fun loadPendingHealthEvent(
        preferences: android.content.SharedPreferences,
        key: String
    ): PendingHealthEvent? {
        val prefix = "${key}_pending_"
        val syncID = preferences.getString("${prefix}id", null) ?: return null
        val eventType = runCatching {
            HealthData.HealthEvent.EventType.valueOf(
                preferences.getString("${prefix}type", null) ?: return null
            )
        }.getOrNull() ?: run {
            clearPendingHealthEvent(preferences, key)
            return null
        }
        val value = preferences.getString("${prefix}value", null)?.toDoubleOrNull() ?: return null
        val target = preferences.getString("${prefix}target", null)?.toDoubleOrNull() ?: return null
        return PendingHealthEvent(
            key = key,
            syncID = syncID,
            eventType = eventType,
            value = value,
            targetValue = target,
            startTimestampMillis = preferences.getLong("${prefix}start", startOfTodayMillis()),
            endTimestampMillis = preferences.getLong("${prefix}end", System.currentTimeMillis()),
            timestampMillis = preferences.getLong("${prefix}timestamp", System.currentTimeMillis())
        )
    }

    private fun clearPendingHealthEvent(
        preferences: android.content.SharedPreferences,
        key: String
    ) {
        val prefix = "${key}_pending_"
        preferences.edit()
            .remove("${prefix}id")
            .remove("${prefix}type")
            .remove("${prefix}value")
            .remove("${prefix}target")
            .remove("${prefix}start")
            .remove("${prefix}end")
            .remove("${prefix}timestamp")
            .apply()
    }

    private fun startOfTodayMillis(): Long {
        return LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    private fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasSensorPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun startHealthMonitoringIfAllowed() {
        if (healthMonitoringStarted && !hasSensorPermissions()) {
            healthServicesManager.stopMonitoring()
            healthMonitoringStarted = false
            updateForegroundService(_connectionStatus.value, includeHealth = false)
        }
        if (!healthMonitoringStarted && hasSensorPermissions()) {
            try {
                updateForegroundService(_connectionStatus.value, includeHealth = true)
            } catch (e: RuntimeException) {
                // E.g. started at boot and the system refuses the health type; keep
                // the Bluetooth bridge running and retry when the app is next opened.
                Log.w(TAG, "Health foreground type not allowed right now", e)
                return
            }
            healthServicesManager.startMonitoring()
            healthMonitoringStarted = true
        } else if (!healthMonitoringStarted) {
            _healthState.value = _healthState.value.copy(status = "Sensor permission required")
        }
    }

    private fun updateForegroundService(status: String, includeHealth: Boolean) {
        var serviceTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (includeHealth && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            serviceTypes = serviceTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildStatusNotification(status),
            serviceTypes
        )
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "iPhone bridge", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Keeps the iPhone bridge connected"
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                IPHONE_CHANNEL_ID,
                "iPhone notifications",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifications mirrored from your iPhone"
                enableVibration(true)
            }
        )
    }

    /** Notification IDs for mirrored iPhone notifications, kept clear of the status notification. */
    private fun mirroredNotificationId(uid: Int): Int = 0x10000000 or (uid and 0x0FFFFFFF)

    private fun postMirroredNotification(notification: AncsNotification, appName: String) {
        val manager = getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return

        val id = mirroredNotificationId(notification.uid)
        // Only brand-new notifications should buzz: iOS replays existing ones
        // (pre-existing flag) on every reconnect, and MODIFIED is just an update.
        val alert = notification.event == NotificationEvent.ADDED &&
            notification.flags and (ANCS_FLAG_PRE_EXISTING or ANCS_FLAG_SILENT) == 0

        val builder = NotificationCompat.Builder(this, IPHONE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bridge_notification)
            .setContentTitle(notification.title)
            .setContentText(notification.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notification.message))
            .setSubText(appName)
            .setCategory(categoryFor(notification.category))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(!alert)
            .setContentIntent(openAppIntent())

        if (notification.positiveActionLabel.isNotBlank()) {
            builder.addAction(0, notification.positiveActionLabel, actionIntent(notification.uid, true))
        }
        if (notification.negativeActionLabel.isNotBlank()) {
            builder.addAction(0, notification.negativeActionLabel, actionIntent(notification.uid, false))
        }

        try {
            manager.notify(id, builder.build())
            mirroredNotificationIds.add(id)
        } catch (e: SecurityException) {
            Log.w(TAG, "Not allowed to post notifications", e)
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun actionIntent(uid: Int, positive: Boolean): PendingIntent {
        val intent = Intent(this, BridgeService::class.java)
            .setAction(ACTION_IPHONE_NOTIFICATION_ACTION)
            .putExtra(EXTRA_ANCS_UID, uid)
            .putExtra(EXTRA_POSITIVE, positive)
        // Distinct request codes so each notification/button keeps its own extras.
        val requestCode = mirroredNotificationId(uid) * 2 + if (positive) 0 else 1
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun categoryFor(category: NotificationCategory): String = when (category) {
        NotificationCategory.INCOMING_CALL -> NotificationCompat.CATEGORY_CALL
        NotificationCategory.MISSED_CALL -> NotificationCompat.CATEGORY_MISSED_CALL
        NotificationCategory.VOICEMAIL -> NotificationCompat.CATEGORY_MESSAGE
        NotificationCategory.MESSAGE, NotificationCategory.SOCIAL -> NotificationCompat.CATEGORY_MESSAGE
        NotificationCategory.EMAIL -> NotificationCompat.CATEGORY_EMAIL
        NotificationCategory.SCHEDULE -> NotificationCompat.CATEGORY_EVENT
        NotificationCategory.NEWS -> NotificationCompat.CATEGORY_RECOMMENDATION
        NotificationCategory.HEALTH_FITNESS -> NotificationCompat.CATEGORY_WORKOUT
        NotificationCategory.LOCATION -> NotificationCompat.CATEGORY_NAVIGATION
        else -> NotificationCompat.CATEGORY_STATUS
    }

    private fun cancelMirroredNotification(uid: Int) {
        val id = mirroredNotificationId(uid)
        getSystemService(NotificationManager::class.java).cancel(id)
        mirroredNotificationIds.remove(id)
    }

    private fun cancelAllMirroredNotifications() {
        val manager = getSystemService(NotificationManager::class.java)
        for (id in mirroredNotificationIds.toList()) {
            manager.cancel(id)
            mirroredNotificationIds.remove(id)
        }
    }

    /**
     * iOS suspends the iPhone app in the background, which only pauses health sync:
     * iPhone notifications keep arriving through ANCS. Say so instead of an alarming error.
     */
    private fun friendlyError(message: String): String =
        if (message.contains("service is missing")) {
            "iPhone app asleep. Notifications still work; open iPhone Bridge on the iPhone to sync health"
        } else {
            "Reconnecting to iPhone ($message)"
        }

    private fun buildStatusNotification(status: String): android.app.Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bridge_notification)
            .setContentTitle("iPhone Bridge")
            .setContentText(status)
            // Own group, so Android doesn't auto-group this ongoing status with the
            // mirrored iPhone notifications.
            .setGroup(STATUS_GROUP)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateStatusNotification(status: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildStatusNotification(status))
    }
}
