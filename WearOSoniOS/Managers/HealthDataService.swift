import Foundation
import CoreBluetooth

class HealthDataService: NSObject {
    // Custom UUIDs for the unified iOS peripheral transport.
    // FFF1 is reserved for encryption handshake; app payloads use FFF2.
    static let healthServiceUUID = BluetoothManager.appServiceUUID
    static let dataCharacteristicUUID = BluetoothManager.dataCharacteristicUUID

    private let healthKitManager: HealthKitManager
    private let deviceIDProvider: () -> UUID?
    var syncResultHandler: ((Wearosios_HealthEvent.EventType, String, Bool, String?) -> Void)?
    private var recentHashes: Set<String> = []
    private var inFlightHashes: Set<String> = []
    private var processedSyncIDs: Set<String>
    private let stateLock = NSLock()
    private let maxHashes = 200
    private let maxProcessedSyncIDs = 500

    init(healthKitManager: HealthKitManager, deviceIDProvider: @escaping () -> UUID?) {
        self.healthKitManager = healthKitManager
        self.deviceIDProvider = deviceIDProvider
        self.processedSyncIDs = Set(UserDefaults.standard.stringArray(forKey: "processedHealthSyncIDs") ?? [])
        super.init()
    }

    // MARK: - Parse Health Data

    func handleCharacteristicUpdate(_ characteristic: CBCharacteristic) {
        guard let data = characteristic.value else { return }

        // Decrypt data first
        let decryptedData: Data
        do {
            decryptedData = try EncryptionManager.shared.decrypt(data)
        } catch {
            AppLogger.error("Decryption failed, dropping health payload", category: .health, error: error)
            return
        }

        handleDecryptedPayload(decryptedData)
    }

    func handleDecryptedPayload(_ data: Data) {
        // Attempt to decode as HealthEvent Protobuf
        do {
            let event = try Wearosios_HealthEvent(serializedBytes: data)
            processHealthEvent(event)
        } catch {
            AppLogger.error("Failed to decode HealthEvent", category: .health, error: error)
        }
    }

    private func processHealthEvent(_ event: Wearosios_HealthEvent) {
        let date = Date(timeIntervalSince1970: TimeInterval(event.timestampMillis) / 1000.0)
        let startDate = Date(timeIntervalSince1970: TimeInterval(event.startTimestampMillis) / 1000.0)
        let endDate = Date(timeIntervalSince1970: TimeInterval(event.endTimestampMillis) / 1000.0)

        let syncID = event.metadata["sync_id"] ?? ""
        if !syncID.isEmpty, hasProcessedSyncID(syncID) {
            syncResultHandler?(event.type, syncID, true, nil)
            return
        }

        guard validate(event: event, at: date, startDate: startDate, endDate: endDate) else {
            AppLogger.warning("Dropping invalid or out-of-range health event (\(event.type))", category: .health)
            syncResultHandler?(event.type, syncID, false, "Health event is invalid or outside the accepted time range.")
            return
        }

        let hash = eventHash(event)
        switch reserveEvent(hash: hash) {
        case .duplicate:
            AppLogger.debug("Skipping duplicate health event", category: .health)
            rememberSuccessfulEvent(hash: hash, syncID: syncID)
            syncResultHandler?(event.type, syncID, true, nil)
            return
        case .inFlight:
            return
        case .reserved:
            break
        }

        Task {
            do {
                try await importEvent(event, date: date, startDate: startDate, endDate: endDate)
                rememberSuccessfulEvent(hash: hash, syncID: syncID)
                healthKitManager.recordReceivedMetric(type: event.type, value: event.value, date: date)
                healthKitManager.recordSyncCompletion()
                await persist(event: event, startDate: startDate, endDate: endDate, error: nil)
                syncResultHandler?(event.type, syncID, true, nil)
            } catch {
                releaseEvent(hash: hash)
                healthKitManager.recordSyncCompletion(error: error)
                await persist(event: event, startDate: startDate, endDate: endDate, error: error)
                syncResultHandler?(event.type, syncID, false, error.localizedDescription)
                AppLogger.error("Failed to import health event", category: .health, error: error)
            }
        }
    }

    private enum EventReservation {
        case reserved
        case duplicate
        case inFlight
    }

