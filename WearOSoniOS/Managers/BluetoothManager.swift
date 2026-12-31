import Foundation
import CoreBluetooth
import Combine
import OSLog

class BluetoothManager: NSObject, ObservableObject {
    // MARK: - Published Properties
    @Published var discoveredDevices: [WearOSDevice] = []
    @Published var connectedDevice: WearOSDevice?
    @Published var isScanning = false
    @Published var isAdvertising = false
    @Published var isWatchCentralConnected = false
    @Published var isSecureSessionReady = false
    @Published var bluetoothState: CBManagerState = .unknown
    @Published var errorMessage: String?
    @Published var healthDataSyncEnabled = false
    @Published var connectionStatus: String = "Disconnected"
    @Published var connectedWatchName = "Wear OS Watch"
    @Published var connectedWatchModel: String?
    @Published var connectedWatchBatteryLevel: Int?
    @Published var activeDeviceID: UUID?
    @Published var lastMessageDate: Date?

    var hasActiveConnection: Bool {
        isSecureSessionReady
    }

    // MARK: - CoreBluetooth Managers
    private var centralManager: CBCentralManager!
    private var peripheralManager: CBPeripheralManager!
    
    // MARK: - Services & Characteristics
    // The Service UUID that we advertise so the Watch can find us
    static let appServiceUUID = CBUUID(string: "0000FFF0-0000-1000-8000-00805F9B34FB")
    static let handshakeCharacteristicUUID = CBUUID(string: "0000FFF1-0000-1000-8000-00805F9B34FB")
    static let dataCharacteristicUUID = CBUUID(string: "0000FFF2-0000-1000-8000-00805F9B34FB")
    
    private var handshakeCharacteristic: CBMutableCharacteristic?
    private var dataCharacteristic: CBMutableCharacteristic?

    // MARK: - Internal State
    private var deviceMap: [UUID: WearOSDevice] = [:]
    private var scanTimer: Timer?
    private var healthDataService: HealthDataService!
    private var notificationManager: NotificationManager!
    private let incomingFrameAssembler = BLEFrameAssembler()
    private let incomingHandshakeAssembler = BLEFrameAssembler()
    private var centralSubscriptions: [CBCentral: Set<CBUUID>] = [:]
    private var serverUpdateQueue: [Data] = []
    private var serverUpdateIndex = 0
    private var isPeripheralServiceRegistered = false
    private var shouldStartAdvertising = false

    static let shared = BluetoothManager()

    override init() {
        super.init()
        // Initialize Managers
        centralManager = CBCentralManager(
            delegate: self,
            queue: nil,
            options: [
                CBCentralManagerOptionShowPowerAlertKey: true,
                CBCentralManagerOptionRestoreIdentifierKey: "com.wearosios.bluetooth.central"
            ]
        )
        peripheralManager = CBPeripheralManager(
            delegate: self,
            queue: nil,
            options: [
                CBPeripheralManagerOptionRestoreIdentifierKey: "com.wearosios.bluetooth.peripheral"
            ]
        )
        
        // Initialize Services
        healthDataService = HealthDataService(
            healthKitManager: HealthKitManager.shared,
            deviceIDProvider: { [weak self] in self?.activeDeviceID }
        )
        healthDataService.syncResultHandler = { [weak self] type, syncID, success, message in
            DispatchQueue.main.async {
                try? self?.sendDataToConnectedWatch([
                    "type": "health_ack",
                    "metric": type.rawValue,
                    "syncId": syncID,
                    "success": success,
                    "message": message ?? ""
                ])
            }
        }
        notificationManager = NotificationManager.shared
    }

    // MARK: - Central Logic (Scanning)

    func startScanning() {
        guard bluetoothState == .poweredOn else {
            errorMessage = "Bluetooth is not available."
            AppLogger.warning("Cannot start scanning - Bluetooth not powered on. State: \(bluetoothState.rawValue)", category: .bluetooth)
            return
        }

        isScanning = true
        discoveredDevices.removeAll()
        deviceMap.removeAll()
        errorMessage = nil

        AppLogger.logBluetoothScan(started: true)
        AppLogger.debug("Cleared \(discoveredDevices.count) devices from cache", category: .bluetooth)

        // Scan for devices advertising our service OR known WearOS services
        centralManager.scanForPeripherals(withServices: nil, options: [
            CBCentralManagerScanOptionAllowDuplicatesKey: true
        ])

        // Auto-stop
        scanTimer?.invalidate()
        scanTimer = Timer.scheduledTimer(withTimeInterval: 30.0, repeats: false) { [weak self] _ in
            AppLogger.info("Scan timer expired (30s) - auto-stopping", category: .bluetooth)
            self?.stopScanning()
        }
    }

