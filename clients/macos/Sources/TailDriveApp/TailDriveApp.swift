import AppKit
import SwiftUI
import TailDriveSyncKit

@main
@MainActor
struct TailDriveApp: App {
    @NSApplicationDelegateAdaptor(MenuBarDelegate.self) private var delegate
    @StateObject private var model: SyncModel
    @StateObject private var updater: AppUpdater

    init() {
        let syncModel = SyncModel()
        syncModel.onOpenHydratedFile = { url in
            NSWorkspace.shared.open(url)
        }
        let appUpdater = AppUpdater()
        appUpdater.bind(to: syncModel)
        _model = StateObject(wrappedValue: syncModel)
        _updater = StateObject(wrappedValue: appUpdater)
        MenuBarDelegate.attach(syncModel)
    }

    private var menuBarSymbol: String {
        if updater.state.availableRelease != nil {
            return "externaldrive.badge.plus"
        }
        return model.connection == .online && !model.paused ? "externaldrive.fill" : "externaldrive"
    }

    var body: some Scene {
        MenuBarExtra {
            DrivePopover(model: model, updater: updater)
        } label: {
            Image(systemName: menuBarSymbol)
                .accessibilityLabel(updater.state.availableRelease != nil ? "TailDrive (Update Available)" : "TailDrive")
        }
        .menuBarExtraStyle(.window)

        Window("TailDrive Preferences", id: "preferences") {
            PreferencesView(model: model, updater: updater)
        }
        .defaultPosition(.center)
        .windowResizability(.contentSize)
    }
}

@MainActor
private final class MenuBarDelegate: NSObject, NSApplicationDelegate {
    private static weak var model: SyncModel?
    private static var pendingURLs: [URL] = []

    static func attach(_ syncModel: SyncModel) {
        model = syncModel
        if !pendingURLs.isEmpty {
            let queued = pendingURLs
            pendingURLs = []
            syncModel.openPlaceholderFiles(queued)
        }
    }

    func applicationWillFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        let placeholders = urls.filter { $0.pathExtension.lowercased() == PlaceholderStub.fileExtension }
        guard !placeholders.isEmpty else { return }
        if let model = Self.model {
            model.openPlaceholderFiles(placeholders)
        } else {
            Self.pendingURLs.append(contentsOf: placeholders)
        }
    }
}
