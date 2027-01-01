import AppKit
import SwiftUI
import TailDriveFFI
import TailDriveSyncKit

@MainActor
final class PreferencesWindowController: NSObject, NSWindowDelegate {
    static let shared = PreferencesWindowController()

    private var window: NSWindow?

    func show(model: SyncModel, updater: AppUpdater) {
        if let existing = window {
            NSApp.activate(ignoringOtherApps: true)
            existing.makeKeyAndOrderFront(nil)
            return
        }

        let rootView = PreferencesView(model: model, updater: updater) { [weak self] in
            self?.close()
        }
        let hosting = NSHostingController(rootView: rootView)
        hosting.sizingOptions = [.preferredContentSize]
        let win = NSWindow(contentViewController: hosting)
        win.title = "TailDrive Preferences"
        win.styleMask = [.titled, .closable, .miniaturizable]
        win.isReleasedWhenClosed = false
        win.delegate = self
        win.center()
        window = win

        NSApp.activate(ignoringOtherApps: true)
        win.makeKeyAndOrderFront(nil)
    }

    func close() {
        window?.orderOut(nil)
        window = nil
    }

    func windowWillClose(_ notification: Notification) {
        window = nil
    }
}

struct PreferencesView: View {
    @ObservedObject var model: SyncModel
    @ObservedObject var updater: AppUpdater
    let onClose: () -> Void
    @State private var address = ""
    @State private var token = ""
    @State private var folder = DriveConfiguration.defaultFolder
    @State private var error: String?

    var body: some View {
        Form {
            connectionFields
            Divider()
            if !model.folders.isEmpty {
                HStack {
                    Text("Folder Sync Mode").font(.headline)
                    Spacer()
                    Text("\(model.folders.count) \(model.folders.count == 1 ? "folder" : "folders")")
                        .font(.caption).monospacedDigit()
                        .foregroundStyle(DriveTextStyle.metadata)
                }
                ViewThatFits(in: .vertical) {
                    folderRows
                    ScrollView {
                        folderRows
                            .padding(.horizontal, 10)
                            .padding(.vertical, 6)
                    }
                    .scrollIndicators(.visible)
                    .background(.quaternary.opacity(0.25), in: RoundedRectangle(cornerRadius: 6))
                }
                .frame(maxHeight: 232)
                Text("Online-only folders store 0 B placeholders in Finder. Press Spacebar for Quick Look previews or double-click to download and open in native macOS apps.")
                    .font(.caption)
                    .foregroundStyle(DriveTextStyle.metadata)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
                Divider()
            }
            Text("Online-Only Storage").font(.headline)
            storageFields
            Text("Files opened from online-only folders automatically return to 0 B placeholders once idle and synced.")
                .font(.caption)
                .foregroundStyle(DriveTextStyle.metadata)
                .fixedSize(horizontal: false, vertical: true)
                .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
            Divider()
            updateFields
        }
        .padding(20)
        .frame(width: 560)
        .onAppear {
            address = model.configuration?.server.absoluteString ?? ""
            folder = model.folder
            do { token = try model.token() } catch { self.error = error.localizedDescription }
        }
    }

    @ViewBuilder
    private var connectionFields: some View {
        TextField("Server", text: $address, prompt: Text("https://host.tailnet.ts.net"))
        SecureField("API token", text: $token, prompt: Text("Optional with Tailscale identity"))
        LabeledContent("Sync folder") {
            HStack {
                Text(folder.path(percentEncoded: false)).lineLimit(1).truncationMode(.head)
                    .help(folder.path)
                Spacer()
                Button("Choose…", action: chooseFolder)
            }
        }
        if let error {
            Text(error).foregroundStyle(DriveTextStyle.failure)
        }
        HStack {
            Spacer()
            if model.saving { ProgressView().controlSize(.small) }
            Button("Save") {
                error = nil
                model.saveSettings(serverAddress: address, token: token, folder: folder) { message in
                    if let message { error = message } else { onClose() }
                }
            }
            .keyboardShortcut(.defaultAction)
            .disabled(address.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || model.saving)
        }
    }

