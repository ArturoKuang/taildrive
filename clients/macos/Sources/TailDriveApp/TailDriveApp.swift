import AppKit
import SwiftUI
import TailDriveFFI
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
            OnlineOnlyViewerController.shared.openPlaceholders(queued, model: syncModel)
        }
    }

    func applicationWillFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.servicesProvider = self
        NSUpdateDynamicServices()
        registerBundleWithLaunchServicesIfNeeded()
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        let placeholders = urls.filter { $0.pathExtension.lowercased() == PlaceholderStub.fileExtension }
        guard !placeholders.isEmpty else { return }
        if let model = Self.model {
            OnlineOnlyViewerController.shared.openPlaceholders(placeholders, model: model)
        } else {
            Self.pendingURLs.append(contentsOf: placeholders)
        }
    }

    @objc func makeOnlineOnly(
        _ pboard: NSPasteboard,
        userData: String?,
        error: AutoreleasingUnsafeMutablePointer<NSString?>
    ) {
        applySyncModeService(from: pboard, mode: .onlineOnly)
    }

    @objc func makeAvailableOffline(
        _ pboard: NSPasteboard,
        userData: String?,
        error: AutoreleasingUnsafeMutablePointer<NSString?>
    ) {
        applySyncModeService(from: pboard, mode: .offline)
    }

    private func applySyncModeService(from pboard: NSPasteboard, mode: SyncMode) {
        let urls = (pboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL]) ?? []
        guard !urls.isEmpty, let model = Self.model else { return }
        model.setSyncModeForLocalURLs(urls, mode: mode)
    }

    private func registerBundleWithLaunchServicesIfNeeded() {
        let bundleURL = Bundle.main.bundleURL
        guard bundleURL.pathExtension == "app" else { return }
        let lsregister = "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister"
        guard FileManager.default.isExecutableFile(atPath: lsregister) else { return }
        DispatchQueue.global(qos: .background).async {
            let process = Process()
            process.executableURL = URL(fileURLWithPath: lsregister)
            process.arguments = ["-f", bundleURL.path]
            process.standardOutput = FileHandle.nullDevice
            process.standardError = FileHandle.nullDevice
            try? process.run()
            process.waitUntilExit()

            let appexURL = bundleURL
                .appendingPathComponent("Contents/PlugIns/TailDriveThumbnailExtension.appex")
            let pluginkit = "/usr/bin/pluginkit"
            if FileManager.default.fileExists(atPath: appexURL.path),
               FileManager.default.isExecutableFile(atPath: pluginkit) {
                for args in [["-a", appexURL.path], ["-e", "use", "-i", "com.taildrive.macos.thumbnail"]] {
                    let pk = Process()
                    pk.executableURL = URL(fileURLWithPath: pluginkit)
                    pk.arguments = args
                    pk.standardOutput = FileHandle.nullDevice
                    pk.standardError = FileHandle.nullDevice
                    try? pk.run()
                    pk.waitUntilExit()
                }
            }
        }
    }
}
