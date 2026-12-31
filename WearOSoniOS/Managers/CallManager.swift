import Foundation
import CallKit
import Combine
import CoreBluetooth

class CallManager: NSObject, ObservableObject {
    static let shared = CallManager()

    // MARK: - Published Properties
    @Published var hasActiveCall = false
    @Published var currentCall: CallInfo?
    @Published var recentCalls: [CallInfo] = []
    @Published var callCount = 0

    // MARK: - Services
    private let callObserver = CXCallObserver()

    // MARK: - State
    private var activeCallUUID: UUID?
    private var callHistory: [CallInfo] = []
    private let maxHistorySize = 100

    struct CallInfo: Identifiable {
        let id: UUID
        let phoneNumber: String?
        let contactName: String?
        let direction: CallDirection
        var state: CallState
        let startTime: Date
        var endTime: Date?
        var duration: TimeInterval?
        var wasSentToWatch: Bool = false

        enum CallDirection: String {
            case incoming = "incoming"
            case outgoing = "outgoing"
        }

        enum CallState: String {
            case ringing = "ringing"
            case connecting = "connecting"
            case connected = "connected"
            case ended = "ended"
            case failed = "failed"
        }
    }

    override private init() {
        super.init()
        setupCallObserver()
    }

    // MARK: - Call Observer Setup

    private func setupCallObserver() {
        callObserver.setDelegate(self, queue: .main)
        print("📞 CallManager initialized - monitoring calls")
    }

    // MARK: - Call State Management

    private func handleIncomingCall(uuid: UUID, phoneNumber: String?) {
        guard currentCall?.id != uuid else { return }
        print("📞 Incoming call detected: \(phoneNumber ?? "Unknown")")

        // Note: CXCallObserver doesn't provide the phone number for privacy reasons
        // in many cases unless you are a VoIP app. We might get nil here.
        // However, we can still notify the watch that *a* call is happening.
        
        var call = CallInfo(
            id: uuid,
            phoneNumber: phoneNumber,
            contactName: "Incoming Call", // CallKit withholds PSTN caller identity from unrelated apps.
            direction: .incoming,
            state: .ringing,
            startTime: Date()
        )

        call.wasSentToWatch = sendCallNotificationToWatch(call)
        updateState(with: call)
        saveCallToDatabase(call)
    }

    private func handleOutgoingCall(uuid: UUID, phoneNumber: String?) {
        guard currentCall?.id != uuid else { return }
        print("📞 Outgoing call detected")

        var call = CallInfo(
            id: uuid,
            phoneNumber: phoneNumber,
            contactName: "Outgoing Call",
            direction: .outgoing,
            state: .connecting,
            startTime: Date()
        )

        call.wasSentToWatch = sendCallNotificationToWatch(call)
        updateState(with: call)
        saveCallToDatabase(call)
    }

    private func handleCallConnected(uuid: UUID) {
        print("📞 Call connected: \(uuid)")

        if var call = currentCall, call.id == uuid {
            call.state = .connected
            updateState(with: call)
            sendCallUpdateToWatch(call)
        }
    }

    private func handleCallEnded(uuid: UUID) {
        print("📞 Call ended: \(uuid)")

        if var call = currentCall, call.id == uuid {
            call.state = .ended
            call.endTime = Date()
            if let endTime = call.endTime {
                call.duration = endTime.timeIntervalSince(call.startTime)
            }

            updateState(with: call)
            
            // Reset active state
            DispatchQueue.main.async {
                self.currentCall = nil
                self.hasActiveCall = false
                self.activeCallUUID = nil
            }

            sendCallEndToWatch(call)
            updateCallInDatabase(call)
        }
    }
    
    private func updateState(with call: CallInfo) {
        currentCall = call
        hasActiveCall = (call.state != .ended && call.state != .failed)
        activeCallUUID = call.id

        // Update history if exists or add new
        if let index = callHistory.firstIndex(where: { $0.id == call.id }) {
            callHistory[index] = call
        } else {
            addToHistory(call)
            callCount += 1
        }
        recentCalls = Array(callHistory.prefix(20))
    }

