package com.wearosios.companion

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.wearosios.companion.ancs.AncsClient
import com.wearosios.companion.ancs.AncsNotification
import com.wearosios.companion.ble.CentralManager
import com.wearosios.companion.data.AncsState
import com.wearosios.companion.data.HealthAcknowledgement
import com.wearosios.companion.data.WatchHealthState
import com.wearosios.companion.health.DailyBaseline
import com.wearosios.companion.health.DailyReading
import com.wearosios.companion.health.HealthServicesManager
import com.wearosios.companion.health.HeartRateReading
import com.wearosios.companion.health.belongsToBaselineDay
import com.wearosios.companion.health.unsyncedDelta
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
import kotlin.math.abs

class BridgeService : Service(), AncsClient.Listener {

    companion object {
        private const val CHANNEL_ID = "wearos_bridge_connection"
        private const val NOTIFICATION_ID = 1001
        private const val PREFS_NAME = "wearos_bridge_sync"
        private val CUMULATIVE_METRIC_KEYS = listOf("steps", "calories", "distance")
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
    private var lastHeartRateSent = 0.0
    private var lastHeartRateTimestamp = 0L
    private var pendingAncsAddress: String? = null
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
                    ancsClient.connect(device)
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
        if (::healthServicesManager.isInitialized) startHealthMonitoringIfAllowed()
        if (::centralManager.isInitialized && !centralManager.isReady() && !centralManager.isScanning.value) {
            startDiscovery()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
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
        _ancsState.value = AncsState(
            enabled = enabled,
            reason = reason ?: if (enabled) "iPhone notifications are available" else "Notification sharing unavailable"
        )
        if (::centralManager.isInitialized) centralManager.sendSystemShareStatus(enabled)
    }

    override fun onNotification(notification: AncsNotification) {
        val current = _notifications.value.toMutableList()
        val existing = current.indexOfFirst { it.uid == notification.uid }
        if (existing >= 0) current[existing] = notification else current.add(0, notification)
        _notifications.value = current.take(30)

        val appName = notification.appIdentifier.substringAfterLast('.').ifBlank { "iPhone" }
        centralManager.sendNotificationHistory(
            uid = notification.uid,
            appBundleId = notification.appIdentifier,
            appName = appName,
            title = notification.title,
            message = notification.message,
            category = notification.category.name.lowercase(),
            timestamp = notification.postedAtMillis() ?: System.currentTimeMillis()
        )
        if (notification.appIdentifier.isNotBlank()) centralManager.requestIcon(notification.appIdentifier)
    }

    override fun onNotificationRemoved(uid: Int) {
        _notifications.value = _notifications.value.filterNot { it.uid == uid }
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
        centralManager.startScanning()
        if (centralManager.isScanning.value) {
            _connectionStatus.value = "Looking for iPhone..."
        } else {
            // Bluetooth is off. Repeating the same error state emits nothing, so the retry has to be
            // scheduled here or the bridge stays disconnected after Bluetooth comes back.
            scheduleReconnect(5_000)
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
                connectionAttemptInProgress = true
                _connectionStatus.value = "Connecting to ${device.name ?: "iPhone"}..."
                centralManager.connectToDevice(device.address)
                val bluetoothDevice = getSystemService(BluetoothManager::class.java)
                    .adapter
                    .getRemoteDevice(device.address)
                pendingAncsAddress = device.address
                if (bluetoothDevice.bondState == BluetoothDevice.BOND_BONDED) {
                    ancsClient.connect(bluetoothDevice)
                } else {
                    _connectionStatus.value = "Confirm Bluetooth pairing on iPhone"
                    if (!bluetoothDevice.createBond()) {
                        _ancsState.value = AncsState(false, "Could not start Bluetooth pairing")
                    }
                }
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
                    is CentralManager.ConnectionState.Error -> "Error: ${state.message}"
                }
                _connectionStatus.value = status
                updateStatusNotification(status)

                when (state) {
                    CentralManager.ConnectionState.Ready -> {
                        handler.removeCallbacks(reconnectRunnable)
                        connectionAttemptInProgress = false
                        healthEventsSentThisSession.clear()
                        centralManager.sendSystemShareStatus(_ancsState.value.enabled)
                        syncAllHealthMetrics()
                    }
                    CentralManager.ConnectionState.Disconnected,
                    is CentralManager.ConnectionState.Error -> {
                        connectionAttemptInProgress = false
                        healthEventsSentThisSession.clear()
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
            healthServicesManager.stepsFlow.collect { reading ->
                _healthState.value = _healthState.value.copy(steps = reading.value)
                syncCumulativeMetric("steps", reading, HealthData.HealthEvent.EventType.STEP_COUNT)
            }
        }
        serviceScope.launch {
            healthServicesManager.caloriesFlow.collect { reading ->
                _healthState.value = _healthState.value.copy(calories = reading.value)
                syncCumulativeMetric("calories", reading, HealthData.HealthEvent.EventType.CALORIES)
            }
        }
        serviceScope.launch {
            healthServicesManager.distanceFlow.collect { reading ->
                _healthState.value = _healthState.value.copy(distanceMeters = reading.value)
                syncCumulativeMetric("distance", reading, HealthData.HealthEvent.EventType.DISTANCE)
            }
        }
        serviceScope.launch {
            healthServicesManager.heartRateFlow.collect { reading ->
                _healthState.value = _healthState.value.copy(heartRate = reading.bpm)
                syncHeartRate(reading)
            }
        }
        serviceScope.launch {
            centralManager.healthImportStatus.collect { status ->
                _healthState.value = _healthState.value.copy(status = status)
            }
        }
        serviceScope.launch {
            centralManager.healthAcknowledgements.collect(::handleHealthAcknowledgement)
        }
    }

    private fun syncAllHealthMetrics() {
        CUMULATIVE_METRIC_KEYS.forEach(::syncCurrentCumulativeMetric)
        syncHeartRate(healthServicesManager.heartRateFlow.value, force = true)
    }

    private fun syncCumulativeMetric(
        key: String,
        reading: DailyReading,
        eventType: HealthData.HealthEvent.EventType
    ) {
        if (!centralManager.isReady()) return
        val preferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        loadPendingHealthEvent(preferences, key)?.let { pending ->
            sendPendingHealthEvent(pending)
            return
        }

        val baseline = DailyBaseline(
            day = preferences.getString("sync_day", null),
            value = preferences.getString("${key}_value", null)?.toDoubleOrNull() ?: 0.0,
            timestampMillis = preferences.getLong("${key}_timestamp", -1).takeIf { it >= 0 }
        )
        val delta = unsyncedDelta(reading, baseline, System.currentTimeMillis(), ZoneId.systemDefault()) ?: return
        if (delta.startsNewDay) {
            val editor = preferences.edit().putString("sync_day", reading.day.toString())
            CUMULATIVE_METRIC_KEYS.forEach { metricKey ->
                editor.remove("${metricKey}_value")
                editor.remove("${metricKey}_timestamp")
            }
            editor.apply()
        }

        val pending = PendingHealthEvent(
            key = key,
            syncID = UUID.randomUUID().toString(),
            eventType = eventType,
            value = delta.value,
            targetValue = reading.value,
            startTimestampMillis = delta.startTimestampMillis,
            endTimestampMillis = delta.endTimestampMillis,
            timestampMillis = delta.endTimestampMillis
        )
        persistPendingHealthEvent(preferences, pending)
        sendPendingHealthEvent(pending)
    }

    private fun syncHeartRate(reading: HeartRateReading, force: Boolean = false) {
        val value = reading.bpm
        val measuredAt = reading.timestampMillis
        if (!centralManager.isReady() || value !in 20.0..240.0 || measuredAt == lastHeartRateTimestamp) return
        if (!force && abs(value - lastHeartRateSent) < 1 && measuredAt - lastHeartRateTimestamp < 60_000) return
        if (centralManager.sendHealthEvent(
                HealthData.HealthEvent.EventType.HEART_RATE,
                value,
                measuredAt,
                measuredAt,
                measuredAt,
                UUID.randomUUID().toString()
            )
        ) {
            lastHeartRateSent = value
            lastHeartRateTimestamp = measuredAt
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

        // An event left over from an earlier day must not become the starting point for today.
        if (belongsToBaselineDay(
                pending.startTimestampMillis,
                preferences.getString("sync_day", null),
                ZoneId.systemDefault()
            )
        ) {
            preferences.edit()
                .putString("${pending.key}_value", pending.targetValue.toString())
                .putLong("${pending.key}_timestamp", pending.endTimestampMillis)
                .apply()
        }
        _healthState.value = _healthState.value.copy(status = "Saved to Apple Health")
        syncCurrentCumulativeMetric(pending.key)
    }

    private fun syncCurrentCumulativeMetric(key: String) {
        val health = healthServicesManager
        when (key) {
            "steps" -> syncCumulativeMetric(key, health.stepsFlow.value, HealthData.HealthEvent.EventType.STEP_COUNT)
            "calories" -> syncCumulativeMetric(key, health.caloriesFlow.value, HealthData.HealthEvent.EventType.CALORIES)
            "distance" -> syncCumulativeMetric(key, health.distanceFlow.value, HealthData.HealthEvent.EventType.DISTANCE)
        }
    }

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
            updateForegroundService(_connectionStatus.value, includeHealth = true)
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
    }

    private fun buildStatusNotification(status: String): android.app.Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bridge_notification)
            .setContentTitle("iPhone Bridge")
            .setContentText(status)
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
