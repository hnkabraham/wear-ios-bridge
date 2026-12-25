package com.wearosios.companion

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.Card
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.Vignette
import androidx.wear.compose.material.VignettePosition
import com.wearosios.companion.ancs.AncsNotification
import com.wearosios.companion.ble.CentralManager
import com.wearosios.companion.data.BridgeCallState
import com.wearosios.companion.data.BridgeMediaState
import com.wearosios.companion.data.ContactSyncState
import com.wearosios.companion.data.WatchHealthState
import java.util.Locale

class MainActivity : ComponentActivity() {

    private var bridgeService by mutableStateOf<BridgeService?>(null)
    private var permissionDenied by mutableStateOf(false)
    private var isBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            bridgeService = (binder as? BridgeService.LocalBinder)?.getService()
            isBound = bridgeService != null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bridgeService = null
            isBound = false
        }
    }

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionDenied = !hasRequiredBluetoothPermissions()
        if (!permissionDenied) startBridgeAfterBackgroundSensorRequest()
    }

    private val requestBackgroundSensorPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        startAndBindBridgeService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WearApp(
                service = bridgeService,
                permissionDenied = permissionDenied,
                onRequestPermissions = ::requestNecessaryPermissions
            )
        }
        requestNecessaryPermissions()
    }

    override fun onStart() {
        super.onStart()
        if (hasRequiredBluetoothPermissions()) startAndBindBridgeService()
    }

    override fun onStop() {
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
            bridgeService = null
        }
        super.onStop()
    }

    private fun requestNecessaryPermissions() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_CONNECT
            permissions += Manifest.permission.BLUETOOTH_SCAN
        } else {
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
        }
        permissions += Manifest.permission.BODY_SENSORS
        permissions += Manifest.permission.ACTIVITY_RECOGNITION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }

        val missing = permissions.distinct().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            permissionDenied = false
            startBridgeAfterBackgroundSensorRequest()
        } else {
            requestPermissions.launch(missing.toTypedArray())
        }
    }

    private fun startBridgeAfterBackgroundSensorRequest() {
        val needsBackgroundSensors = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BODY_SENSORS_BACKGROUND) !=
            PackageManager.PERMISSION_GRANTED
        if (needsBackgroundSensors) {
            requestBackgroundSensorPermission.launch(Manifest.permission.BODY_SENSORS_BACKGROUND)
        } else {
            startAndBindBridgeService()
        }
    }

    private fun hasRequiredBluetoothPermissions(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return required.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun startAndBindBridgeService() {
        val intent = Intent(this, BridgeService::class.java)
        ContextCompat.startForegroundService(this, intent)
        if (!isBound) bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }
}

@Composable
fun WearApp(
    service: BridgeService?,
    permissionDenied: Boolean,
    onRequestPermissions: () -> Unit
) {
    MaterialTheme {
        if (service == null) {
            ServiceLoadingView(permissionDenied, onRequestPermissions)
        } else {
            BridgeDashboard(service)
        }
    }
}

@Composable
private fun ServiceLoadingView(permissionDenied: Boolean, onRequestPermissions: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = if (permissionDenied) "Bluetooth access is required" else "Starting iPhone Bridge...",
            style = MaterialTheme.typography.title3,
            textAlign = TextAlign.Center
        )
        if (permissionDenied) {
            Spacer(Modifier.height(12.dp))
            Button(onClick = onRequestPermissions) { Text("Allow") }
        }
    }
}

