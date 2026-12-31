package com.wearosios.companion.ancs

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.UUID

@SuppressLint("MissingPermission")
class AncsClient(private val context: Context) {

    companion object {
        private const val TAG = "AncsClient"
        private const val EVENT_FLAG_POSITIVE_ACTION = 1 shl 3
        private const val EVENT_FLAG_NEGATIVE_ACTION = 1 shl 4
        private const val ATTRIBUTE_REQUEST_TIMEOUT_MILLIS = 5_000L
        private const val MAX_REQUEST_ATTEMPTS = 3
        private const val REQUEST_RETRY_DELAY_MILLIS = 250L

        val ANCS_SERVICE_UUID: UUID = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
        val NOTIFICATION_SOURCE_UUID: UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD")
        val CONTROL_POINT_UUID: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9")
        val DATA_SOURCE_UUID: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB")
        val CLIENT_CONFIG_DESCRIPTOR: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    interface Listener {
        fun onAvailabilityChanged(enabled: Boolean, reason: String?)
        fun onNotification(notification: AncsNotification)
        fun onNotificationRemoved(uid: Int)
    }

    private data class NotificationMetadata(
        val event: NotificationEvent,
        val category: NotificationCategory,
        val flags: Int
    )

    private enum class SubscriptionStage { NOTIFICATION_SOURCE, DATA_SOURCE }

    var listener: Listener? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var subscriptionStage: SubscriptionStage? = null
    private var restartSubscription = false
    private var subscriptionAttempts = 0
    private val pendingMetadata = mutableMapOf<Int, NotificationMetadata>()
    private val requestQueue = ArrayDeque<Int>()
    private var activeRequestUID: Int? = null
    private var requestAttempts = 0
    private var activeExpectedAttributes: Set<Int> = emptySet()
    private val responseBuffer = ByteArrayOutputStream()
    private val responseAttributes = mutableMapOf<Int, String>()
    private val handler = Handler(Looper.getMainLooper())
    private var requestTimeout: Runnable? = null

    fun connect(device: BluetoothDevice) {
        disconnect()
        listener?.onAvailabilityChanged(false, "Checking notification sharing")
        bluetoothGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect() {
        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null
        resetParser()
        listener?.onAvailabilityChanged(false, "Disconnected")
    }

    fun performAction(uid: Int, positive: Boolean): Boolean {
        val controlPoint = bluetoothGatt
            ?.getService(ANCS_SERVICE_UUID)
            ?.getCharacteristic(CONTROL_POINT_UUID) ?: return false
        val actionID: Byte = if (positive) 0 else 1
        val command = byteArrayOf(
            2,
            uid.toByte(),
            (uid shr 8).toByte(),
            (uid shr 16).toByte(),
            (uid shr 24).toByte(),
            actionID
        )
        return writeCharacteristic(controlPoint, command)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                listener?.onAvailabilityChanged(false, "ANCS connection failed ($status)")
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> gatt.discoverServices()
                BluetoothProfile.STATE_DISCONNECTED -> {
                    resetParser()
                    listener?.onAvailabilityChanged(false, "Notification sharing disconnected")
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                listener?.onAvailabilityChanged(false, "Could not inspect iPhone notification service")
                return
            }
            startSubscription(gatt)
        }

        // Turning Share System Notifications on or off adds or removes ANCS on a live connection.
        override fun onServiceChanged(gatt: BluetoothGatt) {
            gatt.discoverServices()
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (restartSubscription) {
                restartSubscription = false
                subscriptionStage = null
                startSubscription(gatt)
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                subscriptionStage = null
                listener?.onAvailabilityChanged(false, "iPhone rejected notification subscription")
                return
            }

            when (subscriptionStage) {
                SubscriptionStage.NOTIFICATION_SOURCE -> {
                    val dataSource = gatt.getService(ANCS_SERVICE_UUID)?.getCharacteristic(DATA_SOURCE_UUID)
                    if (dataSource == null || !subscribe(gatt, dataSource, SubscriptionStage.DATA_SOURCE)) {
                        listener?.onAvailabilityChanged(false, "Could not subscribe to notification details")
                    }
                }
                SubscriptionStage.DATA_SOURCE -> {
                    subscriptionStage = null
                    listener?.onAvailabilityChanged(true, null)
                    requestNextNotification()
                }
                null -> Unit
            }
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            characteristic.value?.let { handleUpdate(characteristic.uuid, it) }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleUpdate(characteristic.uuid, value)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid == CONTROL_POINT_UUID && status != BluetoothGatt.GATT_SUCCESS) {
                handleControlPointWriteFailure()
            }
        }
    }

