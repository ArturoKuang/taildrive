import AppKit
import SwiftUI
import TailDriveSyncKit

/// Lightweight Dropbox-style floating download HUD shown only when opening an online-only
/// file in Finder takes longer than a brief moment to download before launching its native app.
@MainActor
final class HydrationHUDState: ObservableObject {
    @Published var fileName: String = ""
    @Published var filePath: String = ""
    @Published var sizeText: String = ""
    @Published var progress: Double?
    @Published var bytesPerSecond: Double = 0
    @Published var errorMessage: String?
    var onCancel: (() -> Void)?
}

@MainActor
final class HydrationHUDController {
    static let shared = HydrationHUDController()

    private struct ActiveEntry {
        let stub: PlaceholderStub
        var progress: Double?
        var bytesPerSecond: Double
        let onCancel: () -> Void
    }

    private let state = HydrationHUDState()
    private var active: [String: ActiveEntry] = [:]
    private var panel: NSPanel?
    private var showTimer: Timer?

    func begin(stub: PlaceholderStub, onCancel: @escaping () -> Void) {
        active[stub.path] = ActiveEntry(stub: stub, progress: nil, bytesPerSecond: 0, onCancel: onCancel)
        state.errorMessage = nil
        refreshState()

        // Delay showing HUD slightly so tiny files that finish in <180ms open seamlessly with zero flicker.
        if panel?.isVisible != true && showTimer == nil {
            showTimer = Timer.scheduledTimer(withTimeInterval: 0.18, repeats: false) { [weak self] _ in
                Task { @MainActor in
                    guard let self, !self.active.isEmpty else { return }
                    self.presentPanel()
                }
            }
        }
    }

    func update(path: String, progress: Double?, bytesPerSecond: Double) {
        guard var entry = active[path] else { return }
        entry.progress = progress
        entry.bytesPerSecond = bytesPerSecond
        active[path] = entry
        refreshState()
    }

    func showError(_ message: String, forPath path: String) {
        active.removeValue(forKey: path)
        showTimer?.invalidate()
        showTimer = nil
        state.errorMessage = message
        presentPanel()
    }

    func finish(path: String) {
        active.removeValue(forKey: path)
        if active.isEmpty {
            dismiss()
        } else {
            refreshState()
        }
    }

    func dismiss() {
        active.removeAll()
        showTimer?.invalidate()
        showTimer = nil
        panel?.orderOut(nil)
    }

    private func refreshState() {
        guard !active.isEmpty else { return }
        let entries = Array(active.values)
        if entries.count == 1, let only = entries.first {
            state.fileName = only.stub.name
            state.filePath = only.stub.path
            state.sizeText = ByteCountFormatter.string(fromByteCount: Int64(only.stub.sizeBytes), countStyle: .file)
            state.progress = only.progress
            state.bytesPerSecond = only.bytesPerSecond
        } else {
            let totalBytes = entries.reduce(UInt64(0)) { $0 + $1.stub.sizeBytes }
            let knownProgress = entries.compactMap(\.progress)
            let avgProgress = knownProgress.isEmpty
                ? nil
                : knownProgress.reduce(0, +) / Double(entries.count)
            state.fileName = "Downloading \(entries.count) files"
            state.filePath = ""
            state.sizeText = ByteCountFormatter.string(fromByteCount: Int64(totalBytes), countStyle: .file)
            state.progress = avgProgress
            state.bytesPerSecond = entries.reduce(0) { $0 + $1.bytesPerSecond }
        }
        state.onCancel = { [weak self] in
            guard let self else { return }
            let cancelHandlers = Array(self.active.values.map(\.onCancel))
            for cancel in cancelHandlers { cancel() }
        }
    }

    private func presentPanel() {
        if panel == nil {
            let hosting = NSHostingController(rootView: HydrationHUDView(state: state, onDismiss: { [weak self] in
                self?.dismiss()
            }))
            let hud = NSPanel(
                contentRect: NSRect(x: 0, y: 0, width: 340, height: 96),
                styleMask: [.titled, .closable, .nonactivatingPanel, .hudWindow],
                backing: .buffered,
                defer: false
            )
            hud.title = "TailDrive"
            hud.level = .floating
            hud.isFloatingPanel = true
            hud.hidesOnDeactivate = false
            hud.isReleasedWhenClosed = false
            hud.contentViewController = hosting
            hud.center()
            panel = hud
        }
        panel?.orderFrontRegardless()
    }
}

private struct HydrationHUDView: View {
    @ObservedObject var state: HydrationHUDState
    let onDismiss: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Image(systemName: state.errorMessage == nil ? "icloud.and.arrow.down" : "exclamationmark.triangle")
                    .foregroundStyle(state.errorMessage == nil ? Color.accentColor : Color.orange)
                VStack(alignment: .leading, spacing: 2) {
                    Text(state.fileName)
                        .font(.system(size: 13, weight: .semibold))
                        .lineLimit(1)
                        .truncationMode(.middle)
                    if let error = state.errorMessage {
                        Text(error)
                            .font(.system(size: 11))
                            .foregroundStyle(.secondary)
                            .lineLimit(2)
                    } else {
                        HStack(spacing: 6) {
                            Text("Downloading from TailDrive (\(state.sizeText))…")
                                .font(.system(size: 11))
                                .foregroundStyle(.secondary)
                            if state.bytesPerSecond > 0 {
                                Text("· \(ByteCountFormatter.string(fromByteCount: Int64(state.bytesPerSecond), countStyle: .file))/s")
                                    .font(.system(size: 11))
                                    .monospacedDigit()
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .lineLimit(1)
                    }
                }
                Spacer(minLength: 4)
                if state.errorMessage != nil {
                    Button("Close", action: onDismiss)
                        .controlSize(.small)
                } else {
                    Button("Cancel") {
                        state.onCancel?()
                        onDismiss()
                    }
                    .controlSize(.small)
                }
            }

            if state.errorMessage == nil {
                if let progress = state.progress {
                    ProgressView(value: progress)
                } else {
                    ProgressView()
                        .progressViewStyle(.linear)
                }
            }
        }
        .padding(14)
        .frame(width: 340)
    }
}