    func stopScanning() {
        isScanning = false
        centralManager.stopScan()
        scanTimer?.invalidate()
        scanTimer = nil

        AppLogger.logBluetoothScan(started: false)
        AppLogger.info("Found \(discoveredDevices.count) devices during scan", category: .bluetooth)
    }

    func connect(to device: WearOSDevice) {
        stopScanning()
        device.connectionState = .connecting
        connectionStatus = "Connecting to \(device.name)..."

        AppLogger.event("Initiating connection to '\(device.name)' (UUID: \(device.peripheral.identifier))", category: .bluetooth)
        centralManager.connect(device.peripheral, options: nil)
    }

    func disconnect(from device: WearOSDevice) {
        device.connectionState = .disconnecting
        connectionStatus = "Disconnecting..."

        AppLogger.event("Disconnecting from '\(device.name)'", category: .bluetooth)
        centralManager.cancelPeripheralConnection(device.peripheral)
    }
    
    // MARK: - Peripheral Logic (Advertising)
    
    func startAdvertising() {
        guard peripheralManager.state == .poweredOn else {
            AppLogger.warning("Cannot start advertising - Peripheral manager not powered on", category: .bluetooth)
            return
        }

        if peripheralManager.isAdvertising {
            isAdvertising = true
            return
        }

        shouldStartAdvertising = true
        setupPeripheralServices()

        guard isPeripheralServiceRegistered else { return }

        let advertisementData: [String: Any] = [
            CBAdvertisementDataServiceUUIDsKey: [Self.appServiceUUID],
            CBAdvertisementDataLocalNameKey: "WearOS Bridge"
        ]

        peripheralManager.startAdvertising(advertisementData)
    }

    func stopAdvertising() {
        shouldStartAdvertising = false
        peripheralManager.stopAdvertising()
        isAdvertising = false
        AppLogger.info("Stopped advertising", category: .bluetooth)
    }

    func persistCurrentSession() {
        guard let id = activeDeviceID else { return }
        Task { @MainActor in
            DataManager.shared.saveBridgeDevice(
                id: id,
                name: connectedWatchName,
                modelName: connectedWatchModel,
                manufacturer: nil,
                firmwareVersion: nil,
                batteryLevel: connectedWatchBatteryLevel ?? 0,
                isConnected: isSecureSessionReady
            )
        }
    }