@Composable
private fun BridgeDashboard(service: BridgeService) {
    val connectionStatus by service.connectionStatus.collectAsState()
    val connectionState by service.connectionState.collectAsState()
    val scanning by service.isScanning.collectAsState()
    val ancs by service.ancsState.collectAsState()
    val health by service.healthState.collectAsState()
    val media by service.mediaState.collectAsState()
    val call by service.callState.collectAsState()
    val contacts by service.contactSyncState.collectAsState()
    val notifications by service.notifications.collectAsState()
    val icons by service.appIcons.collectAsState()
    val listState = rememberScalingLazyListState()
    val isReady = connectionState is CentralManager.ConnectionState.Ready

    Scaffold(
        timeText = { TimeText() },
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) }
    ) {
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(top = 32.dp, start = 8.dp, end = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item {
                Text(
                    text = "iPhone Bridge",
                    style = MaterialTheme.typography.title2,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            item { StatusCard("Connection", connectionStatus, isReady) }
            item {
                StatusCard(
                    title = "Notifications",
                    status = if (ancs.enabled) "Sharing enabled" else ancs.reason,
                    active = ancs.enabled
                )
            }

            call?.let { currentCall -> item { CallCard(currentCall) } }
            media?.let { currentMedia ->
                item { MediaCard(currentMedia, service::sendMediaCommand) }
            }

            item { HealthCard(health) }
            item { StatusCard("Contacts", "${contacts.status} · ${contacts.count}", !contacts.isSyncing) }

            item {
                CompactChip(
                    onClick = service::retryConnection,
                    label = { Text(if (isReady) "Check connection" else if (scanning) "Scanning..." else "Reconnect") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item {
                CompactChip(
                    onClick = service::syncNow,
                    enabled = isReady,
                    label = { Text("Sync health & contacts") },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            item {
                Text(
                    text = "Recent notifications",
                    style = MaterialTheme.typography.title3,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    textAlign = TextAlign.Center
                )
            }

            if (notifications.isEmpty()) {
                item {
                    Text(
                        text = if (ancs.enabled) "New iPhone notifications will appear here" else "Enable notification sharing on iPhone",
                        style = MaterialTheme.typography.body2,
                        color = MaterialTheme.colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                    )
                }
            } else {
                items(notifications, key = { it.uid }) { notification ->
                    NotificationCard(
                        notification = notification,
                        iconData = icons[notification.appIdentifier],
                        onAction = { positive -> service.performNotificationAction(notification.uid, positive) }
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusCard(title: String, status: String, active: Boolean) {
    Card(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(title, style = MaterialTheme.typography.caption1, color = MaterialTheme.colors.primary)
            Text(
                status,
                style = MaterialTheme.typography.body2,
                color = if (active) MaterialTheme.colors.onSurface else MaterialTheme.colors.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun HealthCard(health: WatchHealthState) {
    Card(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Health", style = MaterialTheme.typography.caption1, color = MaterialTheme.colors.primary)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${health.steps.toInt()} steps", style = MaterialTheme.typography.body2)
                Text(
                    if (health.heartRate > 0) "${health.heartRate.toInt()} bpm" else "-- bpm",
                    style = MaterialTheme.typography.body2
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${health.calories.toInt()} kcal", style = MaterialTheme.typography.caption2)
                Text(String.format(Locale.US, "%.1f km", health.distanceMeters / 1_000), style = MaterialTheme.typography.caption2)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${health.floors.toInt()} floors", style = MaterialTheme.typography.caption2)
                Text(
                    when {
                        health.isAsleep -> "Sleeping"
                        health.lastSleepMinutes > 0 ->
                            "Sleep ${health.lastSleepMinutes / 60}h ${health.lastSleepMinutes % 60}m"
                        else -> "Sleep --"
                    },
                    style = MaterialTheme.typography.caption2
                )
            }
            Text(health.status, style = MaterialTheme.typography.caption2, color = MaterialTheme.colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun CallCard(call: BridgeCallState) {
    Card(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text("Phone · ${call.state}", style = MaterialTheme.typography.caption1, color = MaterialTheme.colors.primary)
            Text(call.callerName.ifBlank { "Phone call" }, style = MaterialTheme.typography.title3, maxLines = 1)
            if (call.phoneNumber.isNotBlank()) Text(call.phoneNumber, style = MaterialTheme.typography.caption2)
        }
    }
}

@Composable
private fun MediaCard(media: BridgeMediaState, onCommand: (String) -> Unit) {
    Card(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Artwork(media.artworkBase64)
                Column(modifier = Modifier.weight(1f).padding(start = 8.dp)) {
                    Text(if (media.isPlaying) "Apple Music" else "Apple Music · Paused", style = MaterialTheme.typography.caption2, color = MaterialTheme.colors.primary)
                    Text(media.title, style = MaterialTheme.typography.body2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (media.artist.isNotBlank()) {
                        Text(media.artist, style = MaterialTheme.typography.caption2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactChip(
                    onClick = { onCommand(if (media.isPlaying) "pause" else "play") },
                    label = { Text(if (media.isPlaying) "Pause" else "Play") },
                    modifier = Modifier.weight(1f)
                )
                CompactChip(
                    onClick = { onCommand("next") },
                    label = { Text("Next") },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun Artwork(encoded: String?) {
    val bitmap = remember(encoded) {
        encoded?.let {
            runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull()?.let { bytes ->
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.size(36.dp).clip(CircleShape)
        )
    }
}

@Composable
private fun NotificationCard(
    notification: AncsNotification,
    iconData: ByteArray?,
    onAction: (Boolean) -> Unit
) {
    val bitmap = remember(iconData) {
        iconData?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    }
    Card(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.size(24.dp).clip(CircleShape)
                    )
                    Spacer(Modifier.size(7.dp))
                }
                Text(
                    notification.title,
                    style = MaterialTheme.typography.body2,
                    color = MaterialTheme.colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (notification.message.isNotBlank()) {
                Text(notification.message, style = MaterialTheme.typography.caption2, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            if (notification.positiveActionLabel.isNotBlank() || notification.negativeActionLabel.isNotBlank()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (notification.positiveActionLabel.isNotBlank()) {
                        CompactChip(
                            onClick = { onAction(true) },
                            label = { Text(notification.positiveActionLabel, maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (notification.negativeActionLabel.isNotBlank()) {
                        CompactChip(
                            onClick = { onAction(false) },
                            label = { Text(notification.negativeActionLabel, maxLines = 1) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}
