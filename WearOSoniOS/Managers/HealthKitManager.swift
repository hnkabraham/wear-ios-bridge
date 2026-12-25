import Foundation
import HealthKit
import Combine

class HealthKitManager: ObservableObject {
    @Published var isAuthorized = false
    @Published var lastSyncDate: Date?
    @Published var syncStatus: SyncStatus = .idle
    @Published var errorMessage: String?
    @Published private(set) var latestHeartRate: Double?
    @Published private(set) var todaySteps: Double = 0
    @Published private(set) var todayCalories: Double = 0
    @Published private(set) var todayDistanceMeters: Double = 0

    private let healthStore = HKHealthStore()

    enum SyncStatus {
        case idle
        case syncing
        case success
        case error
    }

    static let shared = HealthKitManager()

    private init() {
        restoreDashboardSnapshot()
        checkAuthorization()
    }

    func recordReceivedMetric(type: Wearosios_HealthEvent.EventType, value: Double, date: Date) {
        DispatchQueue.main.async {
            self.resetDashboardIfNeeded(for: date)
            self.syncStatus = .syncing
            self.errorMessage = nil

            switch type {
            case .heartRate, .restingHeartRate:
                self.latestHeartRate = value
            case .stepCount:
                self.todaySteps += value
            case .calories:
                self.todayCalories += value
            case .distance:
                self.todayDistanceMeters += value
            default:
                break
            }
            self.persistDashboardSnapshot(for: date)
        }
    }

    func recordSyncCompletion(error: Error? = nil) {
        DispatchQueue.main.async {
            if let error {
                self.syncStatus = .error
                self.errorMessage = error.localizedDescription
            } else {
                self.syncStatus = .success
                self.errorMessage = nil
                self.lastSyncDate = Date()
            }
        }
    }

    private func resetDashboardIfNeeded(for date: Date) {
        let defaults = UserDefaults.standard
        let storedDate = defaults.object(forKey: "healthDashboardDate") as? Date
        guard let storedDate, Calendar.current.isDate(storedDate, inSameDayAs: date) else {
            todaySteps = 0
            todayCalories = 0
            todayDistanceMeters = 0
            return
        }
    }

    private func persistDashboardSnapshot(for date: Date) {
        let defaults = UserDefaults.standard
        defaults.set(date, forKey: "healthDashboardDate")
        defaults.set(latestHeartRate, forKey: "healthDashboardHeartRate")
        defaults.set(todaySteps, forKey: "healthDashboardSteps")
        defaults.set(todayCalories, forKey: "healthDashboardCalories")
        defaults.set(todayDistanceMeters, forKey: "healthDashboardDistance")
    }

    private func restoreDashboardSnapshot() {
        let defaults = UserDefaults.standard
        guard let date = defaults.object(forKey: "healthDashboardDate") as? Date,
              Calendar.current.isDateInToday(date) else { return }

        if defaults.object(forKey: "healthDashboardHeartRate") != nil {
            latestHeartRate = defaults.double(forKey: "healthDashboardHeartRate")
        }
        todaySteps = defaults.double(forKey: "healthDashboardSteps")
        todayCalories = defaults.double(forKey: "healthDashboardCalories")
        todayDistanceMeters = defaults.double(forKey: "healthDashboardDistance")
        lastSyncDate = date
    }

    // MARK: - Authorization

    func requestAuthorization() async throws {
        // Check if HealthKit is available on this device
        guard HKHealthStore.isHealthDataAvailable() else {
            throw HealthKitError.notAvailable
        }

        // Create quantity type identifiers safely
        let quantityIdentifiers: [HKQuantityTypeIdentifier] = [
            .stepCount,
            .heartRate,
            .restingHeartRate,
            .activeEnergyBurned,
            .distanceWalkingRunning,
            .flightsClimbed,
            .vo2Max
        ]

        // Safely unwrap quantity types (some might not be available in simulator)
        let quantityTypes = Set(quantityIdentifiers.compactMap {
            HKQuantityType.quantityType(forIdentifier: $0)
        })

        let typesToWrite = Set<HKSampleType>(quantityTypes).union(Self.categoryTypesToWrite)
        try await healthStore.requestAuthorization(toShare: typesToWrite, read: [])

        await MainActor.run {
            self.isAuthorized = typesToWrite.allSatisfy {
                self.healthStore.authorizationStatus(for: $0) == .sharingAuthorized
            }
            if !self.isAuthorized {
                self.errorMessage = "Apple Health write access is required for every enabled metric."
            }
        }
    }