    @Synchronized
    private fun handleControlPointWriteFailure() {
        resetActiveResponse()
        requestNextNotification()
    }

    private fun startSubscription(gatt: BluetoothGatt) {
        if (subscriptionStage != null) {
            // Services changed while a subscription was being written. A second write would be refused,
            // so start over with the new services once the first one has finished.
            restartSubscription = true
            return
        }

        val service = gatt.getService(ANCS_SERVICE_UUID)
        if (service == null) {
            listener?.onAvailabilityChanged(
                false,
                "Enable Share System Notifications for this watch in iPhone Bluetooth settings"
            )
            return
        }

        val notificationSource = service.getCharacteristic(NOTIFICATION_SOURCE_UUID)
        val dataSource = service.getCharacteristic(DATA_SOURCE_UUID)
        val controlPoint = service.getCharacteristic(CONTROL_POINT_UUID)
        if (notificationSource == null || dataSource == null || controlPoint == null) {
            listener?.onAvailabilityChanged(false, "iPhone notification service is incomplete")
            return
        }
        if (subscribe(gatt, notificationSource, SubscriptionStage.NOTIFICATION_SOURCE)) {
            subscriptionAttempts = 0
            return
        }

        subscriptionAttempts += 1
        if (subscriptionAttempts < MAX_REQUEST_ATTEMPTS) {
            // On a live connection a notification request may still be running.
            handler.postDelayed(
                { if (gatt === bluetoothGatt) startSubscription(gatt) },
                REQUEST_RETRY_DELAY_MILLIS
            )
        } else {
            subscriptionAttempts = 0
            listener?.onAvailabilityChanged(false, "Could not subscribe to iPhone notifications")
        }
    }

    private fun subscribe(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        stage: SubscriptionStage
    ): Boolean {
        if (!gatt.setCharacteristicNotification(characteristic, true)) return false
        val descriptor = characteristic.getDescriptor(CLIENT_CONFIG_DESCRIPTOR) ?: return false
        subscriptionStage = stage
        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
        if (!started) subscriptionStage = null
        return started
    }

    private fun handleUpdate(uuid: UUID, data: ByteArray) {
        when (uuid) {
            NOTIFICATION_SOURCE_UUID -> handleNotificationSource(data)
            DATA_SOURCE_UUID -> handleDataSource(data)
        }
    }

    @Synchronized
    private fun handleNotificationSource(data: ByteArray) {
        if (data.size < 8) return
        val event = NotificationEvent.fromANCS(data[0].toInt() and 0xFF) ?: return
        val flags = data[1].toInt() and 0xFF
        val category = NotificationCategory.fromANCS(data[2].toInt() and 0xFF)
        val uid = littleEndianInt(data, 4)

        if (event == NotificationEvent.REMOVED) {
            pendingMetadata.remove(uid)
            requestQueue.remove(uid)
            if (activeRequestUID == uid) {
                resetActiveResponse()
                requestNextNotification()
            }
            listener?.onNotificationRemoved(uid)
            return
        }

        pendingMetadata[uid] = NotificationMetadata(event, category, flags)
        if (!requestQueue.contains(uid) && activeRequestUID != uid) requestQueue.addLast(uid)
        requestNextNotification()
    }

    @Synchronized
    private fun requestNextNotification() {
        // iOS announces existing notifications as soon as the first subscription succeeds, but details
        // can only be requested and received once the data source subscription is done too.
        if (subscriptionStage != null) return
        if (activeRequestUID != null || requestQueue.isEmpty()) return
        val uid = requestQueue.removeFirst()
        val controlPoint = bluetoothGatt
            ?.getService(ANCS_SERVICE_UUID)
            ?.getCharacteristic(CONTROL_POINT_UUID) ?: return

        activeRequestUID = uid
        responseBuffer.reset()
        responseAttributes.clear()
        val flags = pendingMetadata[uid]?.flags ?: 0
        val command = buildAttributeRequest(uid, flags)
        if (!writeCharacteristic(controlPoint, command)) {
            activeRequestUID = null
            requestAttempts += 1
            if (requestAttempts < MAX_REQUEST_ATTEMPTS) {
                // Another GATT operation is still running, for example a notification action.
                requestQueue.addFirst(uid)
                handler.postDelayed({ requestNextNotification() }, REQUEST_RETRY_DELAY_MILLIS)
            } else {
                requestAttempts = 0
                pendingMetadata.remove(uid)
                requestNextNotification()
            }
        } else {
            requestAttempts = 0
            armRequestTimeout(uid)
        }
    }

