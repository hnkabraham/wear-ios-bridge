#if !SWIFT_PACKAGE // xtool builds use PersistentModels+Expanded.swift
import Foundation
import SwiftData
import CoreBluetooth

@Model
final class PersistentDevice {
    // Identifiers
    @Attribute(.unique) var id: UUID
    var peripheralIdentifier: String // UUID string of CBPeripheral

    // Device Information
    var name: String
    var modelName: String?
    var manufacturer: String?
    var firmwareVersion: String?
    var batteryLevel: Int

    // Connection State (not persisted, will be updated on app launch)
    var isConnected: Bool
    var lastConnectedDate: Date?
    var lastDisconnectedDate: Date?

    // Pairing & Security
    var isPaired: Bool
    var pairingDate: Date?
    var encryptionEnabled: Bool
    var sharedSecretKey: Data? // Encrypted key storage

    // Capabilities
    var supportsNotifications: Bool
    var supportsHealthData: Bool
    var supportsCallHandling: Bool
    var supportsMediaControl: Bool

    // Statistics
    var totalConnectionTime: TimeInterval
    var totalNotificationsSent: Int
    var totalHealthDataSynced: Int

    // Metadata
    var createdDate: Date
    var lastModifiedDate: Date

    // Notification Settings
    var notificationsEnabled: Bool
    var notificationCategories: [String] // Allowed app bundle IDs

    init(
        id: UUID = UUID(),
        peripheralIdentifier: String,
        name: String,
        modelName: String? = nil,
        manufacturer: String? = nil,
        batteryLevel: Int = 0,
        isConnected: Bool = false,
        isPaired: Bool = false,
        encryptionEnabled: Bool = false,
        supportsNotifications: Bool = true,
        supportsHealthData: Bool = true,
        supportsCallHandling: Bool = false,
        supportsMediaControl: Bool = false
    ) {
        self.id = id
        self.peripheralIdentifier = peripheralIdentifier
        self.name = name
        self.modelName = modelName
        self.manufacturer = manufacturer
        self.firmwareVersion = nil
        self.batteryLevel = batteryLevel
        self.isConnected = isConnected
        self.lastConnectedDate = nil
        self.lastDisconnectedDate = nil
        self.isPaired = isPaired
        self.pairingDate = isPaired ? Date() : nil
        self.encryptionEnabled = encryptionEnabled
        self.sharedSecretKey = nil
        self.supportsNotifications = supportsNotifications
        self.supportsHealthData = supportsHealthData
        self.supportsCallHandling = supportsCallHandling
        self.supportsMediaControl = supportsMediaControl
        self.totalConnectionTime = 0
        self.totalNotificationsSent = 0
        self.totalHealthDataSynced = 0
        self.createdDate = Date()
        self.lastModifiedDate = Date()
        self.notificationsEnabled = true
        self.notificationCategories = []
    }

    // Helper to convert from WearOSDevice
    convenience init(from device: WearOSDevice) {
        self.init(
            id: device.id,
            peripheralIdentifier: device.peripheral.identifier.uuidString,
            name: device.name,
            batteryLevel: device.batteryLevel ?? 0,
            isConnected: device.connectionState == .connected,
            isPaired: true
        )
    }
}

@Model
final class PersistentNotification {
    @Attribute(.unique) var id: UUID
    var deviceId: UUID // Foreign key to PersistentDevice
    var sourceIdentifier: String?

    var appBundleId: String
    var appName: String
    var title: String
    var message: String
    var timestamp: Date
    var category: String

    var wasSent: Bool
    var wasDelivered: Bool
    var wasRead: Bool
    var wasDismissed: Bool

    var errorMessage: String?

    init(
        id: UUID = UUID(),
        deviceId: UUID,
        sourceIdentifier: String? = nil,
        appBundleId: String,
        appName: String,
        title: String,
        message: String,
        timestamp: Date = Date(),
        category: String = "default"
    ) {
        self.id = id
        self.deviceId = deviceId
        self.sourceIdentifier = sourceIdentifier
        self.appBundleId = appBundleId
        self.appName = appName
        self.title = title
        self.message = message
        self.timestamp = timestamp
        self.category = category
        self.wasSent = false
        self.wasDelivered = false
        self.wasRead = false
        self.wasDismissed = false
        self.errorMessage = nil
    }
}

@Model
final class PersistentHealthData {
    @Attribute(.unique) var id: UUID
    var deviceId: UUID // Foreign key to PersistentDevice

