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

    private let state = HydrationHUDState()
    private var panel: NSPanel?
    private var showTimer: Timer?

    func begin(stub: PlaceholderStub, onCancel: @escaping () -> Void) {
        showTimer?.invalidate()
        state.fileName = stub.name
        state.filePath = stub.path
        state.sizeText = ByteCountFormatter.string(fromByteCount: Int64(stub.sizeBytes), countStyle: .file)
        state.progress = nil
        state.bytesPerSecond = 0
        state.errorMessage = nil
        state.onCancel = onCancel

        // Delay showing HUD slightly so tiny files that finish in <180ms open seamlessly with zero flicker.
        showTimer = Timer.scheduledTimer(withTimeInterval: 0.18, repeats: false) { [weak self] _ in
            Task { @MainActor in
                self?.presentPanel()
            }
        }
    }

    func update(progress: Double?, bytesPerSecond: Double) {
        state.progress = progress
        state.bytesPerSecond = bytesPerSecond
    }

    func showError(_ message: String) {
        showTimer?.invalidate()
        state.errorMessage = message
        presentPanel()
    }

    func finish() {
        showTimer?.invalidate()
        showTimer = nil
        panel?.orderOut(nil)
    }

    private func presentPanel() {
        if panel == nil {
            let hosting = NSHostingController(rootView: HydrationHUDView(state: state, onDismiss: { [weak self] in
                self?.finish()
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