    private func checkAuthorization() {
        guard HKHealthStore.isHealthDataAvailable() else {
            isAuthorized = false
            return
        }

        let quantityIdentifiers: [HKQuantityTypeIdentifier] = [
            .stepCount,
            .heartRate,
            .restingHeartRate,
            .activeEnergyBurned,
            .distanceWalkingRunning,
            .flightsClimbed,
            .vo2Max
        ]
        let quantityTypes = quantityIdentifiers.compactMap {
            HKQuantityType.quantityType(forIdentifier: $0)
        }
        // Includes sleep, so users who granted access before sleep sync was added are
        // asked again and see the new permission.
        let typesToWrite: [HKSampleType] = quantityTypes + Array(Self.categoryTypesToWrite)
        let isAuthorized = !quantityTypes.isEmpty && typesToWrite.allSatisfy {
            healthStore.authorizationStatus(for: $0) == .sharingAuthorized
        }

        DispatchQueue.main.async {
            self.isAuthorized = isAuthorized
        }
    }

    // MARK: - Write Health Data

    func saveSteps(count: Double, startDate: Date, endDate: Date) async throws {
        let stepsType = HKQuantityType.quantityType(forIdentifier: .stepCount)!
        let stepsQuantity = HKQuantity(unit: HKUnit.count(), doubleValue: count)

        let sample = HKQuantitySample(
            type: stepsType,
            quantity: stepsQuantity,
            start: startDate,
            end: endDate
        )

        try await healthStore.save(sample)
    }

    func saveHeartRate(bpm: Double, date: Date) async throws {
        let heartRateType = HKQuantityType.quantityType(forIdentifier: .heartRate)!
        let heartRateQuantity = HKQuantity(
            unit: HKUnit(from: "count/min"),
            doubleValue: bpm
        )

        let sample = HKQuantitySample(
            type: heartRateType,
            quantity: heartRateQuantity,
            start: date,
            end: date
        )

        try await healthStore.save(sample)
    }

    func saveCalories(calories: Double, startDate: Date, endDate: Date) async throws {
        let caloriesType = HKQuantityType.quantityType(forIdentifier: .activeEnergyBurned)!
        let caloriesQuantity = HKQuantity(
            unit: HKUnit.kilocalorie(),
            doubleValue: calories
        )

        let sample = HKQuantitySample(
            type: caloriesType,
            quantity: caloriesQuantity,
            start: startDate,
            end: endDate
        )

        try await healthStore.save(sample)
    }

    func saveDistance(meters: Double, startDate: Date, endDate: Date) async throws {
        let distanceType = HKQuantityType.quantityType(forIdentifier: .distanceWalkingRunning)!
        let distanceQuantity = HKQuantity(unit: HKUnit.meter(), doubleValue: meters)

        let sample = HKQuantitySample(
            type: distanceType,
            quantity: distanceQuantity,
            start: startDate,
            end: endDate
        )

        try await healthStore.save(sample)
    }

    // MARK: - Sleep Tracking

    /// Category types the bridge writes, alongside the quantity types above.
    private static var categoryTypesToWrite: Set<HKSampleType> {
        Set([HKCategoryType.categoryType(forIdentifier: .sleepAnalysis)].compactMap { $0 })
    }

    func saveSleepAnalysis(
        sleepStage: HKCategoryValueSleepAnalysis,
        startDate: Date,
        endDate: Date
    ) async throws {
        let sleepType = HKCategoryType.categoryType(forIdentifier: .sleepAnalysis)!

        let sample = HKCategorySample(
            type: sleepType,
            value: sleepStage.rawValue,
            start: startDate,
            end: endDate
        )

        try await healthStore.save(sample)
    }

    func saveSleepSession(
        bedTime: Date,
        wakeTime: Date,
        sleepStages: [(stage: HKCategoryValueSleepAnalysis, start: Date, end: Date)]
    ) async throws {
        let sleepType = HKCategoryType.categoryType(forIdentifier: .sleepAnalysis)!

        let samples = sleepStages.map { stageData in
            HKCategorySample(
                type: sleepType,
                value: stageData.stage.rawValue,
                start: stageData.start,
                end: stageData.end
            )
        }

        try await healthStore.save(samples)
    }

