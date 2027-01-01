import AppKit
import SwiftUI
import TailDriveFFI
import TailDriveSyncKit

struct DrivePopover: View {
    @ObservedObject var model: SyncModel
    @ObservedObject var updater: AppUpdater
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.colorSchemeContrast) private var contrast

    private var accent: Color {
        colorScheme == .dark ? Color(red: 0.23, green: 0.51, blue: 0.96) : Color(red: 0.15, green: 0.39, blue: 0.92)
    }

    private var cloudForeground: Color {
        colorScheme == .dark ? Color(red: 0.49, green: 0.83, blue: 0.99) : Color(red: 0.01, green: 0.41, blue: 0.63)
    }

    private var cloudBackground: Color {
        colorScheme == .dark ? Color(red: 0.22, green: 0.74, blue: 0.97).opacity(0.16) : Color(red: 0.94, green: 0.98, blue: 1.0)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            header
            Divider()
            quota
            if let banner = updateBanner { banner }
            if let notice = model.statusNotice { noticeBanner(notice) }
            if let message = statusMessage ?? model.syncError { statusBanner(message) }
            Divider()
            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                    if !model.folders.isEmpty {
                        foldersSection
                        Divider()
                    }
                    transfers
                    Divider()
                    recent
                }
            }
            .scrollBounceBehavior(.basedOnSize)
            Divider()
            footer
        }
        .padding(12)
        .frame(width: 344, height: 470)
        .background {
            if contrast == .increased {
                Color(nsColor: .windowBackgroundColor)
            }
        }
        .tint(accent)
    }

    private var header: some View {
        HStack(spacing: 8) {
            Circle()
                .fill(model.connection == .online ? .green : .secondary)
                .frame(width: 8, height: 8)
                .accessibilityLabel(model.connection == .online ? "Tailscale host reachable" : "TailDrive unavailable")
            Text(model.node).font(.system(size: 14, weight: .semibold))
            Spacer()
            Button(model.paused ? "Resume" : "Pause") { model.setPaused(!model.paused) }
                .disabled(model.configuration == nil)
                .controlSize(.small)
        }
    }

    private var quota: some View {
        let used = model.quota?.usedBytes ?? 0
        let limit = model.quota?.limitBytes ?? 5 * 1024 * 1024 * 1024
        let fraction = limit == 0 ? 1 : min(Double(used) / Double(limit), 1)
        let status = model.quota?.status
        let color: Color = status == .full ? .red : status == .warn ? .orange : accent
        let saved = model.cloudTotalBytes > model.localTotalBytes ? model.cloudTotalBytes - model.localTotalBytes : 0
        return VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text("Cloud storage").fontWeight(.medium)
                Spacer()
                Text(model.quota == nil ? "— / \(gb(limit))" : "\(gb(used, includeUnit: false)) / \(gb(limit))")
                    .monospacedDigit()
                    .foregroundStyle(DriveTextStyle.metadata)
            }
            .font(.system(size: 11))
            ProgressView(value: fraction).tint(color)
                .accessibilityLabel("Storage usage")
            if model.cloudTotalBytes > 0 || model.localTotalBytes > 0 {
                HStack(spacing: 6) {
                    Text("This Mac: \(bytes(model.localTotalBytes))")
                        .monospacedDigit()
                        .foregroundStyle(DriveTextStyle.metadata)
                    if saved > 0 {
                        Text("·")
                            .foregroundStyle(.tertiary)
                        Text("\(bytes(saved)) saved online-only")
                            .monospacedDigit()
                            .foregroundStyle(cloudForeground)
                    }
                    Spacer(minLength: 0)
                }
                .font(.system(size: 10))
            }
        }
    }

    private var foldersSection: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("Folders").font(.system(size: 11, weight: .semibold))
            ForEach(model.folders) { folder in
                let isOnlineOnly = folder.syncMode == .onlineOnly
                let modeName = isOnlineOnly ? "Online-only" : "Available offline"
                let isBusy = model.busyFolderPath == folder.path
                HStack(spacing: 8) {
                    Image(systemName: isOnlineOnly ? "icloud" : "checkmark.circle.fill")
                        .foregroundStyle(isOnlineOnly ? cloudForeground : .green)
                        .frame(width: 16)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(folder.name)
                            .font(.system(size: 13, weight: .medium))
                            .lineLimit(1)
                            .truncationMode(.middle)
                            .help(folder.path)
                        Text(folderSubtitle(folder))
                            .font(.system(size: 10))
                            .monospacedDigit()
                            .foregroundStyle(DriveTextStyle.metadata)
                            .lineLimit(1)
                    }
                    Spacer(minLength: 4)
                    if isBusy {
                        ProgressView().controlSize(.small)
                    } else {
                        Menu {
                            Button {
                                if isOnlineOnly {
                                    model.setFolderSyncMode(path: folder.path, mode: .offline)
                                }
                            } label: {
                                Label(
                                    isOnlineOnly ? "Make available offline" : "Available offline (Active)",
                                    systemImage: "checkmark.circle.fill"
                                )
                            }
                            .disabled(!isOnlineOnly || model.connection != .online)

                            Button {
                                if !isOnlineOnly {
                                    model.setFolderSyncMode(path: folder.path, mode: .onlineOnly)
                                }
                            } label: {
                                Label(
                                    isOnlineOnly ? "Online-only (Active)" : "Make online-only",
                                    systemImage: "icloud"
                                )
                            }
                            .disabled(isOnlineOnly || model.connection != .online)

                            if isOnlineOnly && folder.hydratedFileCount > 0 {
                                Divider()
                                Button {
                                    model.freeLocalCopies(under: folder.path)
                                } label: {
                                    Label(
                                        "Free up local space (\(bytes(folder.localBytes)))",
                                        systemImage: "arrow.up.to.line.compact"
                                    )
                                }
                            }

                            Divider()
                            Button {
                                NSWorkspace.shared.activateFileViewerSelecting([model.revealURL(for: folder.path)])
                            } label: {
                                Label("Reveal in Finder", systemImage: "folder")
                            }
                        } label: {
                            Text(modeName)
                                .font(.system(size: 11, weight: .medium))
                                .padding(.horizontal, 7)
                                .padding(.vertical, 3)
                                .foregroundStyle(isOnlineOnly ? cloudForeground : .green)
                                .background(
                                    isOnlineOnly ? cloudBackground : Color.green.opacity(0.1),
                                    in: Capsule()
                                )
                        }
                        .menuStyle(.borderlessButton)
                    .tint(colorScheme == .dark
                        ? Color(red: 153/255, green: 194/255, blue: 1)
                        : Color(red: 25/255, green: 69/255, blue: 161/255))
                        .fixedSize()
                        .accessibilityLabel("Sync mode for \(folder.name)")
                        .accessibilityValue(modeName)
                        .help("Change sync mode for \(folder.name)")
                    }
                }
                .padding(.vertical, 2)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func folderSubtitle(_ folder: FolderSyncSummary) -> String {
        if folder.syncMode == .onlineOnly {
            if folder.hydratedFileCount > 0 {
                let label = folder.hydratedFileCount == 1 ? "1 local copy" : "\(folder.hydratedFileCount) local copies"
                return "\(bytes(folder.remoteBytes)) in cloud · \(label) (\(bytes(folder.localBytes)))"
            }
            return "\(bytes(folder.remoteBytes)) in cloud · 0 B local"
        }
        return "\(bytes(folder.localBytes)) on this Mac"
    }

    private var transfers: some View {
        let activeCount = model.transfers.filter {
            if case .active = $0.state { return true }
            return false
        }.count
        return VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(activeCount > 0 ? "Transfers (\(activeCount) active)" : "Transfers")
                    .font(.system(size: 11, weight: .semibold))
                Spacer(minLength: 0)
            }
            if model.transfers.isEmpty {
                Text(model.paused ? "Sync paused" : "No active transfers")
                    .font(.system(size: 11)).foregroundStyle(DriveTextStyle.metadata)
            }
            ForEach(model.transfers) { transfer in
                let operation = transfer.direction == .upload ? "upload" : "download"
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 3) {
                        Image(systemName: transfer.direction == .upload ? "arrow.up.circle" : "arrow.down.circle")
                            .font(.system(size: 11))
                            .foregroundStyle(transfer.direction == .upload ? accent : cloudForeground)
                            .accessibilityLabel(transfer.direction == .upload ? "Uploading" : "Downloading")
                        Text(name(transfer.path)).font(.system(size: 13)).lineLimit(1)
                            .truncationMode(.middle)
                            .help(transfer.path)
                        Spacer(minLength: 0)
                        switch transfer.state {
                        case .active:
                            if transfer.bytesPerSecond > 0 {
                                Text(speed(transfer.bytesPerSecond)).font(.system(size: 11))
                                    .monospacedDigit().foregroundStyle(DriveTextStyle.metadata).fixedSize()
                            }
                            Button {
                                model.cancel(transfer.path)
                            } label: {
                                Image(systemName: "xmark")
                                    .font(.system(size: 10))
                            }
                            .controlSize(.small)
                            .help("Cancel \(operation) of \(transfer.path)")
                            .accessibilityLabel("Cancel \(operation) of \(transfer.path)")
                        case .retrying, .stillChanging, .failed, .cancelled:
                            Button("Retry") { model.retry(transfer.path) }
                                .controlSize(.small)
                                .accessibilityLabel("Retry \(operation) of \(transfer.path)")
                        }
                    }
                    switch transfer.state {
                    case .active:
                        if let value = transfer.progress {
                            HStack(spacing: 6) {
                                ProgressView(value: value)
                                    .accessibilityLabel("Progress of \(operation) for \(transfer.path)")
                                    .accessibilityValue(Text(value, format: .percent.precision(.fractionLength(0))))
                                Text(value, format: .percent.precision(.fractionLength(0)))
                                    .font(.system(size: 11)).monospacedDigit().fixedSize()
                                    .accessibilityHidden(true)
                            }
                        } else {
                            ProgressView().controlSize(.small)
                                .accessibilityLabel("Progress of \(operation) for \(transfer.path)")
                        }
                    case .retrying(let attempt, let reason):
                        Text("Retrying (attempt \(attempt)): \(reason)").foregroundStyle(DriveTextStyle.retrying).font(.system(size: 11))
                    case .stillChanging:
                        Text("This file is still changing. It will upload after the changes stop.")
                            .foregroundStyle(DriveTextStyle.metadata).font(.system(size: 11))
                    case .failed(let message):
                        Text(message).foregroundStyle(DriveTextStyle.failure).font(.system(size: 11))
                    case .cancelled:
                        Text("Cancelled").foregroundStyle(DriveTextStyle.metadata).font(.system(size: 11))
                    }
                }
                .padding(.vertical, 3)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var recent: some View {
        let paths = model.recent.prefix(5)
        return VStack(alignment: .leading, spacing: 0) {
            Text("Recent files").font(.system(size: 11, weight: .semibold)).padding(.bottom, 4)
            if model.recent.isEmpty {
                Text("No recent files").font(.system(size: 11)).foregroundStyle(DriveTextStyle.metadata)
            }
            ForEach(paths, id: \.self) { path in
                let file = name(path)
                let duplicate = paths.contains { $0 != path && name($0) == file }
                Button {
                    NSWorkspace.shared.activateFileViewerSelecting([model.revealURL(for: path)])
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "doc").foregroundStyle(.secondary)
                        ViewThatFits(in: .horizontal) {
                            if duplicate {
                                let parent = path.split(separator: "/").dropLast().joined(separator: "/")
                                HStack(spacing: 8) {
                                    Text(file)
                                    Spacer(minLength: 0)
                                    Text(parent.isEmpty ? "Drive root" : parent)
                                        .font(.system(size: 11))
                                        .foregroundStyle(DriveTextStyle.metadata)
                                }
                                .lineLimit(1)
                            }
                            Text(file).lineLimit(1).truncationMode(.middle)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        Image(systemName: "arrow.up.right.square").foregroundStyle(.secondary)
                    }
                    .font(.system(size: 13))
                    .frame(height: 30)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Reveal \(path) in Finder")
                .help("Reveal \(path) in Finder")
            }
        }
    }

    private var footer: some View {
        HStack(spacing: 6) {
            Button(model.folder == DriveConfiguration.defaultFolder ? "Open ~/TailDrive" : "Open Folder") {
                NSWorkspace.shared.open(model.folder)
            }
            .disabled(model.configuration == nil)
            Spacer(minLength: 0)
            Button("Web UI") {
                if let server = model.configuration?.server { NSWorkspace.shared.open(server) }
            }
            .disabled(model.configuration == nil)
            Button("Preferences") { showPreferences() }
        }
        .controlSize(.small)
    }

    private var statusMessage: String? {
        switch model.connection {
        case .setup: return "Set up your TailDrive server in Preferences."
        case .checking: return "Connecting to TailDrive…"
        case .online: return nil
        case .offline: return "Offline. Your available-offline files are ready to edit."
        case .unreachable: return "Could not reach \(model.node). Check your Tailscale connection."
        case .unauthorized: return "Sign-in failed. Check your API token or Tailscale identity."
        case .error(let message): return message
        }
    }

    private func noticeBanner(_ message: String) -> some View {
        HStack(spacing: 6) {
            Image(systemName: "icloud").foregroundStyle(cloudForeground)
            Text(message)
                .font(.system(size: 11))
                .lineLimit(4)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            Button {
                model.dismissNotice()
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 10))
            }
            .controlSize(.small)
            .help("Dismiss notice")
            .accessibilityLabel("Dismiss notice")
        }
        .padding(.vertical, 6)
        .padding(.horizontal, 7)
        .background(cloudBackground, in: RoundedRectangle(cornerRadius: 6))
    }

    private var updateBanner: AnyView? {
        switch updater.state {
        case .available(let release):
            return AnyView(
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 6) {
                        Image(systemName: "arrow.down.circle.fill").foregroundStyle(accent)
                        Text("Update available (\(release.shortSha))")
                            .font(.system(size: 11, weight: .semibold))
                            .lineLimit(1)
                        Spacer(minLength: 0)
                        Button("Update & Restart") {
                            updater.installUpdate(
                                release,
                                beforeExit: { model.prepareForShutdown() },
                                terminate: { NSApp.terminate(nil) }
                            )
                        }
                        .controlSize(.small)
                    }
                    if !release.notes.isEmpty {
                        Text(release.notes)
                            .font(.system(size: 10))
                            .foregroundStyle(DriveTextStyle.metadata)
                            .lineLimit(2)
                    }
                }
                .padding(8)
                .background(accent.opacity(0.1), in: RoundedRectangle(cornerRadius: 6))
            )
        case .downloading(let release, let fraction):
            return AnyView(
                VStack(alignment: .leading, spacing: 4) {
                    Text("Downloading TailDrive \(release.shortSha)…")
                        .font(.system(size: 11, weight: .medium))
                    if let fraction {
                        ProgressView(value: fraction)
                    } else {
                        ProgressView().controlSize(.small)
                    }
                }
                .padding(8)
                .background(accent.opacity(0.08), in: RoundedRectangle(cornerRadius: 6))
            )
        case .installing(let release):
            return AnyView(
                HStack(spacing: 6) {
                    ProgressView().controlSize(.small)
                    Text("Installing \(release.shortSha) and restarting…")
                        .font(.system(size: 11))
                }
                .padding(8)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(accent.opacity(0.08), in: RoundedRectangle(cornerRadius: 6))
            )
        case .error(let message):
            return AnyView(
                HStack(spacing: 6) {
                    Text("Update failed: \(message)")
                        .font(.system(size: 10))
                        .foregroundStyle(DriveTextStyle.failure)
                        .lineLimit(2)
                    Spacer(minLength: 0)
                    Button("Retry") { updater.checkForUpdates(manual: true) }
                        .controlSize(.mini)
                }
                .padding(6)
                .background(Color.red.opacity(0.08), in: RoundedRectangle(cornerRadius: 6))
            )
        case .idle, .checking, .upToDate:
            return nil
        }
    }

    private func statusBanner(_ message: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            if model.connection == .unreachable || model.connection == .offline {
                Label(message, systemImage: model.connection == .offline ? "wifi.slash" : "exclamationmark.triangle")
                    .font(.system(size: 11, weight: .medium))
                HStack {
                    Button("Retry") { model.syncNow() }
                    if model.connection == .unreachable {
                        Button("Open Tailscale") {
                            if let url = URL(string: "tailscale://") { NSWorkspace.shared.open(url) }
                        }
                    }
                }
                .controlSize(.small)
            } else {
                Text(message).font(.system(size: 11)).foregroundStyle(DriveTextStyle.metadata)
            }
        }
    }

    private func showPreferences() {
        PreferencesWindowController.shared.show(model: model, updater: updater)
    }

    private func name(_ path: String) -> String {
        path.split(separator: "/").last.map(String.init) ?? path
    }

    private func gb(_ bytes: UInt64, includeUnit: Bool = true) -> String {
        let value = (Double(bytes) / (1024 * 1024 * 1024)).formatted(.number.precision(.fractionLength(2)))
        return includeUnit ? value + " GB" : value
    }

    private func bytes(_ value: UInt64) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(value), countStyle: .file)
    }

    private func speed(_ bytes: Double) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(bytes), countStyle: .file) + "/s"
    }
}