    func restartBridgeConnection() {
        if let connectedDevice {
            disconnect(from: connectedDevice)
        }

        peripheralManager.stopAdvertising()
        peripheralManager.removeAllServices()
        handshakeCharacteristic = nil
        dataCharacteristic = nil
        isPeripheralServiceRegistered = false
        isAdvertising = false
        endWatchSession()
        connectionStatus = "Restarting bridge..."

        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
            self?.startAdvertising()
            self?.connectionStatus = "Waiting for watch"
        }
    }

    private func endWatchSession() {
        let previousDeviceID = activeDeviceID
        centralSubscriptions.removeAll()
        serverUpdateQueue.removeAll(keepingCapacity: true)
        serverUpdateIndex = 0
        incomingFrameAssembler.reset()
        incomingHandshakeAssembler.reset()
        EncryptionManager.shared.resetSession()

        isWatchCentralConnected = false
        isSecureSessionReady = false
        activeDeviceID = nil
        connectedWatchBatteryLevel = nil
        ANCSManager.shared.updateSystemShareStatus(false)

        if let previousDeviceID {
            Task { @MainActor in
                DataManager.shared.updateBridgeDeviceConnection(id: previousDeviceID, isConnected: false)
            }
        }
    }
    
    private func setupPeripheralServices(force: Bool = false) {
        if !force, handshakeCharacteristic != nil, dataCharacteristic != nil {
            return
        }

        peripheralManager.removeAllServices()
        isPeripheralServiceRegistered = false

        AppLogger.debug("Setting up peripheral services", category: .bluetooth)

        // Handshake Characteristic (Read/Write)
        handshakeCharacteristic = CBMutableCharacteristic(
            type: Self.handshakeCharacteristicUUID,
            properties: [.read, .write, .notify, .notifyEncryptionRequired],
            value: nil,
            permissions: [.readEncryptionRequired, .writeEncryptionRequired]
        )

        // Data Characteristic (Notify/Write)
        dataCharacteristic = CBMutableCharacteristic(
            type: Self.dataCharacteristicUUID,
            properties: [.write, .notify, .notifyEncryptionRequired],
            value: nil,
            permissions: [.writeEncryptionRequired]
        )

        // Main Service
        let service = CBMutableService(type: Self.appServiceUUID, primary: true)
        service.characteristics = [handshakeCharacteristic!, dataCharacteristic!]

        peripheralManager.add(service)
        AppLogger.success("Added peripheral service with 2 characteristics (Handshake, Data)", category: .bluetooth)
    }
    
    // MARK: - Data Transmission
    
    func sendDataToWatch(_ data: [String: Any], device: WearOSDevice) {
        do {
            // Serialize to JSON
            let jsonData = try JSONSerialization.data(withJSONObject: data, options: [])
            AppLogger.debug("Serialized message to JSON (\(jsonData.count) bytes)", category: .bluetooth)
            if isWatchCentralConnected {
                try sendPayloadToSubscribedWatch(jsonData)
            } else {
                try sendPayloadToWatch(jsonData, device: device)
            }
        } catch {
            AppLogger.error("Failed to send data to watch", category: .bluetooth, error: error)
        }
    }

    func sendDataToConnectedWatch(_ data: [String: Any]) throws {
        let jsonData = try JSONSerialization.data(withJSONObject: data, options: [])
        AppLogger.debug("Serialized message to JSON (\(jsonData.count) bytes)", category: .bluetooth)

        if isWatchCentralConnected {
            try sendPayloadToSubscribedWatch(jsonData)
            return
        }

        guard let connectedDevice else {
            AppLogger.warning("No active watch connection for outbound message", category: .bluetooth)
            throw EncryptionError.noSession
        }

        try sendPayloadToWatch(jsonData, device: connectedDevice)
    }

    private func sendPayloadToWatch(_ payload: Data, device: WearOSDevice) throws {
        guard EncryptionManager.shared.hasSharedSecret() else {
            AppLogger.error("Cannot send data - encryption handshake not complete", category: .encryption)
            throw EncryptionError.noSession
        }

        guard let characteristic = findDataCharacteristic(for: device) else {
            AppLogger.error("Data characteristic not found for device '\(device.name)'", category: .bluetooth)
            throw EncryptionError.noSession
        }

        let encrypted = try EncryptionManager.shared.encrypt(payload)
        AppLogger.logEncryption(operation: "encrypt", dataSize: encrypted.count)

        // MTU-aware chunking
        let mtu = device.peripheral.maximumWriteValueLength(for: .withResponse)
        let chunks = BLEFramer.chunk(data: encrypted, preferredMTU: mtu)
        for chunk in chunks {
            device.peripheral.writeValue(chunk, for: characteristic, type: .withResponse)
        }
        AppLogger.success("Sent \(encrypted.count) encrypted bytes in \(chunks.count) chunk(s) to '\(device.name)'", category: .bluetooth)
    }

    private func sendPayloadToSubscribedWatch(_ payload: Data) throws {
        guard isSecureSessionReady, EncryptionManager.shared.hasSharedSecret() else {
            AppLogger.error("Cannot send data - encryption handshake not complete", category: .encryption)
            throw EncryptionError.noSession
        }

        let subscribers = centralSubscriptions.compactMap { central, characteristics in
            characteristics.contains(Self.dataCharacteristicUUID) ? central : nil
        }
        guard let dataCharacteristic, !subscribers.isEmpty else {
            AppLogger.error("No subscribed watch central for outbound data", category: .bluetooth)
            throw EncryptionError.noSession
        }

        let encrypted = try EncryptionManager.shared.encrypt(payload)
        AppLogger.logEncryption(operation: "encrypt", dataSize: encrypted.count)

        let mtu = subscribers.map(\.maximumUpdateValueLength).min() ?? 180
        let chunks = BLEFramer.chunk(data: encrypted, preferredMTU: mtu)
        guard !chunks.isEmpty else {
            throw BLETransportError.payloadTooLarge
        }

        compactServerUpdateQueue()
        serverUpdateQueue.append(contentsOf: chunks)
        flushServerUpdates(using: dataCharacteristic)

        AppLogger.success("Queued \(encrypted.count) encrypted bytes in \(chunks.count) server-side chunk(s)", category: .bluetooth)
    }

    private func flushServerUpdates(using characteristic: CBMutableCharacteristic? = nil) {
        let subscribers = centralSubscriptions.compactMap { central, characteristics in
            characteristics.contains(Self.dataCharacteristicUUID) ? central : nil
        }
        guard let characteristic = characteristic ?? dataCharacteristic,
              !subscribers.isEmpty else { return }

        while serverUpdateIndex < serverUpdateQueue.count {
            let sent = peripheralManager.updateValue(
                serverUpdateQueue[serverUpdateIndex],
                for: characteristic,
                onSubscribedCentrals: subscribers
            )
            guard sent else {
                AppLogger.debug("Waiting for CoreBluetooth subscriber queue capacity", category: .bluetooth)
                return
            }
            serverUpdateIndex += 1
        }

        serverUpdateQueue.removeAll(keepingCapacity: true)
        serverUpdateIndex = 0
    }

    private func compactServerUpdateQueue() {
        guard serverUpdateIndex > 0 else { return }
        serverUpdateQueue.removeFirst(serverUpdateIndex)
        serverUpdateIndex = 0
    }
    
    private func findDataCharacteristic(for device: WearOSDevice) -> CBCharacteristic? {
        guard let services = device.peripheral.services else { return nil }

        for service in services {
            if let characteristics = service.characteristics {
                for characteristic in characteristics {
                    if characteristic.uuid == Self.dataCharacteristicUUID {
                        return characteristic
                    }
                }
            }
        }
        return nil
    }
}

