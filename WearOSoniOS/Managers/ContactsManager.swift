import Foundation
import Contacts
import Combine
import CoreBluetooth

@MainActor
class ContactsManager: NSObject, ObservableObject {
    static let shared = ContactsManager()

    // MARK: - Published Properties
    @Published var contactPermissionGranted = false
    @Published var isSyncing = false
    @Published var syncProgress: Double = 0.0
    @Published var totalContacts = 0
    @Published var syncedContacts = 0
    @Published var lastSyncDate: Date?
    @Published var syncError: String?

    // MARK: - Constants
    private let batchSize = 20
    private let contactStore = CNContactStore()
    private let dataManager = DataManager.shared
    private let onlyWithPhoneKey = "contactSyncOnlyWithPhone"
    private let maxContactsKey = "contactSyncMax"
    // The watch that holds the last complete sync; missing while a full sync is unfinished.
    private let syncedWatchKey = "contactSyncWatchID"

    // MARK: - State
    private var lastSyncTimestamp: Date?
    private var contactChangeToken: String?

    var onlySyncContactsWithPhone: Bool {
        get { UserDefaults.standard.bool(forKey: onlyWithPhoneKey) }
        set { UserDefaults.standard.set(newValue, forKey: onlyWithPhoneKey) }
    }

    var maxContactsPerSync: Int {
        get {
            let value = UserDefaults.standard.integer(forKey: maxContactsKey)
            return value > 0 ? value : 500
        }
        set {
            UserDefaults.standard.set(max(50, newValue), forKey: maxContactsKey)
        }
    }

    override private init() {
        super.init()
        checkPermissionStatus()
        loadLastSyncInfo()
    }

    // MARK: - Permission Management

    func requestPermission() async throws {
        let status = CNContactStore.authorizationStatus(for: .contacts)

        if #available(iOS 18.0, *), status == .limited {
            contactPermissionGranted = true
            print("✅ Contacts permission granted (limited)")
            return
        }

        switch status {
        case .notDetermined:
            let granted = try await contactStore.requestAccess(for: .contacts)
            await MainActor.run {
                self.contactPermissionGranted = granted
            }
            if granted {
                print("✅ Contacts permission granted")
            } else {
                print("❌ Contacts permission denied")
            }

        case .authorized:
            await MainActor.run {
                self.contactPermissionGranted = true
            }
            print("✅ Contacts permission already granted")

        case .denied, .restricted:
            await MainActor.run {
                self.contactPermissionGranted = false
            }
            throw ContactsError.permissionDenied

        case .limited:
            if #available(iOS 18.0, *) {
                contactPermissionGranted = true
                print("✅ Contacts permission granted (limited)")
            } else {
                throw ContactsError.unknownError
            }