    var dataType: String // "steps", "heartRate", "calories", etc.
    var value: Double
    var unit: String
    var startDate: Date
    var endDate: Date
    var timestamp: Date

    var wasSynced: Bool
    var syncedToHealthKit: Bool
    var errorMessage: String?

    init(
        id: UUID = UUID(),
        deviceId: UUID,
        dataType: String,
        value: Double,
        unit: String,
        startDate: Date,
        endDate: Date,
        timestamp: Date = Date()
    ) {
        self.id = id
        self.deviceId = deviceId
        self.dataType = dataType
        self.value = value
        self.unit = unit
        self.startDate = startDate
        self.endDate = endDate
        self.timestamp = timestamp
        self.wasSynced = false
        self.syncedToHealthKit = false
        self.errorMessage = nil
    }
}

@Model
final class PersistentContact {
    @Attribute(.unique) var identifier: String // CNContact identifier

    // Basic Information
    var givenName: String
    var familyName: String
    var middleName: String?
    var nickname: String?

    // Contact Methods
    var phoneNumbers: [String] // Array of phone number strings
    var emailAddresses: [String] // Array of email strings

    // Additional Info
    var organizationName: String?
    var jobTitle: String?

    // Photo
    var photoData: Data? // Thumbnail image data
    var hasPhoto: Bool

    // Sync State
    var lastSyncDate: Date
    var wasSyncedToWatch: Bool
    var syncError: String?

    // Metadata
    var createdDate: Date
    var lastModifiedDate: Date

    init(
        identifier: String,
        givenName: String,
        familyName: String,
        middleName: String? = nil,
        nickname: String? = nil,
        phoneNumbers: [String] = [],
        emailAddresses: [String] = [],
        photoData: Data? = nil,
        organizationName: String? = nil,
        jobTitle: String? = nil
    ) {
        self.identifier = identifier
        self.givenName = givenName
        self.familyName = familyName
        self.middleName = middleName
        self.nickname = nickname
        self.phoneNumbers = phoneNumbers
        self.emailAddresses = emailAddresses
        self.photoData = photoData
        self.hasPhoto = photoData != nil
        self.organizationName = organizationName
        self.jobTitle = jobTitle
        self.lastSyncDate = Date()
        self.wasSyncedToWatch = false
        self.syncError = nil
        self.createdDate = Date()
        self.lastModifiedDate = Date()
    }

    // Computed property for display name
    var displayName: String {
        let fullName = [givenName, middleName, familyName]
            .compactMap { $0 }
            .filter { !$0.isEmpty }
            .joined(separator: " ")
        return fullName.isEmpty ? (nickname ?? "Unknown") : fullName
    }

    // Helper to check if contact has been modified
    func wasModifiedSince(_ date: Date) -> Bool {
        return lastModifiedDate > date
    }
}

@Model
final class PersistentCall {
    @Attribute(.unique) var id: UUID

    // Call Information
    var phoneNumber: String?
    var contactName: String?
    var direction: String // "incoming" or "outgoing"
    var state: String // "ringing", "connecting", "connected", "ended", "failed"

    // Timing
    var startTime: Date
    var endTime: Date?
    var duration: TimeInterval?

    // Metadata
    var wasSentToWatch: Bool
    var wasAnsweredFromWatch: Bool
    var wasDeclinedFromWatch: Bool

    // Statistics
    var createdDate: Date

    init(
        id: UUID = UUID(),
        phoneNumber: String? = nil,
        contactName: String? = nil,
        direction: String,
        state: String,
        startTime: Date,
        endTime: Date? = nil,
        duration: TimeInterval? = nil
    ) {
        self.id = id
        self.phoneNumber = phoneNumber
        self.contactName = contactName
        self.direction = direction
        self.state = state
        self.startTime = startTime
        self.endTime = endTime
        self.duration = duration
        self.wasSentToWatch = false
        self.wasAnsweredFromWatch = false
        self.wasDeclinedFromWatch = false
        self.createdDate = Date()
    }

    // Computed property for display
    var displayName: String {
        return contactName ?? phoneNumber ?? "Unknown"
    }

    var formattedDuration: String {
        guard let duration = duration else { return "N/A" }
        let minutes = Int(duration) / 60
        let seconds = Int(duration) % 60
        return String(format: "%d:%02d", minutes, seconds)
    }
}
#endif
