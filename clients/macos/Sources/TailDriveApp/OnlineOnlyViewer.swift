import AppKit
import AVKit
import Combine
import PDFKit
import SwiftUI
import TailDriveSyncKit

enum ViewerMediaKind {
    case image
    case video
    case audio
    case pdf
    case text
    case external

    static func classify(name: String, mime: String?) -> ViewerMediaKind {
        let lowerMime = (mime ?? "").lowercased()
        let ext = URL(fileURLWithPath: name).pathExtension.lowercased()

        if lowerMime == "image/svg+xml" || ext == "svg" { return .text }
        if lowerMime.hasPrefix("image/")
            || ["jpg", "jpeg", "png", "webp", "gif", "bmp", "tif", "tiff", "heic", "heif", "avif"].contains(ext) {
            return .image
        }
        if lowerMime.hasPrefix("video/")
            || ["mp4", "mov", "m4v", "webm", "mkv", "avi", "3gp", "mts"].contains(ext) {
            return .video
        }
        if lowerMime.hasPrefix("audio/")
            || ["mp3", "m4a", "wav", "aac", "flac", "ogg", "opus", "aiff"].contains(ext) {
            return .audio
        }
        if lowerMime == "application/pdf" || ext == "pdf" {
            return .pdf
        }
        let textExts: Set<String> = [
            "txt", "md", "markdown", "json", "yaml", "yml", "toml", "xml", "csv", "tsv",
            "log", "ini", "cfg", "conf", "rs", "ts", "tsx", "js", "jsx", "py", "go",
            "java", "kt", "swift", "c", "h", "cpp", "hpp", "rb", "php", "sh", "zsh",
            "sql", "html", "htm", "css", "scss",
        ]
        if lowerMime.hasPrefix("text/")
            || lowerMime == "application/json"
            || lowerMime == "application/xml"
            || lowerMime == "application/javascript"
            || textExts.contains(ext) {
            return .text
        }
        return .external
    }
}

struct ViewerEntry: Identifiable, Equatable {
    let id: String
    let stubURL: URL
    let stub: PlaceholderStub

    var kind: ViewerMediaKind {
        ViewerMediaKind.classify(name: stub.name, mime: stub.mime)
    }
}

@MainActor
final class OnlineOnlyViewerState: ObservableObject {
    @Published var entries: [ViewerEntry] = []
    @Published var currentIndex: Int = 0
    @Published var isLoading = false
    @Published var errorMessage: String?
    @Published var image: NSImage?
    @Published var previewImageIsThumb = false
    @Published var pdfDocument: PDFDocument?
    @Published var textContent: String?
    @Published var textTruncated = false
    @Published var player: AVPlayer?
    @Published var videoPoster: NSImage?
    @Published var videoPlaying = false
    @Published var actionBusy = false
    @Published var actionNotice: String?

    weak var model: SyncModel?
    private var loadGeneration = 0
    private var playerStatusCancellable: AnyCancellable?

    var current: ViewerEntry? {
        guard entries.indices.contains(currentIndex) else { return nil }
        return entries[currentIndex]
    }

    var canGoPrevious: Bool { currentIndex > 0 }
    var canGoNext: Bool { currentIndex + 1 < entries.count }

    func open(entry: ViewerEntry, siblings: [ViewerEntry], model: SyncModel) {
        self.model = model
        self.entries = siblings.isEmpty ? [entry] : siblings
        self.currentIndex = self.entries.firstIndex(where: { $0.id == entry.id }) ?? 0
        loadCurrent()
    }

    func goPrevious() {
        guard canGoPrevious else { return }
        currentIndex -= 1
        loadCurrent()
    }

    func goNext() {
        guard canGoNext else { return }
        currentIndex += 1
        loadCurrent()
    }

    func stopPlayback() {
        playerStatusCancellable?.cancel()
        playerStatusCancellable = nil
        player?.pause()
        player = nil
        videoPoster = nil
        videoPlaying = false
    }

    func openInDefaultApp() {
        guard let current, let model, !actionBusy else { return }
        actionBusy = true
        actionNotice = "Opening \(current.stub.name)…"
        model.fetchOnlineOnlyForPreview(stub: current.stub) { [weak self] result in
            guard let self else { return }
            self.actionBusy = false
            switch result {
            case .success(let cachedURL):
                self.actionNotice = nil
                NSWorkspace.shared.open(cachedURL)
            case .failure(let error):
                self.actionNotice = nil
                self.errorMessage = error.message
            }
        }
    }

