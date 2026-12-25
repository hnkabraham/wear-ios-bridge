package com.wearosios.companion.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Base64
import android.util.Log
import com.wearosios.companion.data.BridgeCallState
import com.wearosios.companion.data.BridgeMediaState
import com.wearosios.companion.data.ContactSyncState
import com.wearosios.companion.data.HealthAcknowledgement
import com.wearosios.companion.data.WatchDataStore
import com.wearosios.companion.security.EncryptionManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import wearosios.HealthData
import java.util.ArrayDeque
import java.util.UUID

@SuppressLint("MissingPermission")
class CentralManager(private val context: Context) {

    companion object {
        private const val TAG = "CentralManager"
        private const val CONNECTION_TIMEOUT_MS = 30_000L
        private const val HANDSHAKE_WRITE_ATTEMPTS = 4
        private const val HANDSHAKE_WRITE_RETRY_MS = 300L
        private const val MAX_PENDING_PAYLOADS = 100
        private const val MAX_WRITE_ATTEMPTS = 3

        val IOS_APP_SERVICE_UUID: UUID = UUID.fromString("0000FFF0-0000-1000-8000-00805F9B34FB")
        val HANDSHAKE_CHAR_UUID: UUID = UUID.fromString("0000FFF1-0000-1000-8000-00805F9B34FB")
        val DATA_CHAR_UUID: UUID = UUID.fromString("0000FFF2-0000-1000-8000-00805F9B34FB")
        val CLIENT_CONFIG_DESCRIPTOR: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    sealed class ConnectionState {
        object Disconnected : ConnectionState()
        object Connecting : ConnectionState()
        object Connected : ConnectionState()
        object AwaitingBond : ConnectionState()
        object PerformingKeyExchange : ConnectionState()
        object Ready : ConnectionState()
        data class Error(val message: String) : ConnectionState()
    }

    data class DiscoveredDevice(
        val address: String,
        val name: String?,
        val rssi: Int,
        val timestamp: Long = System.currentTimeMillis()
    )

    private data class PendingPayload(val data: ByteArray, val label: String)

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<DiscoveredDevice>> = _discoveredDevices.asStateFlow()

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _mediaState = MutableStateFlow<BridgeMediaState?>(null)
    val mediaState: StateFlow<BridgeMediaState?> = _mediaState.asStateFlow()

    private val _callState = MutableStateFlow<BridgeCallState?>(null)
    val callState: StateFlow<BridgeCallState?> = _callState.asStateFlow()

    private val dataStore = WatchDataStore(context)
    private val _contactSyncState = MutableStateFlow(ContactSyncState(count = dataStore.contactCount))
    val contactSyncState: StateFlow<ContactSyncState> = _contactSyncState.asStateFlow()

    private val _appIcons = MutableStateFlow<Map<String, ByteArray>>(emptyMap())
    val appIcons: StateFlow<Map<String, ByteArray>> = _appIcons.asStateFlow()

    private val _lastMessageTimestamp = MutableStateFlow<Long?>(null)
    val lastMessageTimestamp: StateFlow<Long?> = _lastMessageTimestamp.asStateFlow()

    private val _healthImportStatus = MutableStateFlow("Waiting for iPhone")
    val healthImportStatus: StateFlow<String> = _healthImportStatus.asStateFlow()

    // A SharedFlow, not a StateFlow: acknowledgements that arrive back to back must each
    // be delivered, while a StateFlow would conflate them and drop all but the last.
    private val _healthAcknowledgement = MutableSharedFlow<HealthAcknowledgement>(extraBufferCapacity = 64)
    val healthAcknowledgement: SharedFlow<HealthAcknowledgement> = _healthAcknowledgement.asSharedFlow()

    private val bluetoothManager = context.getSystemService(BluetoothManager::class.java)
    private val bluetoothAdapter = bluetoothManager?.adapter
    private val bluetoothLeScanner
        get() = bluetoothAdapter?.bluetoothLeScanner

    private val handler = Handler(Looper.getMainLooper())
    private val scanTimeout = Runnable {
        if (_isScanning.value) stopScanning()
    }

    // A connection that stalls before Ready (e.g. a GATT read that never succeeds)
    // would otherwise sit in Connecting/PerformingKeyExchange forever, and
    // connectToDevice() would keep ignoring new attempts for the same address.
    private val connectionTimeout = Runnable {
        when (_connectionState.value) {
            ConnectionState.Connecting,
            ConnectionState.Connected,
            ConnectionState.PerformingKeyExchange -> failConnection("Connection to iPhone timed out")
            else -> Unit
        }
    }

    private var bluetoothGatt: BluetoothGatt? = null
    private var connectedAddress: String? = null
    private var negotiatedMtu = 23
    private var serviceCacheRefreshed = false
    private var handshakeCharacteristic: BluetoothGattCharacteristic? = null
    private var dataCharacteristic: BluetoothGattCharacteristic? = null

    private val encryptionManager = EncryptionManager.instance
    private val incomingFrameAssembler = BleFrameAssembler()
    private val handshakeWriteQueue = ArrayDeque<ByteArray>()
    private val outgoingDataQueue = ArrayDeque<ByteArray>()
    private val pendingPayloads = ArrayDeque<PendingPayload>()
    private var currentOutgoingChunk: ByteArray? = null
    private var currentWriteAttempts = 0

    fun startScanning() {
        if (_isScanning.value) return
        val scanner = bluetoothLeScanner ?: run {
            _connectionState.value = ConnectionState.Error("Bluetooth is unavailable")
            return
        }
        if (bluetoothAdapter?.isEnabled != true) {
            _connectionState.value = ConnectionState.Error("Turn on Bluetooth")
            return
        }

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(IOS_APP_SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        _discoveredDevices.value = emptyList()
        scanner.startScan(listOf(filter), settings, scanCallback)
        _isScanning.value = true
        handler.removeCallbacks(scanTimeout)
        handler.postDelayed(scanTimeout, 30_000)
        Log.d(TAG, "Started scanning for the iPhone bridge")
    }

    fun stopScanning() {
        bluetoothLeScanner?.stopScan(scanCallback)
        handler.removeCallbacks(scanTimeout)
        _isScanning.value = false
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = DiscoveredDevice(
                address = result.device.address,
                name = result.device.name ?: "iPhone",
                rssi = result.rssi
            )
            val current = _discoveredDevices.value.toMutableList()
            val existing = current.indexOfFirst { it.address == device.address }
            if (existing >= 0) current[existing] = device else current.add(device)
            _discoveredDevices.value = current.sortedByDescending { it.rssi }
        }

        override fun onScanFailed(errorCode: Int) {
            _isScanning.value = false
            _connectionState.value = ConnectionState.Error("Bluetooth scan failed ($errorCode)")
        }
    }

    fun connectToDevice(address: String) {
        if (connectedAddress == address && when (_connectionState.value) {
                ConnectionState.Connecting,
                ConnectionState.Connected,
                ConnectionState.AwaitingBond,
                ConnectionState.PerformingKeyExchange,
                ConnectionState.Ready -> true
                ConnectionState.Disconnected,
                is ConnectionState.Error -> false
            }
        ) return
        val device = bluetoothAdapter?.getRemoteDevice(address) ?: run {
            _connectionState.value = ConnectionState.Error("iPhone is no longer available")
            return
        }

        stopScanning()
        closeGatt()
        resetTransport(clearPendingPayloads = false)
        connectedAddress = address
        serviceCacheRefreshed = false
        _connectionState.value = ConnectionState.Connecting
        armConnectionTimeout()
        Log.d(TAG, "Connecting to iPhone $address")
        bluetoothGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun armConnectionTimeout() {
        handler.removeCallbacks(connectionTimeout)
        handler.postDelayed(connectionTimeout, CONNECTION_TIMEOUT_MS)
    }

    private fun failConnection(message: String) {
        Log.e(TAG, message)
        handler.removeCallbacks(connectionTimeout)
        bluetoothGatt?.disconnect()
        closeGatt()
        connectedAddress = null
        resetTransport(clearPendingPayloads = false)
        _connectionState.value = ConnectionState.Error(message)
    }

    fun disconnect() {
        handler.removeCallbacks(connectionTimeout)
        bluetoothGatt?.disconnect()
        closeGatt()
        connectedAddress = null
        resetTransport(clearPendingPayloads = false)
        _connectionState.value = ConnectionState.Disconnected
    }

    fun isReady(): Boolean = _connectionState.value is ConnectionState.Ready

    /** BluetoothGatt.refresh() is hidden but widely used to drop a stale service cache. */
    private fun refreshServiceCache(gatt: BluetoothGatt): Boolean = try {
        gatt.javaClass.getMethod("refresh").invoke(gatt) as? Boolean ?: false
    } catch (e: ReflectiveOperationException) {
        Log.w(TAG, "Could not refresh GATT cache", e)
        false
    }

    private fun closeGatt() {
        bluetoothGatt?.close()
        bluetoothGatt = null
    }

    private fun resetTransport(clearPendingPayloads: Boolean) {
        handshakeCharacteristic = null
        dataCharacteristic = null
        negotiatedMtu = 23
        incomingFrameAssembler.reset()
        synchronized(this) {
            handshakeWriteQueue.clear()
            outgoingDataQueue.clear()
            currentOutgoingChunk = null
            currentWriteAttempts = 0
            if (clearPendingPayloads) pendingPayloads.clear()
        }
        encryptionManager.resetSession()
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "GATT connection state=$newState status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                handler.removeCallbacks(connectionTimeout)
                _connectionState.value = ConnectionState.Error("Bluetooth connection failed ($status)")
                closeGatt()
                connectedAddress = null
                resetTransport(clearPendingPayloads = false)
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    bluetoothGatt = gatt
                    _connectionState.value = ConnectionState.Connected
                    if (!gatt.requestMtu(517)) gatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    handler.removeCallbacks(connectionTimeout)
                    closeGatt()
                    resetTransport(clearPendingPayloads = false)
                    _connectionState.value = ConnectionState.Disconnected
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) negotiatedMtu = mtu
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _connectionState.value = ConnectionState.Error("Could not discover iPhone services")
                return
            }

            val service = gatt.getService(IOS_APP_SERVICE_UUID)
            handshakeCharacteristic = service?.getCharacteristic(HANDSHAKE_CHAR_UUID)
            dataCharacteristic = service?.getCharacteristic(DATA_CHAR_UUID)
            if (handshakeCharacteristic == null || dataCharacteristic == null) {
                // Android caches a bonded peer's GATT table. If it was cached while the
                // iPhone app's service wasn't registered, refresh once and look again.
                if (!serviceCacheRefreshed && refreshServiceCache(gatt)) {
                    serviceCacheRefreshed = true
                    Log.d(TAG, "Bridge service not in cached GATT table; refreshing")
                    handler.postDelayed({ bluetoothGatt?.discoverServices() }, 600)
                    return
                }
                failConnection("WearOS Bridge service is missing (is the iPhone app running?)")
                return
            }

            if (gatt.device.bondState != BluetoothDevice.BOND_BONDED) {
                Log.d(TAG, "Services found; waiting for Bluetooth pairing")
                handler.removeCallbacks(connectionTimeout)
                _connectionState.value = ConnectionState.AwaitingBond
                return
            }
            Log.d(TAG, "Services found; subscribing")
            subscribeToHandshake(gatt)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection("Could not enable bridge updates (status $status)")
                return
            }