    private var folderRows: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(model.folders) { folder in
                let mode = Picker("Sync mode for \(folder.name)", selection: Binding(
                    get: { folder.syncMode },
                    set: { next in
                        if next != folder.syncMode {
                            model.setFolderSyncMode(path: folder.path, mode: next)
                        }
                    }
                )) {
                    Text("Available offline").tag(SyncMode.offline)
                    Text("Online-only").tag(SyncMode.onlineOnly)
                }
                .pickerStyle(.segmented)
                .labelsHidden()
                .frame(width: 220)
                .disabled(model.connection != .online || model.busyFolderPath != nil)
                let usage = Text(folder.syncMode == .onlineOnly
                     ? "\(ByteCountFormatter.string(fromByteCount: Int64(folder.remoteBytes), countStyle: .file)) cloud · \(ByteCountFormatter.string(fromByteCount: Int64(folder.localBytes), countStyle: .file)) local"
                     : "\(ByteCountFormatter.string(fromByteCount: Int64(folder.localBytes), countStyle: .file)) on this Mac")
                    .font(.caption)
                    .monospacedDigit()
                    .foregroundStyle(DriveTextStyle.metadata)

                ViewThatFits(in: .horizontal) {
                    HStack {
                        VStack(alignment: .leading, spacing: 1) {
                            Text(folder.name)
                            usage
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        mode
                    }
                    VStack(alignment: .leading, spacing: 2) {
                        Text(folder.name).fixedSize(horizontal: false, vertical: true)
                        HStack {
                            usage
                            Spacer(minLength: 8)
                            mode
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var storageFields: some View {
        Picker("Temporary local cache", selection: Binding(
            get: { model.onlineOnlyCacheLimit },
            set: { model.setOnlineOnlyCacheLimit($0) }
        )) {
            ForEach(OnlineOnlyCacheLimit.allCases) { limit in
                Text(limit.label).tag(limit)
            }
        }
        LabeledContent("Space reclamation") {
            HStack(spacing: 8) {
                Spacer()
                Button("Free Up Temporary Copies") {
                    model.freeAllTemporaryCopies()
                }
                .disabled(model.busyFolderPath != nil || model.connection != .online)
            }
        }
        LabeledContent("Finder badges & menu") {
            HStack(spacing: 8) {
                Spacer()
                Button("Open Extension Settings…") {
                    if let url = URL(string: "x-apple.systempreferences:com.apple.ExtensionsPreferences") {
                        NSWorkspace.shared.open(url)
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var updateFields: some View {
        Toggle("Automatically check for releases on main", isOn: $updater.autoCheckEnabled)
        LabeledContent("Current version") {
            HStack(spacing: 8) {
                Text(updater.currentBuild.version)
                    .font(.system(.body, design: .monospaced))
                    .foregroundStyle(DriveTextStyle.metadata)
                Spacer()
                if let release = updater.state.availableRelease {
                    Button("Update & Restart") {
                        updater.installUpdate(
                            release,
                            beforeExit: { model.prepareForShutdown() },
                            terminate: { NSApp.terminate(nil) }
                        )
                    }
                    .disabled(updater.state.isBusy)
                } else {
                    Button("Check for Updates") {
                        updater.checkForUpdates(manual: true)
                    }
                    .disabled(updater.state.isBusy)
                }
            }
        }
        if let summary = updateStatusSummary {
            Text(summary)
                .font(.caption)
                .foregroundStyle(isUpdateError ? DriveTextStyle.failure : .metadata)
        }
    }

    private var isUpdateError: Bool {
        if case .error = updater.state { return true }
        return false
    }

    private var updateStatusSummary: String? {
        switch updater.state {
        case .idle:
            return nil
        case .checking:
            return "Checking GitHub Releases…"
        case .upToDate:
            return "You are on the latest release (\(updater.currentBuild.shortSha))."
        case .available(let release):
            return "New build available: \(release.version)"
        case .downloading(let release, let fraction):
            if let fraction {
                return "Downloading \(release.shortSha) (\(Int(fraction * 100))%)…"
            }
            return "Downloading \(release.shortSha)…"
        case .installing(let release):
            return "Installing \(release.shortSha) and restarting…"
        case .error(let message):
            return message
        }
    }

    private func chooseFolder() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.canCreateDirectories = true
        panel.directoryURL = folder.deletingLastPathComponent()
        if panel.runModal() == .OK, let selected = panel.url { folder = selected }
    }
}