    // MARK: - Call History

    private func addToHistory(_ call: CallInfo) {
        callHistory.insert(call, at: 0)
        if callHistory.count > maxHistorySize {
            callHistory = Array(callHistory.prefix(maxHistorySize))
        }
    }

    // MARK: - Bluetooth Communication

    private func sendCallNotificationToWatch(_ call: CallInfo) -> Bool {
        guard BluetoothManager.shared.hasActiveConnection else { return false }

        print("📤 Sending call notification to watch")

        let callDict: [String: Any] = [
            "type": "call_notification",
            "id": call.id.uuidString,
            "phoneNumber": call.phoneNumber ?? "",
            "contactName": call.contactName ?? "",
            "direction": call.direction.rawValue,
            "state": call.state.rawValue,
            "timestamp": Int64(call.startTime.timeIntervalSince1970 * 1000)
        ]

        do {
            try BluetoothManager.shared.sendDataToConnectedWatch(callDict)
            return true
        } catch {
            AppLogger.error("Failed to forward call state", category: .calls, error: error)
            return false
        }
    }

    private func sendCallUpdateToWatch(_ call: CallInfo) {
        guard BluetoothManager.shared.hasActiveConnection else { return }

        let updateDict: [String: Any] = [
            "type": "call_update",
            "id": call.id.uuidString,
            "state": call.state.rawValue,
            "timestamp": Int64(Date().timeIntervalSince1970 * 1000)
        ]

        try? BluetoothManager.shared.sendDataToConnectedWatch(updateDict)
    }

    private func sendCallEndToWatch(_ call: CallInfo) {
        guard BluetoothManager.shared.hasActiveConnection else { return }

        let endDict: [String: Any] = [
            "type": "call_end",
            "id": call.id.uuidString,
            "duration": call.duration ?? 0,
            "timestamp": Int64(Date().timeIntervalSince1970 * 1000)
        ]

        try? BluetoothManager.shared.sendDataToConnectedWatch(endDict)
    }

    // MARK: - Persistence

    private func saveCallToDatabase(_ call: CallInfo) {
        let persistentCall = PersistentCall(
            id: call.id,
            phoneNumber: call.phoneNumber,
            contactName: call.contactName,
            direction: call.direction.rawValue,
            state: call.state.rawValue,
            startTime: call.startTime,
            endTime: call.endTime,
            duration: call.duration
        )
        persistentCall.wasSentToWatch = call.wasSentToWatch

        Task { @MainActor in
            DataManager.shared.saveCall(persistentCall)
        }
    }

    private func updateCallInDatabase(_ call: CallInfo) {
        let persistentCall = PersistentCall(
            id: call.id,
            phoneNumber: call.phoneNumber,
            contactName: call.contactName,
            direction: call.direction.rawValue,
            state: call.state.rawValue,
            startTime: call.startTime,
            endTime: call.endTime,
            duration: call.duration
        )
        persistentCall.wasSentToWatch = call.wasSentToWatch

        Task { @MainActor in
            DataManager.shared.updateCall(persistentCall)
        }
    }

    // MARK: - Statistics

    func getCallStats() -> (total: Int, incoming: Int, outgoing: Int) {
        let incoming = callHistory.filter { $0.direction == .incoming }.count
        let outgoing = callHistory.filter { $0.direction == .outgoing }.count
        return (callHistory.count, incoming, outgoing)
    }
}

// MARK: - CXCallObserverDelegate

extension CallManager: CXCallObserverDelegate {
    func callObserver(_ callObserver: CXCallObserver, callChanged call: CXCall) {
        print("📞 Call state changed: \(call.uuid)")

        if call.hasEnded {
            handleCallEnded(uuid: call.uuid)
        } else if call.hasConnected {
            handleCallConnected(uuid: call.uuid)
        } else if call.isOutgoing {
            handleOutgoingCall(uuid: call.uuid, phoneNumber: nil)
        } else {
            handleIncomingCall(uuid: call.uuid, phoneNumber: nil)
        }
    }
}