            when (descriptor.characteristic.uuid) {
                HANDSHAKE_CHAR_UUID -> subscribeToData(gatt)
                DATA_CHAR_UUID -> initiateKeyExchange()
            }
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            characteristic.value?.let { handleCharacteristicUpdate(characteristic.uuid, it) }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristicUpdate(characteristic.uuid, value)
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid != HANDSHAKE_CHAR_UUID) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection("Could not read iPhone security key (status $status)")
                return
            }
            characteristic.value?.let(::handleKeyExchange)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (characteristic.uuid != HANDSHAKE_CHAR_UUID) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection("Could not read iPhone security key (status $status)")
                return
            }
            handleKeyExchange(value)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            when (characteristic.uuid) {
                HANDSHAKE_CHAR_UUID -> handleHandshakeWriteComplete(status)
                DATA_CHAR_UUID -> handleDataWriteComplete(status)
            }
        }
    }

    private fun subscribeToHandshake(gatt: BluetoothGatt) {
        val characteristic = handshakeCharacteristic ?: return
        if (!enableNotifications(gatt, characteristic)) {
            _connectionState.value = ConnectionState.Error("Could not subscribe to iPhone security updates")
        }
    }

    fun resumeAfterBond(address: String) {
        val gatt = bluetoothGatt ?: return
        if (gatt.device.address != address || gatt.device.bondState != BluetoothDevice.BOND_BONDED) return
        if (_connectionState.value is ConnectionState.AwaitingBond && handshakeCharacteristic != null) {
            armConnectionTimeout()
            subscribeToHandshake(gatt)
        }
    }

    private fun subscribeToData(gatt: BluetoothGatt) {
        val characteristic = dataCharacteristic ?: return
        if (!enableNotifications(gatt, characteristic)) {
            _connectionState.value = ConnectionState.Error("Could not subscribe to iPhone bridge data")
        }
    }

    private fun enableNotifications(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic): Boolean {
        if (!gatt.setCharacteristicNotification(characteristic, true)) return false
        val descriptor = characteristic.getDescriptor(CLIENT_CONFIG_DESCRIPTOR) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    private fun handleCharacteristicUpdate(uuid: UUID, value: ByteArray) {
        when (uuid) {
            HANDSHAKE_CHAR_UUID -> handleKeyExchange(value)
            DATA_CHAR_UUID -> handleData(value)
        }
    }

    private fun initiateKeyExchange() {
        _connectionState.value = ConnectionState.PerformingKeyExchange
        Log.d(TAG, "Reading iPhone security key")
        val characteristic = handshakeCharacteristic ?: return
        if (bluetoothGatt?.readCharacteristic(characteristic) != true) {
            _connectionState.value = ConnectionState.Error("Could not read iPhone security key")
        }
    }

    @Synchronized
    private fun handleKeyExchange(data: ByteArray) {
        if (handshakeWriteQueue.isNotEmpty()) return
        Log.d(TAG, "Received iPhone security key (${data.size} bytes)")
        val peerPublicKey = encryptionManager.parseKeyExchangeMessage(data) ?: run {
            _connectionState.value = ConnectionState.Error("iPhone security key is invalid")
            return
        }
        if (!encryptionManager.performKeyExchange(peerPublicKey)) {
            _connectionState.value = ConnectionState.Error("Secure key exchange failed")
            return
        }

        val localPublicKey = encryptionManager.createKeyExchangeMessage() ?: run {
            _connectionState.value = ConnectionState.Error("Watch security key is unavailable")
            return
        }
        val frames = BleFrameAssembler.chunk(localPublicKey, maxOf(20, negotiatedMtu - 3))
        if (frames.isEmpty()) {
            _connectionState.value = ConnectionState.Error("Watch security key is too large")
            return
        }
        handshakeWriteQueue.clear()
        handshakeWriteQueue.addAll(frames)
        writeNextHandshakeChunk()
    }

    @Synchronized
    private fun writeNextHandshakeChunk(attempt: Int = 1) {
        val characteristic = handshakeCharacteristic ?: return
        val next = handshakeWriteQueue.peekFirst() ?: return
        if (writeCharacteristic(characteristic, next)) return
        // The stack refuses a write while another GATT operation is still in flight;
        // that clears within moments, so retry before failing the whole connection.
        if (attempt < HANDSHAKE_WRITE_ATTEMPTS) {
            Log.d(TAG, "Handshake write busy, retrying (attempt $attempt)")
            handler.postDelayed({ writeNextHandshakeChunk(attempt + 1) }, HANDSHAKE_WRITE_RETRY_MS)
            return
        }
        handshakeWriteQueue.clear()
        failConnection("Could not finish secure handshake")
    }

    @Synchronized
    private fun handleHandshakeWriteComplete(status: Int) {
        if (handshakeWriteQueue.isEmpty() || _connectionState.value !is ConnectionState.PerformingKeyExchange) {
            return
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            handshakeWriteQueue.clear()
            failConnection("Secure handshake failed (status $status)")
            return
        }

        handshakeWriteQueue.pollFirst()
        if (handshakeWriteQueue.isNotEmpty()) {
            writeNextHandshakeChunk()
        } else {
            handler.removeCallbacks(connectionTimeout)
            Log.d(TAG, "Secure session ready")
            _connectionState.value = ConnectionState.Ready
            sendDeviceHello()
            flushPendingPayloads()
        }
    }

    private fun handleData(rawData: ByteArray) {
        val assembled = if (BleFrameAssembler.isFrame(rawData)) {
            incomingFrameAssembler.consume(rawData) ?: return
        } else {
            rawData
        }
        val decrypted = encryptionManager.decrypt(assembled) ?: return

        runCatching {
            val json = JSONObject(String(decrypted, Charsets.UTF_8))
            _lastMessageTimestamp.value = System.currentTimeMillis()
            handleJSONMessage(json)
        }.onFailure {
            Log.e(TAG, "Could not parse iPhone message", it)
        }
    }

    private fun handleJSONMessage(json: JSONObject) {
        when (json.optString("type")) {
            "media_update" -> {
                _mediaState.value = BridgeMediaState(
                    title = json.optString("title", "Unknown track"),
                    artist = json.optString("artist"),
                    album = json.optString("album"),
                    durationSeconds = json.optDouble("duration", 0.0),
                    elapsedSeconds = json.optDouble("elapsedTime", 0.0),
                    isPlaying = json.optBoolean("isPlaying"),
                    artworkBase64 = json.optString("albumArt").takeIf { it.isNotBlank() && it != "null" }
                )
            }
            "media_clear" -> _mediaState.value = null
            "call_notification" -> {
                _callState.value = BridgeCallState(
                    id = json.optString("id"),
                    callerName = json.optString("contactName", "Phone call"),
                    phoneNumber = json.optString("phoneNumber"),
                    direction = json.optString("direction"),
                    state = json.optString("state"),
                    startedAtMillis = json.optLong("timestamp")
                )
            }
            "call_update" -> {
                val current = _callState.value
                if (current != null && current.id == json.optString("id")) {
                    _callState.value = current.copy(state = json.optString("state", current.state))
                }
            }
            "call_end" -> {
                if (_callState.value?.id == json.optString("id")) _callState.value = null
            }
            "contact_batch" -> {
                val count = dataStore.applyContactBatch(json)
                val currentBatch = json.optInt("batchNumber", 1)
                val totalBatches = json.optInt("totalBatches", 1)
                _contactSyncState.value = ContactSyncState(
                    status = if (currentBatch >= totalBatches) "Synced" else "Batch $currentBatch of $totalBatches",
                    count = count,
                    isSyncing = currentBatch < totalBatches
                )
            }
            "contact_create", "contact_update" -> {
                val count = dataStore.applyContactUpdate(json)
                _contactSyncState.value = ContactSyncState("Synced", count, false)
            }
            "contact_delete" -> {
                val count = dataStore.deleteContact(json.optString("identifier"))
                _contactSyncState.value = ContactSyncState("Synced", count, false)
            }
            "contact_sync_status" -> {
                val status = json.optString("status")
                _contactSyncState.value = ContactSyncState(
                    status = when (status) {
                        "complete" -> "Synced"
                        "permission_required" -> "Enable Contacts on iPhone"
                        "failed" -> json.optString("message", "Sync failed")
                        else -> status
                    },
                    count = json.optInt("count", _contactSyncState.value.count),
                    isSyncing = false
                )
            }
            "icon_response" -> {
                val bundleID = json.optString("bundleId")
                val encoded = json.optString("icon")
                if (bundleID.isNotBlank() && encoded.isNotBlank()) {
                    runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull()?.let { icon ->
                        _appIcons.value = _appIcons.value + (bundleID to icon)
                    }
                }
            }
            "pong" -> _lastMessageTimestamp.value = System.currentTimeMillis()
            "ping" -> sendJson(
                JSONObject()
                    .put("type", "pong")
                    .put("timestamp", System.currentTimeMillis())
            )
            "health_ack" -> {
                val acknowledgement = HealthAcknowledgement(
                    metric = json.optString("metric"),
                    syncID = json.optString("syncId"),
                    success = json.optBoolean("success"),
                    message = json.optString("message")
                )
                _healthImportStatus.value = if (acknowledgement.success) {
                    "Saved to Apple Health"
                } else {
                    acknowledgement.message.ifBlank { "Apple Health import failed" }
                }
                if (!_healthAcknowledgement.tryEmit(acknowledgement)) {
                    Log.w(TAG, "Dropped health acknowledgement ${acknowledgement.syncID}")
                }
            }
            else -> Log.w(TAG, "Unknown iPhone message: ${json.optString("type")}")
        }
    }

    private fun sendJson(json: JSONObject): Boolean {
        return sendPayload(json.toString().toByteArray(Charsets.UTF_8), json.optString("type"))
    }

    @Synchronized
    private fun sendPayload(rawData: ByteArray, label: String): Boolean {
        if (_connectionState.value !is ConnectionState.Ready || dataCharacteristic == null ||
            !encryptionManager.encryptionEnabled.value
        ) {
            if (pendingPayloads.size >= MAX_PENDING_PAYLOADS) pendingPayloads.removeFirst()
            pendingPayloads.addLast(PendingPayload(rawData, label))
            return true
        }

        val encrypted = encryptionManager.encrypt(rawData) ?: return false
        val frames = BleFrameAssembler.chunk(encrypted, maxOf(20, negotiatedMtu - 3))
        if (frames.isEmpty()) return false
        outgoingDataQueue.addAll(frames)
        writeNextDataChunk()
        Log.d(TAG, "Queued $label (${encrypted.size} bytes, ${frames.size} frames)")
        return true
    }

    @Synchronized
    private fun flushPendingPayloads() {
        while (pendingPayloads.isNotEmpty()) {
            val pending = pendingPayloads.removeFirst()
            if (!sendPayload(pending.data, pending.label)) {
                pendingPayloads.addFirst(pending)
                return
            }
        }
    }

    @Synchronized
    private fun writeNextDataChunk() {
        if (currentOutgoingChunk != null) return
        val characteristic = dataCharacteristic ?: return
        val next = outgoingDataQueue.peekFirst() ?: return
        if (writeCharacteristic(characteristic, next)) {
            currentOutgoingChunk = next
        } else {
            currentWriteAttempts += 1
            if (currentWriteAttempts >= MAX_WRITE_ATTEMPTS) {
                outgoingDataQueue.removeFirst()
                currentWriteAttempts = 0
                _connectionState.value = ConnectionState.Error("Bluetooth write failed")
                return
            }
            handler.postDelayed({ writeNextDataChunk() }, 250)
        }
    }

    @Synchronized
    private fun handleDataWriteComplete(status: Int) {
        if (status == BluetoothGatt.GATT_SUCCESS) {
            outgoingDataQueue.pollFirst()
            currentWriteAttempts = 0
        } else {
            currentWriteAttempts += 1
            if (currentWriteAttempts >= MAX_WRITE_ATTEMPTS) {
                outgoingDataQueue.pollFirst()
                currentWriteAttempts = 0
                _connectionState.value = ConnectionState.Error("Bluetooth write failed ($status)")
            }
        }
        currentOutgoingChunk = null
        writeNextDataChunk()
    }

    private fun writeCharacteristic(characteristic: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        val gatt = bluetoothGatt ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                value,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            characteristic.value = value
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    private fun sendDeviceHello() {
        val batteryManager = context.getSystemService(BatteryManager::class.java)
        val batteryLevel = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val capabilities = JSONArray().apply {
            put("notifications")
            put("health")
            put("contacts")
            put("calls")
            put("media_status")
        }
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val model = Build.MODEL.orEmpty()
        sendJson(JSONObject().apply {
            put("type", "device_hello")
            put("deviceId", dataStore.deviceID)
            put("name", listOf(manufacturer, model).filter { it.isNotBlank() }.joinToString(" "))
            put("manufacturer", manufacturer)
            put("model", model)
            put("osVersion", Build.VERSION.RELEASE)
            put("batteryLevel", batteryLevel)
            put("capabilities", capabilities)
        })
    }

    fun requestIcon(bundleId: String) {
        sendJson(JSONObject().put("type", "icon_request").put("bundleId", bundleId))
    }

    fun sendNotificationHistory(
        uid: Int,
        appBundleId: String,
        appName: String,
        title: String,
        message: String,
        category: String,
        timestamp: Long
    ) {
        sendJson(JSONObject().apply {
            put("type", "notification_history")
            put("uid", uid)
            put("appBundleId", appBundleId)
            put("appName", appName)
            put("title", title)
            put("message", message)
            put("category", category)
            put("timestamp", timestamp / 1_000.0)
        })
    }

    fun sendNotificationRemoved(uid: Int) {
        sendJson(JSONObject().put("type", "notification_removed").put("uid", uid))
    }

    fun requestContactSync() {
        _contactSyncState.value = _contactSyncState.value.copy(status = "Requesting...", isSyncing = true)
        sendJson(JSONObject().put("type", "contact_sync_request"))
    }

    fun sendMediaCommand(command: String) {
        sendJson(JSONObject().put("type", "media_command").put("command", command))
    }

    fun sendSystemShareStatus(enabled: Boolean) {
        sendJson(JSONObject().put("type", "system_share_status").put("enabled", enabled))
    }

    fun sendHealthEvent(
        type: HealthData.HealthEvent.EventType,
        value: Double,
        startTimestampMillis: Long,
        endTimestampMillis: Long,
        timestampMillis: Long = System.currentTimeMillis(),
        syncID: String = UUID.randomUUID().toString()
    ): Boolean {
        if (value <= 0 || syncID.isBlank()) return false
        val event = HealthData.HealthEvent.newBuilder()
            .setType(type)
            .setValue(value)
            .setTimestampMillis(timestampMillis)
            .setStartTimestampMillis(startTimestampMillis)
            .setEndTimestampMillis(endTimestampMillis)
            .putMetadata("sync_id", syncID)
            .build()
        return sendPayload(event.toByteArray(), "health_event:${type.name}")
    }

    fun ping() {
        sendJson(JSONObject().put("type", "ping").put("timestamp", System.currentTimeMillis()))
    }
}