    func makeAvailableOffline() {
        guard let current, let model, !actionBusy else { return }
        actionBusy = true
        actionNotice = "Downloading offline copy to ~/TailDrive…"
        model.hydratePlaceholderForOffline(stub: current.stub) { [weak self] result in
            guard let self else { return }
            self.actionBusy = false
            switch result {
            case .success(let localURL):
                self.actionNotice = "Saved offline copy: \(localURL.lastPathComponent)"
            case .failure(let error):
                self.actionNotice = nil
                self.errorMessage = error.message
            }
        }
    }

    func revealInFinder() {
        guard let current else { return }
        NSWorkspace.shared.activateFileViewerSelecting([current.stubURL])
    }

    func loadCurrent() {
        stopPlayback()
        loadGeneration += 1
        let gen = loadGeneration
        image = nil
        previewImageIsThumb = false
        pdfDocument = nil
        textContent = nil
        textTruncated = false
        errorMessage = nil
        actionNotice = nil

        guard let current, let model else { return }

        // Opportunistically pre-warm +/- 1 adjacent images/PDFs into PreviewCache for instant navigation.
        prefetchAdjacentSiblings(model: model)

        // For streaming video/audio, attach AVURLAsset directly over Tailscale HTTPS (0 bytes on disk!),
        // with versioned immutable caching, tuned forward buffering, and instant embedded poster frame.
        if current.kind == .video || current.kind == .audio {
            if let streamURL = model.contentStreamURL(
                forPath: current.stub.path,
                version: current.stub.sha256,
                inline: true
            ) {
                if current.kind == .video,
                   let thumbData = FinderDecoration.readThumbnail(at: current.stubURL),
                   let thumbImage = NSImage(data: thumbData) {
                    self.videoPoster = thumbImage
                }
                var options: [String: Any] = [
                    AVURLAssetPreferPreciseDurationAndTimingKey: false,
                ]
                if let token = model.bearerTokenForViewer(), !token.isEmpty {
                    options["AVURLAssetHTTPHeaderFieldsKey"] = ["Authorization": "Bearer \(token)"]
                }
                let asset = AVURLAsset(url: streamURL, options: options)
                let item = AVPlayerItem(asset: asset)
                item.preferredForwardBufferDuration = 2.5
                item.canUseNetworkResourcesForLiveStreamingWhilePaused = true
                let avPlayer = AVPlayer(playerItem: item)
                self.player = avPlayer
                self.isLoading = false
                self.playerStatusCancellable = avPlayer
                    .publisher(for: \.timeControlStatus)
                    .receive(on: RunLoop.main)
                    .sink { [weak self] status in
                        if status == .playing {
                            self?.videoPlaying = true
                        }
                    }
                avPlayer.play()
                return
            }
        }

        // For text/code files, fetch ONLY the first 256 KB via HTTP Range instead of downloading huge files.
        if current.kind == .text {
            isLoading = true
            model.fetchOnlineOnlyTextRange(stub: current.stub, maxBytes: 256 * 1024) { [weak self] result in
                guard let self, self.loadGeneration == gen else { return }
                self.isLoading = false
                switch result {
                case .success(let payload):
                    self.textContent = payload.text
                    self.textTruncated = payload.truncated
                case .failure(let error):
                    self.errorMessage = error.message
                }
            }
            return
        }

        // For images, display embedded thumbnail immediately while full resolution loads.
        if current.kind == .image,
           let thumbData = FinderDecoration.readThumbnail(at: current.stubURL),
           let thumbImage = NSImage(data: thumbData) {
            self.image = thumbImage
            self.previewImageIsThumb = true
        }

        isLoading = true
        model.fetchOnlineOnlyForPreview(stub: current.stub) { [weak self] result in
            guard let self, self.loadGeneration == gen else { return }
            switch result {
            case .failure(let error):
                self.isLoading = false
                self.errorMessage = error.message
            case .success(let cachedURL):
                switch current.kind {
                case .image:
                    // Decode large images off MainActor so viewer navigation never stutters.
                    DispatchQueue.global(qos: .userInitiated).async {
                        let decoded = NSImage(contentsOf: cachedURL)
                        DispatchQueue.main.async { [weak self] in
                            guard let self, self.loadGeneration == gen else { return }
                            self.isLoading = false
                            if let full = decoded {
                                self.image = full
                                self.previewImageIsThumb = false
                            } else {
                                self.errorMessage = "Could not decode image \(current.stub.name)."
                            }
                        }
                    }
                case .pdf:
                    self.isLoading = false
                    if let doc = PDFDocument(url: cachedURL) {
                        self.pdfDocument = doc
                    } else {
                        self.errorMessage = "Could not open PDF \(current.stub.name)."
                    }
                case .text:
                    self.isLoading = false
                    let maxBytes = 256 * 1024
                    if let handle = try? FileHandle(forReadingFrom: cachedURL) {
                        let data = (try? handle.read(upToCount: maxBytes)) ?? Data()
                        try? handle.close()
                        self.textContent = String(decoding: data, as: UTF8.self)
                        self.textTruncated = Int64(current.stub.sizeBytes) > Int64(maxBytes)
                    } else {
                        self.errorMessage = "Could not read text file."
                    }
                case .video, .audio:
                    self.isLoading = false
                    let avPlayer = AVPlayer(url: cachedURL)
                    self.player = avPlayer
                    avPlayer.play()
                case .external:
                    self.isLoading = false
                    NSWorkspace.shared.open(cachedURL)
                }
            }
        }
    }