    private fun armRequestTimeout(uid: Int) {
        cancelRequestTimeout()
        val timeout = Runnable {
            synchronized(this@AncsClient) {
                // A timeout already dequeued while the GATT thread held the lock may
                // belong to a request that has since completed; only expire its own UID.
                if (activeRequestUID != uid) return@synchronized
                Log.w(TAG, "ANCS attribute request timed out for $uid")
                pendingMetadata.remove(uid)
                resetActiveResponse()
                requestNextNotification()
            }
        }
        requestTimeout = timeout
        handler.postDelayed(timeout, ATTRIBUTE_REQUEST_TIMEOUT_MILLIS)
    }

    private fun cancelRequestTimeout() {
        requestTimeout?.let(handler::removeCallbacks)
        requestTimeout = null
    }

    private fun buildAttributeRequest(uid: Int, flags: Int): ByteArray {
        val expected = mutableSetOf(0, 1, 3, 5)
        return ByteArrayOutputStream().apply {
            write(0)
            write(uid and 0xFF)
            write((uid shr 8) and 0xFF)
            write((uid shr 16) and 0xFF)
            write((uid shr 24) and 0xFF)
            write(0) // App identifier
            writeLengthAttribute(1, 96) // Title
            writeLengthAttribute(3, 192) // Message
            write(5) // Date
            // Only Title/Subtitle/Message take a max-length; action labels are bare IDs.
            if (flags and EVENT_FLAG_POSITIVE_ACTION != 0) {
                write(6)
                expected += 6
            }
            if (flags and EVENT_FLAG_NEGATIVE_ACTION != 0) {
                write(7)
                expected += 7
            }
            activeExpectedAttributes = expected
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeLengthAttribute(identifier: Int, maximumLength: Int) {
        write(identifier)
        write(maximumLength and 0xFF)
        write((maximumLength shr 8) and 0xFF)
    }

    @Synchronized
    private fun handleDataSource(data: ByteArray) {
        if (activeRequestUID == null) return
        responseBuffer.write(data)
        val bytes = responseBuffer.toByteArray()
        if (bytes.size < 5 || bytes[0].toInt() != 0) return

        val responseUID = littleEndianInt(bytes, 1)
        if (responseUID != activeRequestUID) {
            resetActiveResponse()
            requestNextNotification()
            return
        }

        var offset = 5
        while (offset + 3 <= bytes.size) {
            val attributeID = bytes[offset].toInt() and 0xFF
            val length = (bytes[offset + 1].toInt() and 0xFF) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8)
            if (offset + 3 + length > bytes.size) return
            responseAttributes[attributeID] = String(bytes, offset + 3, length, Charsets.UTF_8)
            offset += 3 + length
        }

        if (!responseAttributes.keys.containsAll(activeExpectedAttributes)) return

        val uid = activeRequestUID ?: return
        val metadata = pendingMetadata.remove(uid) ?: NotificationMetadata(
            NotificationEvent.ADDED,
            NotificationCategory.OTHER,
            0
        )
        val positiveLabel = if (metadata.flags and EVENT_FLAG_POSITIVE_ACTION != 0) {
            responseAttributes[6].orEmpty()
        } else ""
        val negativeLabel = if (metadata.flags and EVENT_FLAG_NEGATIVE_ACTION != 0) {
            responseAttributes[7].orEmpty()
        } else ""

        listener?.onNotification(
            AncsNotification(
                uid = uid,
                event = metadata.event,
                category = metadata.category,
                flags = metadata.flags,
                appIdentifier = responseAttributes[0].orEmpty(),
                title = responseAttributes[1].orEmpty().ifBlank { "Notification" },
                message = responseAttributes[3].orEmpty(),
                date = responseAttributes[5].orEmpty(),
                positiveActionLabel = positiveLabel,
                negativeActionLabel = negativeLabel
            )
        )

        resetActiveResponse()
        requestNextNotification()
    }

    private fun resetActiveResponse() {
        cancelRequestTimeout()
        activeRequestUID = null
        activeExpectedAttributes = emptySet()
        responseBuffer.reset()
        responseAttributes.clear()
    }

    @Synchronized
    private fun resetParser() {
        subscriptionStage = null
        restartSubscription = false
        subscriptionAttempts = 0
        requestAttempts = 0
        pendingMetadata.clear()
        requestQueue.clear()
        resetActiveResponse()
    }

    private fun writeCharacteristic(characteristic: BluetoothGattCharacteristic, data: ByteArray): Boolean {
        val gatt = bluetoothGatt ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                data,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            characteristic.value = data
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    private fun littleEndianInt(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }
}
