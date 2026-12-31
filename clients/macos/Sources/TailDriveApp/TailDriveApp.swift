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
        // Keep MenuBarExtra as the sole SwiftUI scene so opening `.taildrive` files or
        // `taildrive://` URLs from Finder can never trigger SwiftUI's automatic Window scene open.
        MenuBarExtra {
            DrivePopover(model: model, updater: updater)
        } label: {
            Image(systemName: menuBarSymbol)
                .accessibilityLabel(updater.state.availableRelease != nil ? "TailDrive (Update Available)" : "TailDrive")
        }
        .menuBarExtraStyle(.window)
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
            handleOpenedURLs(queued, model: syncModel)
        }
    }

    func applicationWillFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.servicesProvider = self
        NSUpdateDynamicServices()
        registerBundleAndExtensionsIfNeeded()
    }

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        guard let model = Self.model else { return .terminateNow }
        model.finishForShutdown { sender.reply(toApplicationShouldTerminate: true) }
        return .terminateLater
    }

    func applicationShouldOpenUntitledFile(_ sender: NSApplication) -> Bool {
        false
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        false
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        guard !urls.isEmpty else { return }
        if let model = Self.model {
            Self.handleOpenedURLs(urls, model: model)
        } else {
            Self.pendingURLs.append(contentsOf: urls)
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

    private static func handleOpenedURLs(_ urls: [URL], model: SyncModel) {
        for url in urls where url.scheme?.lowercased() == "taildrive" {
            // Leave the open-URL callback first, since this may show a question.
            DispatchQueue.main.async { handleCustomSchemeURL(url, model: model) }
        }
        let placeholders = urls.filter {
            $0.isFileURL && $0.pathExtension.lowercased() == PlaceholderStub.fileExtension
        }
        for placeholderURL in placeholders {
            hydrateAndOpenInNativeApp(placeholderURL, model: model)
        }
    }

    /// Dropbox-style double-click open: downloads the online-only file in place inside `~/TailDrive`
    /// (showing a minimal floating HUD only if download takes >180ms), replaces the 0-byte placeholder,
    /// and opens the real file directly in its default macOS app (Preview, QuickTime, Word, etc.).
    private static func hydrateAndOpenInNativeApp(_ placeholderURL: URL, model: SyncModel) {
        guard let stub = PlaceholderStub.read(from: placeholderURL) else { return }
        HydrationHUDController.shared.begin(stub: stub) {
            model.cancelHydration(forPath: stub.path)
        }
        model.hydrateAndOpenPlaceholder(
            stub: stub,
            onProgress: { progress, speed in
                HydrationHUDController.shared.update(path: stub.path, progress: progress, bytesPerSecond: speed)
            },
            completion: { result in
                switch result {
                case .success(let localURL):
                    HydrationHUDController.shared.finish(path: stub.path)
                    NSWorkspace.shared.open(localURL)
                case .failure(let error):
                    if error.message == "Download cancelled." {
                        HydrationHUDController.shared.finish(path: stub.path)
                    } else {
                        HydrationHUDController.shared.showError(error.message, forPath: stub.path)
                    }
                }
            }
        )
    }

    private static let linkGate = FinderLinkGate()

    private static func handleCustomSchemeURL(_ url: URL, model: SyncModel) {
        linkGate.handle(url, confirm: confirmLink) { action in
            switch action {
            case .setSyncMode(let files, let onlineOnly):
                model.setSyncModeForLocalURLs(files, mode: onlineOnly ? .onlineOnly : .offline)
            case .copyShareLink(let file):
                model.createShareLinkForLocalURL(file) { result in
                    if case .success(let shareURL) = result {
                        let pb = NSPasteboard.general
                        pb.clearContents()
                        pb.setString(shareURL.absoluteString, forType: .string)
                    }
                }
            case .openWeb(let file):
                if let webURL = model.webURLForLocalURL(file) { NSWorkspace.shared.open(webURL) }
            }
        }
    }

    /// Asks about a link that did not come from TailDrive's own Finder menu.
    private static func confirmLink(_ action: FinderLinkAction) -> Bool {
        let alert = NSAlert()
        alert.alertStyle = .warning
        let files: [URL]
        let consequence: String
        let button: String
        switch action {
        case .setSyncMode(let urls, let onlineOnly):
            files = urls
            alert.messageText = onlineOnly
                ? "Make these items online-only?" : "Make these items available offline?"
            consequence = onlineOnly
                ? "Synced local copies will be replaced with placeholders."
                : "Full copies will be downloaded to this Mac."
            button = onlineOnly ? "Make Online-Only" : "Make Available Offline"
        case .copyShareLink(let url):
            files = [url]
            alert.messageText = "Create a share link?"
            consequence = "Anyone with the link can open this file for 7 days."
            button = "Create Link"
        case .openWeb:
            return true
        }
        let shown = files.prefix(5).map { url in
            let path = url.path.components(separatedBy: .controlCharacters).joined(separator: " ")
            return path.count > 160 ? "…" + path.suffix(160) : path
        }
        let more = files.count > shown.count ? ["and \(files.count - shown.count) more"] : []
        alert.informativeText = "Another app or a web page asked for this. \(consequence)\n\n"
            + (shown + more).joined(separator: "\n")
        alert.addButton(withTitle: "Cancel")
        alert.addButton(withTitle: button)
        NSApp.activate(ignoringOtherApps: true)
        return alert.runModal() == .alertSecondButtonReturn
    }

    private func registerBundleAndExtensionsIfNeeded() {
        let bundleURL = Bundle.main.bundleURL
        guard bundleURL.pathExtension == "app" else { return }
        let lsregister = "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister"
        guard FileManager.default.isExecutableFile(atPath: lsregister) else { return }
        let syncFolder = Self.model?.configuration?.folder
            ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("TailDrive", isDirectory: true)

        DispatchQueue.global(qos: .background).async {
            let buildKey = "TailDriveRegisteredExtensionBuild"
            let bundlePathKey = "TailDriveRegisteredBundlePath"
            let thumbSchemaKey = "TailDriveThumbnailCacheSchemaVersion"
            let currentThumbSchema = 2
            let currentBuild = [
                Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "",
                Bundle.main.object(forInfoDictionaryKey: "TailDriveCommitSHA") as? String ?? "",
            ].joined(separator: ":")
            let currentBundlePath = bundleURL.standardizedFileURL.path
            let defaults = UserDefaults.standard
            let previousBuild = defaults.string(forKey: buildKey)
            let buildChanged = !currentBuild.isEmpty && previousBuild != currentBuild
            let bundlePathChanged = defaults.string(forKey: bundlePathKey) != currentBundlePath
            let recordedThumbSchema = defaults.integer(forKey: thumbSchemaKey)
            let previousBuildNumber = previousBuild
                .flatMap { $0.split(separator: ":").first }
                .flatMap { Int($0) } ?? 0
            // Only invalidate Finder/QuickLook thumbnail caches when the thumbnail rendering schema
            // itself changes (builds 54+ already ran the v2 migration).
            let needsThumbnailCacheReset = recordedThumbSchema < currentThumbSchema && previousBuildNumber < 54
            if recordedThumbSchema < currentThumbSchema && !needsThumbnailCacheReset {
                defaults.set(currentThumbSchema, forKey: thumbSchemaKey)
            }

            guard buildChanged || bundlePathChanged || needsThumbnailCacheReset else {
                return
            }

            let pkill = "/usr/bin/pkill"
            let pluginkit = "/usr/bin/pluginkit"
            let uid = String(getuid())

            let extensions: [(String, String)] = [
                ("TailDriveThumbnailExtension.appex", "com.taildrive.macos.thumbnail"),
                ("TailDrivePreviewExtension.appex", "com.taildrive.macos.preview"),
                ("TailDriveFinderSync.appex", "com.taildrive.macos.findersync"),
            ]

            // 1. On upgrade, stop stale pre-upgrade XPC workers BEFORE re-registering so
            //    FinderSync stays enabled afterward and ThumbnailsAgent cannot reuse old binaries.
            if (buildChanged || bundlePathChanged), FileManager.default.isExecutableFile(atPath: pkill) {
                for procName in [
                    "TailDriveThumbnailExtension",
                    "TailDrivePreviewExtension",
                    "TailDriveFinderSync",
                ] {
                    Self.runQuietly(pkill, ["-u", uid, "-x", procName])
                }
            }

            // 2. Register the running app bundle with LaunchServices.
            Self.runQuietly(lsregister, ["-f", bundleURL.path])

            // 3. Remove any stale duplicate extension registrations (e.g., an older TailDrive.app
            //    in /Applications or ~/Downloads) and register/enable the running bundle's copies.
            if FileManager.default.isExecutableFile(atPath: pluginkit) {
                for (filename, bundleID) in extensions {
                    let appexURL = bundleURL
                        .appendingPathComponent("Contents/PlugIns/\(filename)")
                        .standardizedFileURL
                    guard FileManager.default.fileExists(atPath: appexURL.path) else { continue }
                    for registeredPath in Self.registeredPluginPaths(for: bundleID, pluginkit: pluginkit) {
                        let standardized = URL(fileURLWithPath: registeredPath).standardizedFileURL
                        if standardized != appexURL {
                            Self.runQuietly(pluginkit, ["-r", registeredPath])
                        }
                    }
                    Self.runQuietly(pluginkit, ["-a", appexURL.path])
                    Self.runQuietly(pluginkit, ["-e", "use", "-i", bundleID])
                }
            }

            if !currentBuild.isEmpty {
                defaults.set(currentBuild, forKey: buildKey)
            }
            defaults.set(currentBundlePath, forKey: bundlePathKey)

            // 4. Only when the thumbnail rendering schema version bumps, clear Quick Look &
            //    IconServices caches and touch existing `.taildrive` placeholders once.
            if needsThumbnailCacheReset {
                let qlmanage = "/usr/bin/qlmanage"
                if FileManager.default.isExecutableFile(atPath: qlmanage) {
                    Self.runQuietly(qlmanage, ["-r"])
                    Self.runQuietly(qlmanage, ["-r", "cache"])
                }
                if FileManager.default.isExecutableFile(atPath: pkill) {
                    for procName in [
                        "TailDriveThumbnailExtension",
                        "com.apple.quicklook.ThumbnailsAgent",
                        "iconservicesagent",
                    ] {
                        Self.runQuietly(pkill, ["-u", uid, "-x", procName])
                    }
                }
                _ = FinderDecoration.invalidatePlaceholderThumbnails(under: syncFolder)
                defaults.set(currentThumbSchema, forKey: thumbSchemaKey)
            }
        }
    }

    private nonisolated static func runQuietly(_ executable: String, _ args: [String]) {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: executable)
        proc.arguments = args
        proc.standardOutput = FileHandle.nullDevice
        proc.standardError = FileHandle.nullDevice
        try? proc.run()
        proc.waitUntilExit()
    }

    private nonisolated static func registeredPluginPaths(for bundleID: String, pluginkit: String) -> [String] {
        let proc = Process()
        proc.executableURL = URL(fileURLWithPath: pluginkit)
        proc.arguments = ["-m", "-v", "-A", "-D", "-i", bundleID]
        let stdout = Pipe()
        proc.standardOutput = stdout
        proc.standardError = FileHandle.nullDevice
        do {
            try proc.run()
        } catch {
            return []
        }
        let data = stdout.fileHandleForReading.readDataToEndOfFile()
        proc.waitUntilExit()
        guard let output = String(data: data, encoding: .utf8) else { return [] }
        return output
            .split(whereSeparator: \.isNewline)
            .compactMap { line -> String? in
                guard let lastField = line.split(separator: "\t").last else { return nil }
                let path = lastField.trimmingCharacters(in: .whitespaces)
                return path.hasPrefix("/") ? path : nil
            }
    }
}