    private func prefetchAdjacentSiblings(model: SyncModel) {
        for offset in [1, -1] {
            let idx = currentIndex + offset
            guard entries.indices.contains(idx) else { continue }
            let sibling = entries[idx]
            if sibling.kind == .image || sibling.kind == .pdf {
                model.prefetchOnlineOnlyForPreview(stub: sibling.stub)
            }
        }
    }
}

@MainActor
final class OnlineOnlyViewerController: NSObject, NSWindowDelegate {
    static let shared = OnlineOnlyViewerController()

    private let state = OnlineOnlyViewerState()
    private var window: NSWindow?
    private var keyMonitor: Any?

    func openPlaceholders(_ urls: [URL], model: SyncModel) {
        guard let firstURL = urls.first,
              let firstStub = PlaceholderStub.read(from: firstURL) else {
            return
        }
        let firstEntry = ViewerEntry(id: firstStub.path, stubURL: firstURL, stub: firstStub)

        // Unsupported inline formats (e.g. .docx, .zip) download directly to bounded preview cache
        // and open in their native macOS app without replacing the `.taildrive` placeholder.
        if firstEntry.kind == .external {
            model.openPlaceholderInPreviewCache(stub: firstStub)
            return
        }

        let siblings = collectSiblingPlaceholders(around: firstURL)
        state.open(entry: firstEntry, siblings: siblings, model: model)
        showWindow(title: firstStub.name)
    }

    private func collectSiblingPlaceholders(around fileURL: URL) -> [ViewerEntry] {
        let dir = fileURL.deletingLastPathComponent()
        guard let children = try? FileManager.default.contentsOfDirectory(
            at: dir,
            includingPropertiesForKeys: nil,
            options: [.skipsHiddenFiles]
        ) else {
            return []
        }
        let entries = children
            .filter { $0.pathExtension.lowercased() == PlaceholderStub.fileExtension }
            .compactMap { url -> ViewerEntry? in
                guard let stub = PlaceholderStub.read(from: url) else { return nil }
                let entry = ViewerEntry(id: stub.path, stubURL: url, stub: stub)
                return entry.kind == .external ? nil : entry
            }
            .sorted { $0.stub.name.localizedStandardCompare($1.stub.name) == .orderedAscending }
        return entries
    }

    private func showWindow(title: String) {
        if window == nil {
            let content = OnlineOnlyViewerContent(state: state)
            let hosting = NSHostingController(rootView: content)
            let win = NSWindow(
                contentRect: NSRect(x: 0, y: 0, width: 960, height: 680),
                styleMask: [.titled, .closable, .miniaturizable, .resizable],
                backing: .buffered,
                defer: false
            )
            win.minSize = NSSize(width: 560, height: 420)
            win.center()
            win.isReleasedWhenClosed = false
            win.contentViewController = hosting
            win.delegate = self
            window = win
        }

        if keyMonitor == nil {
            keyMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
                guard let self, let win = self.window, win.isKeyWindow else { return event }
                switch event.keyCode {
                case 123: // Left arrow
                    self.state.goPrevious()
                    self.window?.title = self.state.current?.stub.name ?? "TailDrive Viewer"
                    return nil
                case 124: // Right arrow
                    self.state.goNext()
                    self.window?.title = self.state.current?.stub.name ?? "TailDrive Viewer"
                    return nil
                case 53: // Escape
                    win.close()
                    return nil
                default:
                    return event
                }
            }
        }

        window?.title = title
        NSApp.activate(ignoringOtherApps: true)
        window?.makeKeyAndOrderFront(nil)
    }

    func windowWillClose(_ notification: Notification) {
        state.stopPlayback()
        if let monitor = keyMonitor {
            NSEvent.removeMonitor(monitor)
            keyMonitor = nil
        }
    }
}

private struct OnlineOnlyViewerContent: View {
    @ObservedObject var state: OnlineOnlyViewerState

