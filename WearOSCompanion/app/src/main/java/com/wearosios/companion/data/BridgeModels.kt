package com.wearosios.companion.data

data class BridgeMediaState(
    val title: String,
    val artist: String,
    val album: String,
    val durationSeconds: Double,
    val elapsedSeconds: Double,
    val isPlaying: Boolean,
    val artworkBase64: String?
)

data class BridgeCallState(
    val id: String,
    val callerName: String,
    val phoneNumber: String,
    val direction: String,
    val state: String,
    val startedAtMillis: Long
)

data class ContactSyncState(
    val status: String = "Not synced",
    val count: Int = 0,
    val isSyncing: Boolean = false
)

data class WatchHealthState(
    val steps: Double = 0.0,
    val heartRate: Double = 0.0,
    val calories: Double = 0.0,
    val distanceMeters: Double = 0.0,
    val floors: Double = 0.0,
    val lastSleepMinutes: Long = 0,
    val isAsleep: Boolean = false,
    val status: String = "Waiting for health data"
)

data class HealthAcknowledgement(
    val metric: String,
    val syncID: String,
    val success: Boolean,
    val message: String
)

data class AncsState(
    val enabled: Boolean = false,
    val reason: String = "Checking notification sharing"
)