// MARK: - CBCentralManagerDelegate
extension BluetoothManager: CBCentralManagerDelegate {
    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String : Any]) {
        if let peripherals = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] {
            let restoredUUIDs = peripherals.map { $0.identifier }
            handleBluetoothStateRestoration(peripheralUUIDs: restoredUUIDs)
            AppLogger.event("Restored \(restoredUUIDs.count) peripheral(s) after system relaunch", category: .bluetooth)
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        bluetoothState = central.state

        let stateDescription: String
        switch central.state {
        case .unknown: stateDescription = "Unknown"
        case .resetting: stateDescription = "Resetting"
        case .unsupported: stateDescription = "Unsupported"
        case .unauthorized: stateDescription = "Unauthorized"
        case .poweredOff: stateDescription = "Powered Off"
        case .poweredOn: stateDescription = "Powered On"
        @unknown default: stateDescription = "Unknown State"
        }

        AppLogger.event("Bluetooth state changed: \(stateDescription)", category: .bluetooth)

        switch central.state {
        case .poweredOn:
            errorMessage = nil
            AppLogger.success("Bluetooth ready - starting advertisement", category: .bluetooth)
            // Automatically start advertising when Bluetooth is ready
            startAdvertising()
        case .poweredOff:
            errorMessage = "Bluetooth is off."
            AppLogger.warning("Bluetooth powered off - stopping operations", category: .bluetooth)
            stopScanning()
            stopAdvertising()
        case .unauthorized:
            AppLogger.error("Bluetooth unauthorized - check app permissions", category: .bluetooth)
        case .unsupported:
            AppLogger.error("Bluetooth not supported on this device", category: .bluetooth)
        default:
            break
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let rssiValue = RSSI.intValue
        guard rssiValue > -100 else {
            AppLogger.debug("Ignoring weak signal device (RSSI: \(rssiValue))", category: .bluetooth)
            return
        }

        if let existingDevice = deviceMap[peripheral.identifier] {
            existingDevice.updateRSSI(rssiValue)
            return
        }

        let deviceName = peripheral.name ?? advertisementData[CBAdvertisementDataLocalNameKey] as? String
        guard let name = deviceName else {
            AppLogger.debug("Ignoring unnamed peripheral: \(peripheral.identifier)", category: .bluetooth)
            return
        }

        let device = WearOSDevice(peripheral: peripheral, rssi: rssiValue)
        deviceMap[peripheral.identifier] = device
        discoveredDevices.append(device)

        AppLogger.success("Discovered device: '\(name)' | RSSI: \(rssiValue) dBm | UUID: \(peripheral.identifier.uuidString)", category: .bluetooth)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard let device = deviceMap[peripheral.identifier] else {
            AppLogger.warning("Connected to unknown peripheral: \(peripheral.identifier)", category: .bluetooth)
            return
        }

        device.connectionState = .connected
        connectedDevice = device
        connectionStatus = "Connected to \(device.name)"
        peripheral.delegate = self

        AppLogger.logDeviceConnection(deviceName: device.name, state: "CONNECTED")
        AppLogger.info("Discovering services for '\(device.name)'...", category: .bluetooth)
        peripheral.discoverServices(nil)

        // Save device to persistent storage
        Task { @MainActor in
            DataManager.shared.saveDevice(device)
            AppLogger.logDataPersistence(operation: "save", entityType: "Device", count: 1)
        }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        guard let device = deviceMap[peripheral.identifier] else {
            AppLogger.debug("Disconnected from unknown peripheral: \(peripheral.identifier)", category: .bluetooth)
            return
        }

        device.connectionState = .disconnected

        // Update device connection state in persistent storage
        Task { @MainActor in
            DataManager.shared.updateDeviceConnection(
                peripheralId: peripheral.identifier.uuidString,
                isConnected: false
            )
            AppLogger.logDataPersistence(operation: "update", entityType: "Device connection state", count: 1)
        }

        connectionStatus = "Disconnected"

        if connectedDevice?.id == device.id {
            connectedDevice = nil
        }

        // Log disconnection
        if let error = error {
            AppLogger.error("Device '\(device.name)' disconnected unexpectedly", category: .bluetooth, error: error)
        } else {
            AppLogger.logDeviceConnection(deviceName: device.name, state: "DISCONNECTED (Clean)")
        }
    }
}