    // MARK: - Advanced Metrics

    func saveVO2Max(value: Double, date: Date) async throws {
        let vo2MaxType = HKQuantityType.quantityType(forIdentifier: .vo2Max)!
        let vo2MaxQuantity = HKQuantity(
            unit: HKUnit(from: "ml/kg*min"),
            doubleValue: value
        )

        let sample = HKQuantitySample(
            type: vo2MaxType,
            quantity: vo2MaxQuantity,
            start: date,
            end: date
        )

        try await healthStore.save(sample)
    }

    func saveRestingHeartRate(bpm: Double, date: Date) async throws {
        let restingHRType = HKQuantityType.quantityType(forIdentifier: .restingHeartRate)!
        let restingHRQuantity = HKQuantity(
            unit: HKUnit(from: "count/min"),
            doubleValue: bpm
        )

        let sample = HKQuantitySample(
            type: restingHRType,
            quantity: restingHRQuantity,
            start: date,
            end: date
        )

        try await healthStore.save(sample)
    }

    func saveFlightsClimbed(count: Double, startDate: Date, endDate: Date) async throws {
        let flightsType = HKQuantityType.quantityType(forIdentifier: .flightsClimbed)!
        let flightsQuantity = HKQuantity(unit: HKUnit.count(), doubleValue: count)

        let sample = HKQuantitySample(
            type: flightsType,
            quantity: flightsQuantity,
            start: startDate,
            end: endDate
        )

        try await healthStore.save(sample)
    }

    func saveHeartRateVariability(sdnn: Double, date: Date) async throws {
        let hrvType = HKQuantityType.quantityType(forIdentifier: .heartRateVariabilitySDNN)!
        let hrvQuantity = HKQuantity(
            unit: HKUnit.secondUnit(with: .milli),
            doubleValue: sdnn
        )

        let sample = HKQuantitySample(
            type: hrvType,
            quantity: hrvQuantity,
            start: date,
            end: date
        )

        try await healthStore.save(sample)
    }

    func saveRespiratoryRate(breathsPerMinute: Double, date: Date) async throws {
        let respRateType = HKQuantityType.quantityType(forIdentifier: .respiratoryRate)!
        let respRateQuantity = HKQuantity(
            unit: HKUnit(from: "count/min"),
            doubleValue: breathsPerMinute
        )

        let sample = HKQuantitySample(
            type: respRateType,
            quantity: respRateQuantity,
            start: date,
            end: date
        )

        try await healthStore.save(sample)
    }

    // MARK: - Swimming Metrics

    func saveSwimmingDistance(meters: Double, startDate: Date, endDate: Date) async throws {
        let distanceType = HKQuantityType.quantityType(forIdentifier: .distanceSwimming)!
        let distanceQuantity = HKQuantity(unit: HKUnit.meter(), doubleValue: meters)

        let sample = HKQuantitySample(
            type: distanceType,
            quantity: distanceQuantity,
            start: startDate,
            end: endDate
        )

        try await healthStore.save(sample)
    }

    func saveSwimmingStrokeCount(strokes: Double, startDate: Date, endDate: Date, strokeStyle: HKSwimmingStrokeStyle) async throws {
        let strokeType = HKQuantityType.quantityType(forIdentifier: .swimmingStrokeCount)!
        let strokeQuantity = HKQuantity(unit: HKUnit.count(), doubleValue: strokes)

        let sample = HKQuantitySample(
            type: strokeType,
            quantity: strokeQuantity,
            start: startDate,
            end: endDate,
            metadata: [HKMetadataKeySwimmingStrokeStyle: strokeStyle.rawValue]
        )

        try await healthStore.save(sample)
    }

    // MARK: - Cycling Metrics

    func saveCyclingDistance(meters: Double, startDate: Date, endDate: Date) async throws {
        let distanceType = HKQuantityType.quantityType(forIdentifier: .distanceCycling)!
        let distanceQuantity = HKQuantity(unit: HKUnit.meter(), doubleValue: meters)

        let sample = HKQuantitySample(
            type: distanceType,
            quantity: distanceQuantity,
            start: startDate,
            end: endDate
        )

        try await healthStore.save(sample)
    }