    var body: some View {
        VStack(spacing: 0) {
            toolbar
            Divider()
            viewerBody
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(Color(nsColor: .windowBackgroundColor))
        }
    }

    private var toolbar: some View {
        HStack(spacing: 10) {
            if let current = state.current {
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 6) {
                        Text(current.stub.name)
                            .font(.headline)
                            .lineLimit(1)
                            .truncationMode(.middle)
                        Label("Online-only", systemImage: "icloud.and.arrow.down")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(Color(red: 0.01, green: 0.41, blue: 0.63))
                            .padding(.horizontal, 7)
                            .padding(.vertical, 2)
                            .background(Color(red: 0.01, green: 0.41, blue: 0.63).opacity(0.12))
                            .clipShape(Capsule())
                    }
                    HStack(spacing: 8) {
                        Text(ByteCountFormatter.string(fromByteCount: Int64(current.stub.sizeBytes), countStyle: .file))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        if state.entries.count > 1 {
                            Text("·  \(state.currentIndex + 1) of \(state.entries.count)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        if let notice = state.actionNotice {
                            Text("·  \(notice)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }

            Spacer()

            if state.entries.count > 1 {
                HStack(spacing: 4) {
                    Button(action: { state.goPrevious() }) {
                        Image(systemName: "chevron.left")
                    }
                    .disabled(!state.canGoPrevious)
                    .help("Previous file (Left Arrow)")

                    Button(action: { state.goNext() }) {
                        Image(systemName: "chevron.right")
                    }
                    .disabled(!state.canGoNext)
                    .help("Next file (Right Arrow)")
                }
            }

            Button("Open in App") { state.openInDefaultApp() }
                .disabled(state.actionBusy)
                .help("Open cached read-only copy in default macOS app")

            Button("Keep Offline") { state.makeAvailableOffline() }
                .disabled(state.actionBusy)
                .help("Download a permanent offline copy into ~/TailDrive")

            Button(action: { state.revealInFinder() }) {
                Image(systemName: "folder")
            }
            .help("Reveal in Finder")
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
    }

    @ViewBuilder
    private var viewerBody: some View {
        if let error = state.errorMessage {
            VStack(spacing: 10) {
                Image(systemName: "exclamationmark.triangle")
                    .font(.largeTitle)
                    .foregroundStyle(.secondary)
                Text(error)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: 420)
                Button("Retry") { state.loadCurrent() }
            }
            .padding()
        } else if let player = state.player {
            ZStack {
                AVPlayerRepresentable(player: player)
                if !state.videoPlaying, let poster = state.videoPoster {
                    Image(nsImage: poster)
                        .resizable()
                        .scaledToFit()
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .allowsHitTesting(false)
                }
            }
        } else if let image = state.image {
            ZStack(alignment: .bottomTrailing) {
                Image(nsImage: image)
                    .resizable()
                    .scaledToFit()
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .padding(16)
                if state.isLoading && state.previewImageIsThumb {
                    HStack(spacing: 6) {
                        ProgressView().controlSize(.small)
                        Text("Loading full resolution…").font(.caption)
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(.regularMaterial)
                    .clipShape(Capsule())
                    .padding(16)
                }
            }
        } else if let pdf = state.pdfDocument {
            PDFKitRepresentable(document: pdf)
        } else if let text = state.textContent {
            VStack(spacing: 0) {
                ScrollView {
                    Text(text)
                        .font(.system(.body, design: .monospaced))
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(16)
                }
                if state.textTruncated {
                    Divider()
                    HStack {
                        Text("Showing first 256 KB — click Open in App or Keep Offline for the full file.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 6)
                }
            }
        } else if state.isLoading {
            VStack(spacing: 10) {
                ProgressView()
                Text("Streaming from TailDrive…")
                    .font(.callout)
                    .foregroundStyle(.secondary)
            }
        }
    }
}

private struct AVPlayerRepresentable: NSViewRepresentable {
    let player: AVPlayer

    func makeNSView(context: Context) -> AVPlayerView {
        let view = AVPlayerView()
        view.controlsStyle = .inline
        view.showsFullScreenToggleButton = true
        view.player = player
        return view
    }

    func updateNSView(_ nsView: AVPlayerView, context: Context) {
        if nsView.player !== player {
            nsView.player = player
        }
    }
}

private struct PDFKitRepresentable: NSViewRepresentable {
    let document: PDFDocument

    func makeNSView(context: Context) -> PDFView {
        let view = PDFView()
        view.autoScales = true
        view.displayMode = .singlePageContinuous
        view.document = document
        return view
    }

    func updateNSView(_ nsView: PDFView, context: Context) {
        if nsView.document !== document {
            nsView.document = document
        }
    }
}
