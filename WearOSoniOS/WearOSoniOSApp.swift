import SwiftUI
import SwiftData
import BackgroundTasks

@main
struct WearOSoniOSApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) var appDelegate

    var sharedModelContainer: ModelContainer = {
        let schema = Schema([
            PersistentDevice.self,
            PersistentNotification.self,
            PersistentHealthData.self,
            PersistentContact.self,
            PersistentCall.self
        ])
        let modelConfiguration = ModelConfiguration(schema: schema, isStoredInMemoryOnly: false)

        do {
            return try ModelContainer(for: schema, configurations: [modelConfiguration])
        } catch {
            fatalError("Could not create ModelContainer: \(error)")
        }
    }()

    @Environment(\.scenePhase) private var scenePhase

    @MainActor
    init() {
        // iOS can relaunch the app for Bluetooth without showing any view, so storage can't wait for ContentView.
        DataManager.shared.configure(modelContext: sharedModelContainer.mainContext)
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
        .modelContainer(sharedModelContainer)
        .onChange(of: scenePhase) { oldPhase, newPhase in
            handleScenePhaseChange(from: oldPhase, to: newPhase)
        }
    }

    private func handleScenePhaseChange(from oldPhase: ScenePhase, to newPhase: ScenePhase) {
        switch newPhase {
        case .active:
            print("📱 App became active")
            BackgroundTaskManager.shared.handleAppWillEnterForeground()

        case .inactive:
            print("📱 App became inactive")

        case .background:
            print("📱 App entered background")
            BackgroundTaskManager.shared.handleAppDidEnterBackground()

        @unknown default:
            break
        }
    }
}

// MARK: - App Delegate

class AppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey : Any]? = nil
    ) -> Bool {
        print("🚀 App launched")

        // Restored Bluetooth connections are only handed back if the managers exist at launch.
        _ = BluetoothManager.shared

        // Start observers before their settings screens are opened.
        _ = NotificationManager.shared
        _ = CallManager.shared
        _ = MediaManager.shared
        _ = ANCSManager.shared

        // Register background tasks
        BackgroundTaskManager.shared.registerBackgroundTasks()

        return true
    }

    func applicationWillTerminate(_ application: UIApplication) {
        print("📱 App will terminate")
        BackgroundTaskManager.shared.handleAppWillTerminate()
    }
}