    func saveCyclingPower(watts: Double, date: Date) async throws {
        let powerType = HKQuantityType.quantityType(forIdentifier: .cyclingPower)!
        let powerQuantity = HKQuantity(unit: HKUnit.watt(), doubleValue: watts)

        let sample = HKQuantitySample(
            type: powerType,
            quantity: powerQuantity,
            start: date,
            end: date
        )

        try await healthStore.save(sample)
    }

    func saveCyclingSpeed(metersPerSecond: Double, date: Date) async throws {
        let speedType = HKQuantityType.quantityType(forIdentifier: .cyclingSpeed)!
        let speedQuantity = HKQuantity(
            unit: HKUnit.meter().unitDivided(by: .second()),
            doubleValue: metersPerSecond
        )

        let sample = HKQuantitySample(
            type: speedType,
            quantity: speedQuantity,
            start: date,
            end: date
        )

        try await healthStore.save(sample)
    }

    func saveCyclingCadence(rpm: Double, date: Date) async throws {
        let cadenceType = HKQuantityType.quantityType(forIdentifier: .cyclingCadence)!
        let cadenceQuantity = HKQuantity(
            unit: HKUnit(from: "count/min"),
            doubleValue: rpm
        )

        let sample = HKQuantitySample(
            type: cadenceType,
            quantity: cadenceQuantity,
            start: date,
            end: date
        )

        try await healthStore.save(sample)
    }

    // MARK: - Batch Import

    func importHealthData(from batch: Wearosios_HealthDataBatch) async {
        await MainActor.run {
            self.syncStatus = .syncing
            self.errorMessage = nil
        }

        do {
            for event in batch.events {
                let date = Date(timeIntervalSince1970: TimeInterval(event.timestampMillis) / 1000.0)
                let startDate = Date(timeIntervalSince1970: TimeInterval(event.startTimestampMillis) / 1000.0)
                let endDate = Date(timeIntervalSince1970: TimeInterval(event.endTimestampMillis) / 1000.0)

                switch event.type {
                case .stepCount:
                    try await saveSteps(count: event.value, startDate: startDate, endDate: endDate)
                case .heartRate:
                    try await saveHeartRate(bpm: event.value, date: date)
                case .calories:
                    try await saveCalories(calories: event.value, startDate: startDate, endDate: endDate)
                case .distance:
                    try await saveDistance(meters: event.value, startDate: startDate, endDate: endDate)
                case .restingHeartRate:
                    try await saveRestingHeartRate(bpm: event.value, date: date)
                case .vo2Max:
                    try await saveVO2Max(value: event.value, date: date)
                case .flightsClimbed:
                    try await saveFlightsClimbed(count: event.value, startDate: startDate, endDate: endDate)
                default:
                    // Handle other types or ignore unknown
                    break
                }
            }

            await MainActor.run {
                self.syncStatus = .success
                self.lastSyncDate = Date()
            }
        } catch {
            await MainActor.run {
                self.syncStatus = .error
                self.errorMessage = "Failed to sync health data: \(error.localizedDescription)"
            }
        }
    }

    // MARK: - Read Health Data

    func getTodaySteps() async throws -> Double {
        let stepsType = HKQuantityType.quantityType(forIdentifier: .stepCount)!
        let now = Date()
        let startOfDay = Calendar.current.startOfDay(for: now)

        let predicate = HKQuery.predicateForSamples(
            withStart: startOfDay,
            end: now,
            options: .strictStartDate
        )

        return try await withCheckedThrowingContinuation { continuation in
            let query = HKStatisticsQuery(
                quantityType: stepsType,
                quantitySamplePredicate: predicate,
                options: .cumulativeSum
            ) { _, result, error in
                if let error = error {
                    continuation.resume(throwing: error)
                    return
                }

                let sum = result?.sumQuantity()?.doubleValue(for: HKUnit.count()) ?? 0
                continuation.resume(returning: sum)
            }

            healthStore.execute(query)
        }
    }
}

// MARK: - Errors

enum HealthKitError: LocalizedError {
    case notAvailable
    case notAuthorized
    case saveFailed

    var errorDescription: String? {
        switch self {
        case .notAvailable:
            return "HealthKit is not available on this device"
        case .notAuthorized:
            return "HealthKit access not authorized"
        case .saveFailed:
            return "Failed to save health data"
        }
    }
}