// MARK: - CBPeripheralDelegate (Client Side - We connected to Watch)
extension BluetoothManager: CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let services = peripheral.services else { return }
        for service in services {
            peripheral.discoverCharacteristics(nil, for: service)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard let characteristics = service.characteristics else { return }
        
        for characteristic in characteristics {
            if characteristic.properties.contains(.notify) {
                peripheral.setNotifyValue(true, for: characteristic)
            }
            
            // Identify characteristics
            if characteristic.uuid == HealthDataService.dataCharacteristicUUID {
                print("✅ Found Health Data Channel")
                healthDataSyncEnabled = true
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard let _ = deviceMap[peripheral.identifier] else { return }
        
        // Pass data to HealthDataService
        if characteristic.uuid == HealthDataService.dataCharacteristicUUID || characteristic.uuid == HealthDataService.healthServiceUUID {
            healthDataService.handleCharacteristicUpdate(characteristic)
        }
    }
}

// MARK: - CBPeripheralManagerDelegate (Server Side - Watch connected to us)
extension BluetoothManager: CBPeripheralManagerDelegate {
    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        switch peripheral.state {
        case .poweredOn:
            startAdvertising()
        case .poweredOff, .resetting:
            isAdvertising = false
            isPeripheralServiceRegistered = false
            handshakeCharacteristic = nil
            dataCharacteristic = nil
            // Every central is gone now; don't rely on didUnsubscribeFrom being called for them.
            endWatchSession()
            connectionStatus = "Disconnected"
        case .unauthorized:
            errorMessage = "Bluetooth access is not authorized."
        case .unsupported:
            errorMessage = "Bluetooth Low Energy is not supported on this device."
        default:
            break
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, willRestoreState dict: [String : Any]) {
        let restoredServices = dict[CBPeripheralManagerRestoredStateServicesKey] as? [CBMutableService] ?? []
        guard let service = restoredServices.first(where: { $0.uuid == Self.appServiceUUID }) else {
            AppLogger.warning("Peripheral state restored without the bridge service; it will be re-added once powered on", category: .bluetooth)
            return
        }

        // Restoration fires before .poweredOn, so the restored objects must be reused as-is.
        // Removing and re-adding services here is API misuse: the add is dropped, the stale
        // characteristic references then make setupPeripheralServices() early-return, and
        // advertising never resumes.
        handshakeCharacteristic = nil
        dataCharacteristic = nil
        centralSubscriptions.removeAll()
        for case let characteristic as CBMutableCharacteristic in service.characteristics ?? [] {
            switch characteristic.uuid {
            case Self.handshakeCharacteristicUUID: handshakeCharacteristic = characteristic
            case Self.dataCharacteristicUUID: dataCharacteristic = characteristic
            default: continue
            }
            for central in characteristic.subscribedCentrals ?? [] {
                centralSubscriptions[central, default: []].insert(characteristic.uuid)
            }
        }

        guard handshakeCharacteristic != nil, dataCharacteristic != nil else {
            handshakeCharacteristic = nil
            dataCharacteristic = nil
            centralSubscriptions.removeAll()
            AppLogger.warning("Restored bridge service is incomplete; it will be re-added once powered on", category: .bluetooth)
            return
        }

        isPeripheralServiceRegistered = true
        shouldStartAdvertising = true
        isWatchCentralConnected = !centralSubscriptions.isEmpty
        if isWatchCentralConnected {
            // The session key is kept in the Keychain so a relaunched app can keep talking to a
            // watch that never disconnected; without this every outbound send throws noSession.
            isSecureSessionReady = EncryptionManager.shared.hasSharedSecret()
            if isSecureSessionReady {
                // The watch only introduces itself after a handshake, which is not repeated here.
                activeDeviceID = UserDefaults.standard.string(forKey: "lastBridgeWatchID").flatMap(UUID.init(uuidString:))
            }
            connectionStatus = isSecureSessionReady ? "Connected securely" : "Securing watch connection..."
        }
        AppLogger.event("Restored peripheral service with \(centralSubscriptions.count) subscribed central(s)", category: .bluetooth)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didStartAdvertising error: Error?) {
        if let error {
            isAdvertising = false
            errorMessage = "Could not make the iPhone discoverable to the watch."
            AppLogger.error("Failed to start BLE advertising", category: .bluetooth, error: error)
            return
        }

        isAdvertising = true
        AppLogger.success("Started advertising as 'WearOS Bridge' with service UUID: \(Self.appServiceUUID.uuidString)", category: .bluetooth)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        if let error {
            isPeripheralServiceRegistered = false
            handshakeCharacteristic = nil
            dataCharacteristic = nil
            errorMessage = "Could not publish the iPhone bridge service."
            AppLogger.error("Failed to add BLE peripheral service", category: .bluetooth, error: error)
            return
        }

        isPeripheralServiceRegistered = true
        if shouldStartAdvertising {
            startAdvertising()
        }
    }
    
    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        if request.characteristic.uuid == Self.handshakeCharacteristicUUID {
            // Watch is reading our Public Key
            if let publicKey = EncryptionManager.shared.getPublicKeyData() {
                guard request.offset <= publicKey.count else {
                    peripheral.respond(to: request, withResult: .invalidOffset)
                    return
                }
                request.value = publicKey.subdata(in: request.offset..<publicKey.count)
                peripheral.respond(to: request, withResult: .success)
                print("🔑 Sent Public Key to Watch")
            } else {
                peripheral.respond(to: request, withResult: .unlikelyError)
            }
        } else {
            peripheral.respond(to: request, withResult: .attributeNotFound)
        }
    }
    
    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for request in requests {
            guard let value = request.value else {
                peripheral.respond(to: request, withResult: .invalidAttributeValueLength)
                continue
            }

            switch request.characteristic.uuid {
            case Self.handshakeCharacteristicUUID:
                let publicKeyData: Data
                if BLEFramer.isFrame(value) {
                    guard let assembled = incomingHandshakeAssembler.consume(value) else {
                        peripheral.respond(to: request, withResult: .success)
                        continue
                    }
                    publicKeyData = assembled
                } else {
                    publicKeyData = value
                }
                do {
                    try EncryptionManager.shared.computeSharedSecret(from: publicKeyData)
                    peripheral.respond(to: request, withResult: .success)
                    isSecureSessionReady = true
                    connectionStatus = "Connected securely"
                    AppLogger.success("Encryption handshake complete", category: .encryption)
                } catch {
                    isSecureSessionReady = false
                    errorMessage = "Secure connection setup failed. Try reconnecting from the watch."
                    peripheral.respond(to: request, withResult: .unlikelyError)
                    AppLogger.error("Encryption handshake failed", category: .encryption, error: error)
                }

            case Self.dataCharacteristicUUID:
                peripheral.respond(to: request, withResult: .success)
                processIncomingData(value)

            default:
                peripheral.respond(to: request, withResult: .attributeNotFound)
            }
        }
    }

    private func processIncomingData(_ value: Data) {
        let assembled: Data
        if BLEFramer.isFrame(value) {
            guard let completePayload = incomingFrameAssembler.consume(value) else {
                return
            }
            assembled = completePayload
        } else {
            assembled = value
        }

        let decryptedData: Data
        do {
            decryptedData = try EncryptionManager.shared.decrypt(assembled)
        } catch {
            AppLogger.error("Failed to decrypt incoming payload", category: .encryption, error: error)
            return
        }

        lastMessageDate = Date()
        if let json = try? JSONSerialization.jsonObject(with: decryptedData) as? [String: Any],
           let type = json["type"] as? String {
            handleJSONMessage(type: type, json: json)
        } else {
            healthDataSyncEnabled = true
            healthDataService.handleDecryptedPayload(decryptedData)
        }
    }

    private func handleJSONMessage(type: String, json: [String: Any]) {
        AppLogger.event("Received watch message: \(type)", category: .bluetooth)

        switch type {
        case "device_hello":
            let identifier = (json["deviceId"] as? String).flatMap(UUID.init(uuidString:)) ?? UUID()
            let name = json["name"] as? String ?? "Wear OS Watch"
            let model = json["model"] as? String
            let manufacturer = json["manufacturer"] as? String
            let osVersion = json["osVersion"] as? String
            let battery = (json["batteryLevel"] as? NSNumber)?.intValue

            activeDeviceID = identifier
            connectedWatchName = name
            connectedWatchModel = model
            connectedWatchBatteryLevel = battery
            connectionStatus = "Connected securely"
            UserDefaults.standard.set(identifier.uuidString, forKey: "lastBridgeWatchID")

            Task { @MainActor in
                DataManager.shared.saveBridgeDevice(
                    id: identifier,
                    name: name,
                    modelName: model,
                    manufacturer: manufacturer,
                    firmwareVersion: osVersion,
                    batteryLevel: battery ?? 0,
                    isConnected: true
                )
            }

        case "icon_request":
            guard let bundleID = json["bundleId"] as? String else { return }
            ANCSManager.shared.handleIconRequest(for: bundleID) { [weak self] iconData in
                let response: [String: Any] = [
                    "type": "icon_response",
                    "bundleId": bundleID,
                    "icon": iconData.base64EncodedString()
                ]
                // The reply arrives off-main; the send queue is only touched from the main queue.
                DispatchQueue.main.async {
                    do {
                        try self?.sendDataToConnectedWatch(response)
                    } catch {
                        AppLogger.error("Failed to return app icon", category: .appIcon, error: error)
                    }
                }
            }

        case "health_data":
            if let payloadBase64 = json["payload"] as? String,
               let payload = Data(base64Encoded: payloadBase64) {
                healthDataSyncEnabled = true
                healthDataService.handleDecryptedPayload(payload)
            }

        case "system_share_status":
            if let enabled = json["enabled"] as? Bool {
                ANCSManager.shared.updateSystemShareStatus(enabled)
            }

        case "notification_history":
            guard let deviceID = activeDeviceID else {
                AppLogger.warning("Ignoring notification history received before watch identity", category: .data)
                return
            }

            let notification = PersistentNotification(
                deviceId: deviceID,
                sourceIdentifier: (json["uid"] as? NSNumber).map { String($0.intValue) },
                appBundleId: json["appBundleId"] as? String ?? "unknown",
                appName: json["appName"] as? String ?? "Unknown App",
                title: json["title"] as? String ?? "Notification",
                message: json["message"] as? String ?? "",
                timestamp: Date(timeIntervalSince1970: (json["timestamp"] as? NSNumber)?.doubleValue ?? Date().timeIntervalSince1970),
                category: json["category"] as? String ?? "default"
            )
            notification.wasDelivered = true

            Task { @MainActor in
                if DataManager.shared.saveNotification(notification) {
                    DataManager.shared.incrementNotificationCount(for: deviceID)
                }
            }

        case "notification_removed":
            guard let deviceID = activeDeviceID,
                  let uid = (json["uid"] as? NSNumber)?.intValue else { return }
            Task { @MainActor in
                DataManager.shared.markNotificationDismissed(
                    deviceID: deviceID,
                    sourceIdentifier: String(uid)
                )
            }

        case "contact_sync_request":
            Task { @MainActor in
                guard ContactsManager.shared.contactPermissionGranted else {
                    try? self.sendDataToConnectedWatch([
                        "type": "contact_sync_status",
                        "status": "permission_required"
                    ])
                    return
                }

                do {
                    try await ContactsManager.shared.performIncrementalSync()
                    try? self.sendDataToConnectedWatch([
                        "type": "contact_sync_status",
                        "status": "complete",
                        "count": ContactsManager.shared.totalContacts
                    ])
                } catch {
                    try? self.sendDataToConnectedWatch([
                        "type": "contact_sync_status",
                        "status": "failed",
                        "message": error.localizedDescription
                    ])
                }
            }

        case "media_command":
            if let command = json["command"] as? String {
                MediaManager.shared.handlePlaybackCommandFromWatch(command: command)
            }

        case "ping":
            try? sendDataToConnectedWatch([
                "type": "pong",
                "timestamp": Int64(Date().timeIntervalSince1970 * 1_000)
            ])

        case "pong":
            lastMessageDate = Date()

        default:
            AppLogger.warning("Unknown watch message type: \(type)", category: .bluetooth)
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        guard characteristic.uuid == Self.dataCharacteristicUUID || characteristic.uuid == Self.handshakeCharacteristicUUID else {
            return
        }

        let isNewCentral = centralSubscriptions[central] == nil
        centralSubscriptions[central, default: []].insert(characteristic.uuid)

        if isNewCentral {
            EncryptionManager.shared.resetSession()
            incomingFrameAssembler.reset()
            incomingHandshakeAssembler.reset()
            serverUpdateQueue.removeAll(keepingCapacity: true)
            serverUpdateIndex = 0
            isSecureSessionReady = false
            activeDeviceID = nil
            connectedWatchName = "Wear OS Watch"
            connectedWatchModel = nil
            connectedWatchBatteryLevel = nil
            ANCSManager.shared.updateSystemShareStatus(false)
        }

        DispatchQueue.main.async {
            self.isWatchCentralConnected = true
            self.connectionStatus = "Securing watch connection..."
        }
        AppLogger.success("Watch central subscribed to \(characteristic.uuid)", category: .bluetooth)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        centralSubscriptions[central]?.remove(characteristic.uuid)
        if centralSubscriptions[central]?.isEmpty == true {
            centralSubscriptions.removeValue(forKey: central)
        }

        let hasSubscribers = !centralSubscriptions.isEmpty
        let disconnectedDeviceID = hasSubscribers ? nil : activeDeviceID
        DispatchQueue.main.async {
            self.isWatchCentralConnected = hasSubscribers
            if !self.isWatchCentralConnected, self.connectedDevice == nil {
                self.connectionStatus = "Disconnected"
                self.isSecureSessionReady = false
                self.activeDeviceID = nil
                self.connectedWatchBatteryLevel = nil
                EncryptionManager.shared.resetSession()
                ANCSManager.shared.updateSystemShareStatus(false)
            }
        }
        if let disconnectedDeviceID {
            Task { @MainActor in
                DataManager.shared.updateBridgeDeviceConnection(id: disconnectedDeviceID, isConnected: false)
            }
        }
        AppLogger.info("Watch central unsubscribed from \(characteristic.uuid)", category: .bluetooth)
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        flushServerUpdates()
    }

    // MARK: - Background State Handling

    func handleAppEnteredBackground() {
        print("📱 BluetoothManager: App entered background")

        // Save connection state
        if let device = connectedDevice {
            UserDefaults.standard.set(device.peripheral.identifier.uuidString, forKey: "lastConnectedDeviceUUID")
            UserDefaults.standard.set(true, forKey: "wasConnectedWhenBackgrounded")
            print("💾 Saved connection state for: \(device.name)")
        }

        // Stop scanning if active (scanning doesn't work well in background)
        if isScanning {
            stopScanning()
            print("🛑 Stopped scanning - app in background")
        }

        // The Bluetooth connection will be maintained automatically
        // due to the bluetooth-central background mode
        print("🔌 Bluetooth connection will be maintained in background")
    }

    func handleAppEnteredForeground() {
        print("📱 BluetoothManager: App entered foreground")

        // Check if we should attempt to restore connection
        let wasConnected = UserDefaults.standard.bool(forKey: "wasConnectedWhenBackgrounded")
        let lastDeviceUUID = UserDefaults.standard.string(forKey: "lastConnectedDeviceUUID")

        if wasConnected, let uuidString = lastDeviceUUID, let uuid = UUID(uuidString: uuidString) {
            // Check if still connected
            if let device = connectedDevice, device.peripheral.identifier == uuid {
                print("✅ Connection maintained: \(device.name)")
            } else {
                print("🔄 Attempting to restore connection to: \(uuidString)")
                attemptReconnection(peripheralUUID: uuid)
            }
        }

        // Clear background state
        UserDefaults.standard.removeObject(forKey: "wasConnectedWhenBackgrounded")
    }

    private func attemptReconnection(peripheralUUID: UUID) {
        // Retrieve the peripheral from CoreBluetooth
        let peripherals = centralManager.retrievePeripherals(withIdentifiers: [peripheralUUID])

        guard let peripheral = peripherals.first else {
            print("❌ Could not retrieve peripheral for reconnection")
            return
        }

        // Check if already connected
        if peripheral.state == .connected {
            print("✅ Peripheral already connected")
            // Discover services to fully restore connection
            peripheral.delegate = self
            peripheral.discoverServices([Self.appServiceUUID])
        } else if peripheral.state == .disconnected {
            print("🔄 Reconnecting to peripheral...")
            let device = WearOSDevice(peripheral: peripheral, rssi: 0)
            deviceMap[peripheral.identifier] = device
            centralManager.connect(peripheral, options: nil)
        } else {
            print("⏳ Peripheral in transitional state: \(peripheral.state.rawValue)")
        }
    }

    func handleBluetoothStateRestoration(peripheralUUIDs: [UUID]) {
        print("🔄 Restoring Bluetooth state for \(peripheralUUIDs.count) peripherals")

        for uuid in peripheralUUIDs {
            let peripherals = centralManager.retrievePeripherals(withIdentifiers: [uuid])
            if let peripheral = peripherals.first {
                print("📱 Restoring peripheral: \(peripheral.name ?? "Unknown") (\(uuid))")

                let device = WearOSDevice(peripheral: peripheral, rssi: 0)
                deviceMap[peripheral.identifier] = device

                // Set delegate and discover services
                peripheral.delegate = self
                if peripheral.state == .connected {
                    peripheral.discoverServices([Self.appServiceUUID])
                    connectedDevice = device
                    device.connectionState = .connected
                    connectionStatus = "Connected to \(device.name)"
                }
            }
        }
    }
}

enum BLETransportError: LocalizedError {
    case payloadTooLarge

    var errorDescription: String? {
        "The payload is too large for the BLE transport."
    }
}