    private func hasProcessedSyncID(_ syncID: String) -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return processedSyncIDs.contains(syncID)
    }

    private func reserveEvent(hash: String) -> EventReservation {
        stateLock.lock()
        defer { stateLock.unlock() }
        if recentHashes.contains(hash) { return .duplicate }
        if inFlightHashes.contains(hash) { return .inFlight }
        inFlightHashes.insert(hash)
        return .reserved
    }

    private func releaseEvent(hash: String) {
        stateLock.lock()
        inFlightHashes.remove(hash)
        stateLock.unlock()
    }

    private func rememberSuccessfulEvent(hash: String, syncID: String) {
        var processedIDsToPersist: [String]?
        stateLock.lock()
        inFlightHashes.remove(hash)
        recentHashes.insert(hash)
        if recentHashes.count > maxHashes {
            recentHashes = Set(recentHashes.suffix(maxHashes))
        }

        if !syncID.isEmpty {
            processedSyncIDs.insert(syncID)
            if processedSyncIDs.count > maxProcessedSyncIDs {
                processedSyncIDs = Set(processedSyncIDs.suffix(maxProcessedSyncIDs))
            }
            processedIDsToPersist = Array(processedSyncIDs)
        }
        stateLock.unlock()

        if let processedIDsToPersist {
            UserDefaults.standard.set(processedIDsToPersist, forKey: "processedHealthSyncIDs")
        }
    }

    private func importEvent(
        _ event: Wearosios_HealthEvent,
        date: Date,
        startDate: Date,
        endDate: Date
    ) async throws {
        switch event.type {
        case .heartRate:
            try await healthKitManager.saveHeartRate(bpm: event.value, date: date)
        case .stepCount:
            try await healthKitManager.saveSteps(count: event.value, startDate: startDate, endDate: endDate)
        case .calories:
            try await healthKitManager.saveCalories(calories: event.value, startDate: startDate, endDate: endDate)
        case .distance:
            try await healthKitManager.saveDistance(meters: event.value, startDate: startDate, endDate: endDate)
        case .restingHeartRate:
            try await healthKitManager.saveRestingHeartRate(bpm: event.value, date: date)
        case .vo2Max:
            try await healthKitManager.saveVO2Max(value: event.value, date: date)
        case .flightsClimbed:
            try await healthKitManager.saveFlightsClimbed(count: event.value, startDate: startDate, endDate: endDate)
        case .sleepEnded:
            // The watch detects asleep/awake, not sleep stages.
            try await healthKitManager.saveSleepAnalysis(
                sleepStage: .asleepUnspecified,
                startDate: startDate,
                endDate: endDate
            )
        case .workoutStarted, .workoutEnded, .sleepStarted, .unknown, .UNRECOGNIZED:
            throw HealthDataImportError.unsupportedEventType
        }
    }

    @MainActor
    private func persist(
        event: Wearosios_HealthEvent,
        startDate: Date,
        endDate: Date,
        error: Error?
    ) {
        guard let deviceID = deviceIDProvider() else { return }
        let details = metricDetails(for: event.type)
        let record = PersistentHealthData(
            deviceId: deviceID,
            dataType: details.type,
            value: event.value,
            unit: details.unit,
            startDate: startDate,
            endDate: endDate,
            timestamp: Date(timeIntervalSince1970: TimeInterval(event.timestampMillis) / 1_000)
        )
        record.wasSynced = true
        record.syncedToHealthKit = error == nil
        record.errorMessage = error?.localizedDescription
        DataManager.shared.saveHealthData(record)
        if error == nil {
            DataManager.shared.incrementHealthDataCount(for: deviceID)
        }
    }

    private func metricDetails(for type: Wearosios_HealthEvent.EventType) -> (type: String, unit: String) {
        switch type {
        case .heartRate, .restingHeartRate: return ("heartRate", "bpm")
        case .stepCount: return ("steps", "count")
        case .calories: return ("calories", "kcal")
        case .distance: return ("distance", "m")
        case .vo2Max: return ("vo2Max", "mL/kg/min")
        case .flightsClimbed: return ("flights", "count")
        case .sleepEnded: return ("sleep", "min")
        default: return ("event", "")
        }
    }

    private func validate(
        event: Wearosios_HealthEvent,
        at date: Date,
        startDate: Date,
        endDate: Date
    ) -> Bool {
        let now = Date()
        let tooOld = date < now.addingTimeInterval(-60 * 60 * 24 * 30)
        let tooFuture = date > now.addingTimeInterval(60 * 5)
        if tooOld || tooFuture {
            return false
        }

        switch event.type {
        case .heartRate:
            return event.value >= 20 && event.value <= 240
        case .stepCount, .calories, .distance, .flightsClimbed:
            // HKQuantitySample(start:end:) raises NSInvalidArgumentException when start > end.
            return event.value >= 0 && startDate <= endDate
        case .restingHeartRate:
            return event.value >= 20 && event.value <= 120
        case .vo2Max:
            return event.value >= 10 && event.value <= 90
        case .sleepEnded:
            // A finished sleep between 10 minutes and 24 hours that doesn't end in the future.
            let duration = endDate.timeIntervalSince(startDate)
            return event.value > 0 && duration >= 10 * 60 && duration <= 24 * 60 * 60 &&
                endDate <= now.addingTimeInterval(60 * 5)
        default:
            return true
        }
    }

    private func eventHash(_ event: Wearosios_HealthEvent) -> String {
        return "\(event.type.rawValue)-\(event.timestampMillis)-\(event.startTimestampMillis)-\(event.endTimestampMillis)-\(event.value)"
    }
}

private enum HealthDataImportError: LocalizedError {
    case unsupportedEventType

    var errorDescription: String? {
        "This health event type is not supported by the bridge."
    }
}