        @unknown default:
            throw ContactsError.unknownError
        }
    }

    func checkPermissionStatus() {
        let status = CNContactStore.authorizationStatus(for: .contacts)
        DispatchQueue.main.async {
            if #available(iOS 18.0, *) {
                self.contactPermissionGranted = status == .authorized || status == .limited
            } else {
                self.contactPermissionGranted = status == .authorized
            }
        }
    }

    // MARK: - Full Sync

    func performFullSync() async throws {
        guard contactPermissionGranted else {
            throw ContactsError.permissionDenied
        }

        guard !isSyncing else {
            print("⚠️ Sync already in progress")
            return
        }

        await MainActor.run {
            self.isSyncing = true
            self.syncProgress = 0.0
            self.syncError = nil
        }

        print("🔄 Starting full contact sync...")

        let watchID = BluetoothManager.shared.activeDeviceID?.uuidString
        // The first batch makes the watch drop its old list, so a sync that stops halfway has to be repeated.
        if watchID != nil {
            UserDefaults.standard.removeObject(forKey: syncedWatchKey)
        }

        do {
            // Fetch all contacts
            let contacts = Array(
                try fetchAllContacts()
                    .filter { shouldSync(contact: $0) }
                    .prefix(maxContactsPerSync)
            )

            await MainActor.run {
                self.totalContacts = contacts.count
                self.syncedContacts = 0
            }

            print("📇 Found \(contacts.count) contacts to sync")

            if contacts.isEmpty {
                try await sendContactBatch([], batchNumber: 1, totalBatches: 1)
            }

            let batches = contacts.chunked(into: batchSize)

            for (index, batch) in batches.enumerated() {
                try await processBatch(batch, batchNumber: index + 1, totalBatches: batches.count)

                // Update progress
                await MainActor.run {
                    self.syncedContacts += batch.count
                    self.syncProgress = self.totalContacts > 0
                        ? Double(self.syncedContacts) / Double(self.totalContacts)
                        : 1.0
                }

                // Small delay between batches to avoid overwhelming the system
                try await Task.sleep(nanoseconds: 100_000_000) // 0.1 seconds
            }

            let syncedIdentifiers = Set(contacts.map(\.identifier))
            for storedContact in dataManager.getAllContacts()
                where !syncedIdentifiers.contains(storedContact.identifier) {
                dataManager.deleteContact(identifier: storedContact.identifier)
            }

            // Save sync completion
            await saveSyncInfo()
            UserDefaults.standard.set(watchID, forKey: syncedWatchKey)

            await MainActor.run {
                self.lastSyncDate = Date()
                self.isSyncing = false
                self.syncProgress = 1.0
            }

            print("✅ Full contact sync completed: \(contacts.count) contacts")

        } catch {
            await MainActor.run {
                self.isSyncing = false
                self.syncError = error.localizedDescription
            }
            refreshStatistics()
            print("❌ Contact sync failed: \(error)")
            throw error
        }
    }

    // MARK: - Incremental Sync

    func performIncrementalSync() async throws {
        guard contactPermissionGranted else {
            throw ContactsError.permissionDenied
        }

        guard !isSyncing else {
            print("⚠️ Sync already in progress")
            return
        }

        // The stored contacts only say what the last watch received. A new or reinstalled watch has none.
        if let watchID = BluetoothManager.shared.activeDeviceID?.uuidString,
           watchID != UserDefaults.standard.string(forKey: syncedWatchKey) {
            try await performFullSync()
            return
        }

        print("🔄 Starting incremental contact sync...")

        await MainActor.run {
            self.isSyncing = true
            self.syncError = nil
        }

        do {
            // Get changes since last sync
            let changes = try await fetchContactChanges()

            print("📝 Found \(changes.added.count) new, \(changes.updated.count) updated, \(changes.deleted.count) deleted contacts")

            // Process additions
            if !changes.added.isEmpty {
                try await processContactAdditions(changes.added)
            }

            // Process updates
            if !changes.updated.isEmpty {
                try await processContactUpdates(changes.updated)
            }

            // Process deletions
            if !changes.deleted.isEmpty {
                try await processContactDeletions(changes.deleted)
            }

            // Save sync completion
            await saveSyncInfo()
            refreshStatistics()

            await MainActor.run {
                self.lastSyncDate = Date()
                self.isSyncing = false
            }

            print("✅ Incremental sync completed")

        } catch {
            await MainActor.run {
                self.isSyncing = false
                self.syncError = error.localizedDescription
            }
            refreshStatistics()
            print("❌ Incremental sync failed: \(error)")
            throw error
        }
    }

    // MARK: - Contact Fetching

    private func fetchAllContacts() throws -> [CNContact] {
        let keysToFetch: [CNKeyDescriptor] = [
            CNContactIdentifierKey as CNKeyDescriptor,
            CNContactGivenNameKey as CNKeyDescriptor,
            CNContactFamilyNameKey as CNKeyDescriptor,
            CNContactMiddleNameKey as CNKeyDescriptor,
            CNContactNicknameKey as CNKeyDescriptor,
            CNContactPhoneNumbersKey as CNKeyDescriptor,
            CNContactEmailAddressesKey as CNKeyDescriptor,
            CNContactImageDataKey as CNKeyDescriptor,
            CNContactThumbnailImageDataKey as CNKeyDescriptor,
            CNContactOrganizationNameKey as CNKeyDescriptor,
            CNContactJobTitleKey as CNKeyDescriptor,
            CNContactPostalAddressesKey as CNKeyDescriptor
        ]

        let request = CNContactFetchRequest(keysToFetch: keysToFetch)
        request.sortOrder = .givenName

        var contacts: [CNContact] = []

        try contactStore.enumerateContacts(with: request) { contact, _ in
            contacts.append(contact)
        }

        return contacts
    }

    private func fetchContactChanges() async throws -> (added: [CNContact], updated: [CNContact], deleted: [String]) {
        // For simplicity, we'll do a full comparison
        // In a production app, you'd use CNContactStoreDidChange notification
        // and maintain a proper change history

        let currentContacts = try fetchAllContacts()
        let storedContacts = dataManager.getAllContacts()
        let filteredCurrent = currentContacts.filter { shouldSync(contact: $0) }
        let syncBatch = Array(filteredCurrent.prefix(maxContactsPerSync))

        let currentIds = Set(syncBatch.map { $0.identifier })
        let storedIds = Set(storedContacts.map { $0.identifier })

        // Find new contacts
        let addedIds = currentIds.subtracting(storedIds)
        let added = syncBatch.filter { addedIds.contains($0.identifier) }

        // Find deleted contacts
        let deletedIds = storedIds.subtracting(currentIds)

        let storedByID = Dictionary(uniqueKeysWithValues: storedContacts.map { ($0.identifier, $0) })
        let commonIds = currentIds.intersection(storedIds)
        let updated = syncBatch.filter { contact in
            guard commonIds.contains(contact.identifier), let stored = storedByID[contact.identifier] else {
                return false
            }
            return !stored.wasSyncedToWatch || contactDiffers(contact, from: stored)
        }

        return (added: added, updated: updated, deleted: Array(deletedIds))
    }

    // MARK: - Batch Processing

    private func processBatch(_ contacts: [CNContact], batchNumber: Int, totalBatches: Int) async throws {
        print("📦 Processing batch \(batchNumber)/\(totalBatches) (\(contacts.count) contacts)")

        // Convert CNContacts to our data structure
        var contactDataArray: [[String: Any]] = []

        for contact in contacts {
            let contactData = convertContactToDict(contact)
            contactDataArray.append(contactData)

            // Save to local database
            let persistentContact = convertToPersistentContact(contact)
            await MainActor.run {
                dataManager.saveContact(persistentContact)
            }
        }

        // Send batch to watch
        try await sendContactBatch(contactDataArray, batchNumber: batchNumber, totalBatches: totalBatches)
        for contact in contacts {
            await MainActor.run {
                dataManager.markContactAsSynced(identifier: contact.identifier)
            }
        }
    }

    private func processContactAdditions(_ contacts: [CNContact]) async throws {
        print("➕ Processing \(contacts.count) new contacts")

        for contact in contacts {
            let contactData = convertContactToDict(contact)

            // Save to database
            let persistentContact = convertToPersistentContact(contact)
            await MainActor.run {
                dataManager.saveContact(persistentContact)
            }

            // Send to watch with CREATE action
            try await sendContactUpdate(contactData, action: "CREATE")
            dataManager.markContactAsSynced(identifier: contact.identifier)
        }
    }

    private func processContactUpdates(_ contacts: [CNContact]) async throws {
        print("🔄 Processing \(contacts.count) updated contacts")

        for contact in contacts {
            let contactData = convertContactToDict(contact)

            // Update in database
            let persistentContact = convertToPersistentContact(contact)
            await MainActor.run {
                dataManager.updateContact(persistentContact)
            }

            // Send to watch with UPDATE action
            try await sendContactUpdate(contactData, action: "UPDATE")
            dataManager.markContactAsSynced(identifier: contact.identifier)
        }
    }

    private func processContactDeletions(_ identifiers: [String]) async throws {
        print("🗑️ Processing \(identifiers.count) deleted contacts")

        for identifier in identifiers {
            // Keep the local row as a retry marker until transport accepts the deletion.
            let deleteData: [String: Any] = [
                "type": "contact_delete",
                "identifier": identifier,
                "timestamp": Int64(Date().timeIntervalSince1970 * 1000)
            ]

            try await sendContactUpdate(deleteData, action: "DELETE")
            dataManager.deleteContact(identifier: identifier)
        }
    }

    // MARK: - Data Conversion

    private func shouldSync(contact: CNContact) -> Bool {
        if onlySyncContactsWithPhone && contact.phoneNumbers.isEmpty {
            return false
        }
        return true
    }

    private func contactDiffers(_ contact: CNContact, from stored: PersistentContact) -> Bool {
        let phoneNumbers = contact.phoneNumbers.map { $0.value.stringValue }
        let emailAddresses = contact.emailAddresses.map { $0.value as String }
        return contact.givenName != stored.givenName ||
            contact.familyName != stored.familyName ||
            contact.middleName != (stored.middleName ?? "") ||
            contact.nickname != (stored.nickname ?? "") ||
            contact.organizationName != (stored.organizationName ?? "") ||
            contact.jobTitle != (stored.jobTitle ?? "") ||
            phoneNumbers != stored.phoneNumbers ||
            emailAddresses != stored.emailAddresses ||
            contact.thumbnailImageData != stored.photoData
    }

    private func convertContactToDict(_ contact: CNContact) -> [String: Any] {
        var dict: [String: Any] = [
            "identifier": contact.identifier,
            "givenName": contact.givenName,
            "familyName": contact.familyName,
            "middleName": contact.middleName,
            "nickname": contact.nickname,
            "organizationName": contact.organizationName,
            "jobTitle": contact.jobTitle
        ]

        // Phone numbers
        let phoneNumbers = contact.phoneNumbers.map { phoneNumber in
            return [
                "label": phoneNumber.label ?? "Other",
                "number": phoneNumber.value.stringValue
            ]
        }
        dict["phoneNumbers"] = phoneNumbers

        // Email addresses
        let emails = contact.emailAddresses.map { email in
            return [
                "label": email.label ?? "Other",
                "address": email.value as String
            ]
        }
        dict["emailAddresses"] = emails

        // Photo (thumbnail)
        if let photoData = contact.thumbnailImageData, photoData.count <= 12_000 {
            dict["photoData"] = photoData.base64EncodedString()
        }

        // Postal addresses
        let addresses = contact.postalAddresses.map { address in
            let postal = address.value
            return [
                "label": address.label ?? "Other",
                "street": postal.street,
                "city": postal.city,
                "state": postal.state,
                "postalCode": postal.postalCode,
                "country": postal.country
            ]
        }
        dict["postalAddresses"] = addresses

        return dict
    }

    private func convertToPersistentContact(_ contact: CNContact) -> PersistentContact {
        let phoneNumbers = contact.phoneNumbers.map { $0.value.stringValue }
        let emails = contact.emailAddresses.map { $0.value as String }

        return PersistentContact(
            identifier: contact.identifier,
            givenName: contact.givenName,
            familyName: contact.familyName,
            middleName: contact.middleName,
            nickname: contact.nickname,
            phoneNumbers: phoneNumbers,
            emailAddresses: emails,
            photoData: contact.thumbnailImageData,
            organizationName: contact.organizationName,
            jobTitle: contact.jobTitle
        )
    }

    // MARK: - Bluetooth Transmission

    private func sendContactBatch(_ contacts: [[String: Any]], batchNumber: Int, totalBatches: Int) async throws {
        guard BluetoothManager.shared.hasActiveConnection else {
            throw ContactsError.bluetoothError
        }

        let batchData: [String: Any] = [
            "type": "contact_batch",
            "batchNumber": batchNumber,
            "totalBatches": totalBatches,
            "contacts": contacts,
            "timestamp": Int64(Date().timeIntervalSince1970 * 1000)
        ]

        try BluetoothManager.shared.sendDataToConnectedWatch(batchData)

        print("📤 Sent batch \(batchNumber)/\(totalBatches) to watch")
    }

    private func sendContactUpdate(_ contactData: [String: Any], action: String) async throws {
        guard BluetoothManager.shared.hasActiveConnection else {
            throw ContactsError.bluetoothError
        }

        var updateData = contactData
        updateData["type"] = "contact_\(action.lowercased())"
        updateData["action"] = action
        updateData["timestamp"] = Int64(Date().timeIntervalSince1970 * 1000)

        try BluetoothManager.shared.sendDataToConnectedWatch(updateData)

        print("📤 Sent \(action) update to watch")
    }

    // MARK: - Persistence

    private func loadLastSyncInfo() {
        if let timestamp = UserDefaults.standard.object(forKey: "lastContactSyncTimestamp") as? Date {
            DispatchQueue.main.async {
                self.lastSyncDate = timestamp
            }
        }

        if let token = UserDefaults.standard.string(forKey: "contactChangeToken") {
            contactChangeToken = token
        }
    }

    private func saveSyncInfo() async {
        let now = Date()
        UserDefaults.standard.set(now, forKey: "lastContactSyncTimestamp")

        await MainActor.run {
            self.lastSyncTimestamp = now
        }

        print("💾 Saved contact sync info")
    }

    func refreshStatistics() {
        let contacts = dataManager.getAllContacts()
        totalContacts = contacts.count
        syncedContacts = contacts.filter(\.wasSyncedToWatch).count
    }

    // MARK: - Testing

    func getContactStats() -> (total: Int, synced: Int, lastSync: Date?) {
        return (
            total: totalContacts,
            synced: syncedContacts,
            lastSync: lastSyncDate
        )
    }
}

// MARK: - Errors

enum ContactsError: Error, LocalizedError {
    case permissionDenied
    case fetchFailed
    case syncFailed
    case bluetoothError
    case unknownError

    var errorDescription: String? {
        switch self {
        case .permissionDenied:
            return "Contacts permission denied. Please enable in Settings."
        case .fetchFailed:
            return "Failed to fetch contacts from device."
        case .syncFailed:
            return "Contact synchronization failed."
        case .bluetoothError:
            return "Failed to send contacts via Bluetooth."
        case .unknownError:
            return "An unknown error occurred."
        }
    }
}

// MARK: - Array Extension for Chunking

extension Array {
    func chunked(into size: Int) -> [[Element]] {
        return stride(from: 0, to: count, by: size).map {
            Array(self[$0 ..< Swift.min($0 + size, count)])
        }
    }
}
