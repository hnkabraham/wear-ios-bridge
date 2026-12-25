import SwiftUI
import SwiftData

struct NotificationHistoryView: View {
    @Environment(\.modelContext) private var modelContext
    // Query used as a plain DynamicProperty rather than the @Query macro, whose
    // plugin is unavailable in xtool's Linux toolchain.
    private let notificationsQuery = Query(sort: \PersistentNotification.timestamp, order: .reverse)
    private var notifications: [PersistentNotification] { notificationsQuery.wrappedValue }
    @EnvironmentObject private var ancsManager: ANCSManager
    @EnvironmentObject private var themeManager: ThemeManager
    @State private var showPairingGuide = false
    
    var body: some View {
        VStack(spacing: 0) {
            // Header
            HStack {
                Text("Notifications")
                    .font(.largeTitle.bold())
                    .foregroundColor(GlassTheme.textPrimary(isDark: themeManager.isDarkMode))
                
                Spacer()
                
                if !ancsManager.isSystemShareEnabled {
                    Button(action: { showPairingGuide = true }) {
                        HStack(spacing: 4) {
                            Image(systemName: "exclamationmark.triangle.fill")
                            Text("Setup Required")
                        }
                        .font(.caption.bold())
                        .foregroundColor(.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(Color.orange)
                        .clipShape(Capsule())
                    }
                }
            }
            .padding()
            .background(Color.black.opacity(0.2))
            
            if notifications.isEmpty {
                EmptyHistoryView()
            } else {
                List {
                    ForEach(notifications) { notification in
                        NotificationRow(notification: notification)
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                    }
                    .onDelete(perform: deleteNotifications)
                }
                .listStyle(.plain)
            }
        }
        .sheet(isPresented: $showPairingGuide) {
            PairingGuideView()
        }
    }
    
    private func deleteNotifications(offsets: IndexSet) {
        withAnimation {
            for index in offsets {
                modelContext.delete(notifications[index])
            }
            try? modelContext.save()
        }
    }
}

struct NotificationRow: View {
    let notification: PersistentNotification
    @EnvironmentObject private var themeManager: ThemeManager

    var body: some View {
        VStack(spacing: 0) {
            HStack(alignment: .top, spacing: 12) {
                // App Icon (Placeholder or fetched)
                AppIconView(bundleId: notification.appBundleId)
                    .frame(width: 40, height: 40)
                    .cornerRadius(8)
                
                VStack(alignment: .leading, spacing: 4) {
                    HStack {
                        Text(notification.appName)
                            .font(.caption.bold())
                            .foregroundColor(.secondary)
                        
                        Spacer()
                        
                        Text(notification.timestamp.formatted(date: .omitted, time: .shortened))
                            .font(.caption2)
                            .foregroundColor(.gray)
                    }
                    
                    Text(notification.title)
                        .font(.subheadline.bold())
                        .foregroundColor(GlassTheme.textPrimary(isDark: themeManager.isDarkMode))
                        .lineLimit(1)
                    
                    Text(notification.message)
                        .font(.caption)
                        .foregroundColor(GlassTheme.textSecondary(isDark: themeManager.isDarkMode))
                        .lineLimit(2)
                }
            }
            .padding(12)
            .background(.ultraThinMaterial)
            .cornerRadius(8)
        }
        .padding(.vertical, 4)
    }
}

struct AppIconView: View {
    let bundleId: String
    @State private var iconImage: UIImage?
    
    var body: some View {
        Group {
            if let image = iconImage {
                Image(uiImage: image)
                    .resizable()
            } else {
                Image(systemName: "app.fill")
                    .resizable()
                    .foregroundStyle(.gray)
                    .padding(8)
                    .background(Color.white.opacity(0.1))
            }
        }
        .task {
            if let data = await AppIconService.shared.getIcon(for: bundleId) {
                iconImage = UIImage(data: data)
            }
        }
    }
}

struct EmptyHistoryView: View {
    @EnvironmentObject private var themeManager: ThemeManager
    var body: some View {
        VStack(spacing: 20) {
            Spacer()
            
            Image(systemName: "bell.slash")
                .font(.system(size: 60))
                .foregroundStyle(.gray)
            
            Text("No Notifications Yet")
                .font(.title3.bold())
                .foregroundColor(GlassTheme.textPrimary(isDark: themeManager.isDarkMode))
            
            Text("Notifications received on your watch will appear here.")
                .font(.subheadline)
                .foregroundColor(.gray)
                .multilineTextAlignment(.center)
                .padding(.horizontal)
            
            Spacer()
        }
    }
}
