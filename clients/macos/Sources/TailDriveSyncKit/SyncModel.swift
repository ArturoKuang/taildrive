import Combine
import Foundation
import Network
import TailDriveFFI

public enum ConnectionState: Equatable {
    case setup
    case checking
    case online
    case offline
    case unreachable
    case unauthorized
    case error(String)
}

public struct Transfer: Identifiable {
    public enum Direction: Equatable, Sendable {
        case upload
        case download
    }

    public enum State {
        case active
        case retrying(Int, reason: String)
        /// The file changes while it is read, so it uploads after the changes stop.
        case stillChanging
        case failed(String)
        case cancelled
    }

    public var id: String { path }
    public let path: String
    public let progress: Double?
    public let bytesPerSecond: Double
    public let state: State
    public let direction: Direction

    public init(
        path: String,
        progress: Double?,
        bytesPerSecond: Double,
        state: State,
        direction: Direction = .download
    ) {
        self.path = path
        self.progress = progress
        self.bytesPerSecond = bytesPerSecond
        self.state = state
        self.direction = direction
    }
}

/// Exponential backoff schedule for retryable transfer errors (capped at 5 minutes so transient
/// server/network blips recover automatically instead of permanently blocking a file).
public enum SyncRetryPolicy {
    public static let retryDelays: [TimeInterval] = [1, 2, 4, 15, 60, 300]

    public static func delay(forAttempt attempt: Int) -> TimeInterval {
        let idx = min(max(attempt, 0), retryDelays.count - 1)
        return retryDelays[idx]
    }
}

@MainActor
public final class SyncModel: ObservableObject {
    @Published public private(set) var configuration: DriveConfiguration?
    @Published public private(set) var connection = ConnectionState.setup
    @Published public private(set) var paused = false
    @Published public private(set) var quota: QuotaInfo?
    @Published public private(set) var node = "macmini-ci"
    @Published public private(set) var transfers: [Transfer] = []
    @Published public private(set) var recent: [String] = []
    @Published public private(set) var folders: [FolderSyncSummary] = []
    @Published public private(set) var localTotalBytes: UInt64 = 0
    @Published public private(set) var cloudTotalBytes: UInt64 = 0
    @Published public private(set) var busyFolderPath: String?
    @Published public private(set) var statusNotice: String?
    @Published public private(set) var syncError: String?
    @Published public private(set) var saving = false
    @Published public private(set) var serverVersion: String?
    @Published public private(set) var serverLatestBuild: UInt64?
    @Published public private(set) var onlineOnlyCacheLimit: OnlineOnlyCacheLimit = .gb1

    public var onOpenHydratedFile: ((URL) -> Void)?

    private let store = SettingsStore()
    private let queue = DispatchQueue(label: "com.taildrive.macos.sync", qos: .utility)
    private let hydrationQueue = DispatchQueue(
        label: "com.taildrive.macos.hydration",
        qos: .userInitiated,
        attributes: .concurrent
    )
    private let previewQueue = DispatchQueue(
        label: "com.taildrive.macos.preview",
        qos: .userInitiated,
        attributes: .concurrent
    )
    private let prefetchQueue = DispatchQueue(
        label: "com.taildrive.macos.prefetch",
        qos: .utility,
        attributes: .concurrent
    )
    private let network = NWPathMonitor()
    private var networkAvailable = true
    private var worker: SyncWorker?
    private var watcher: FolderWatcher?
    private var timer: Timer?
    private var scanDate = Date.distantPast
    private var scanning = false
    private var localDirty = true
    private var pendingRescan = false
    private var attempts: [String: Int] = [:]
    private var retryDates: [String: Date] = [:]
    private var cancelledPaths: Set<String> = []

    public init() {
        configuration = store.configuration
        paused = store.paused
        onlineOnlyCacheLimit = store.onlineOnlyCacheLimit
        if let configuration {
            do {
                try start(configuration, token: store.token(for: configuration.server))
            } catch {
                connection = .error(Self.message(for: error))
            }
        }

        network.pathUpdateHandler = { [weak self] path in
            DispatchQueue.main.async { [weak self] in
                self?.networkDidChange(available: path.status == .satisfied)
            }
        }
        network.start(queue: DispatchQueue(label: "com.taildrive.macos.network"))
        let timer = Timer(timeInterval: 1, repeats: true) { [weak self] _ in
            DispatchQueue.main.async { [weak self] in self?.tick() }
        }
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer
    }

    deinit {
        timer?.invalidate()
        network.cancel()
        worker?.control.setRunning(false)
    }

    public var folder: URL { configuration?.folder ?? DriveConfiguration.defaultFolder }

    public func token() throws -> String {
        guard let configuration else { return "" }
        return try store.token(for: configuration.server)
    }

    public func saveSettings(
        serverAddress: String, token: String, folder: URL, completion: @escaping (String?) -> Void
    ) {
        guard !saving else { return }
        do {
            let configuration = DriveConfiguration(
                server: try DriveConfiguration.serverURL(serverAddress), folder: folder
            )
            let token = token.trimmingCharacters(in: .whitespacesAndNewlines)
            saving = true
            worker?.control.setRunning(false)
            // An unfinished upload can only be cleaned up by the client that started it.
            let current = self.configuration?.server == configuration.server
                && (try? store.token(for: configuration.server)) == token ? worker?.client : nil
            queue.async { [weak self] in
                let result = Result {
                    let client = try current ?? Self.makeClient(configuration, token: token)
                    let health = try client.health()
                    let worker = try SyncWorker(
                        configuration: configuration,
                        client: client,
                        autoEvictMaxBytes: SettingsStore().onlineOnlyCacheLimit.rawValue
                    )
                    try SettingsStore().save(configuration, token: token)
                    return (worker, health)
                }
                DispatchQueue.main.async { [weak self] in
                    guard let self else { return }
                    saving = false
                    switch result {
                    case .success(let (worker, health)):
                        install(worker, configuration: configuration)
                        receive(.health(health), from: worker)
                        completion(nil)
                        tick()
                    case .failure(let error):
                        self.worker?.control.setRunning(!paused)
                        completion(Self.message(for: error))
                        syncNow()
                    }
                }
            }
        } catch {
            completion(Self.message(for: error))
        }
    }

    public func setPaused(_ enabled: Bool) {
        paused = enabled
        store.paused = enabled
        worker?.control.setRunning(!enabled)
        if enabled {
            transfers.removeAll {
                if case .active = $0.state { return true }
                return false
            }
        }
        syncNow()
    }

    public func syncNow() {
        unblockFailedTransfers()
        localDirty = true
        pendingRescan = true
        scanDate = .distantPast
        tick()
    }

    public func retry(_ path: String) {
        cancelledPaths.remove(path)
        attempts.removeValue(forKey: path)
        retryDates.removeValue(forKey: path)
        worker?.control.unblock(path)
        removeTransfer(path)
        syncNow()
    }

    public func cancel(_ path: String) {
        cancelledPaths.insert(path)
        worker?.control.block(path)
        attempts.removeValue(forKey: path)
        retryDates.removeValue(forKey: path)
        let dir = transfers.first(where: { $0.path == path })?.direction ?? .download
        updateTransfer(Transfer(path: path, progress: nil, bytesPerSecond: 0, state: .cancelled, direction: dir))
    }

    private func unblockFailedTransfers() {
        guard let worker else { return }
        for transfer in transfers {
            guard !cancelledPaths.contains(transfer.path) else { continue }
            switch transfer.state {
            case .failed, .retrying, .stillChanging:
                attempts.removeValue(forKey: transfer.path)
                retryDates.removeValue(forKey: transfer.path)
                worker.control.unblock(transfer.path)
            case .active, .cancelled:
                break
            }
        }
        transfers.removeAll { transfer in
            guard !cancelledPaths.contains(transfer.path) else { return false }
            if case .failed = transfer.state { return true }
            return false
        }
    }

    public func revealURL(for path: String) -> URL {
        worker?.localRevealURL(for: path) ?? folder.appendingPathComponent(path)
    }

    public func dismissNotice() {
        statusNotice = nil
    }

    public func setFolderSyncMode(path: String, mode: SyncMode) {
        guard let worker, busyFolderPath == nil else { return }
        busyFolderPath = path
        statusNotice = nil
        syncError = nil
        queue.async { [weak self] in
            let result = Result { try worker.setSyncMode(path: path, mode: mode) }
            DispatchQueue.main.async { [weak self] in
                guard let self, self.worker === worker else { return }
                self.busyFolderPath = nil
                switch result {
                case .success(let response):
                    let name = response.item.name
                    self.statusNotice = mode == .onlineOnly
                        ? "\(name) set to Online-only — local copies are being replaced with placeholders."
                        : "\(name) set to Available offline — downloading full copies."
                    self.syncNow()
                case .failure(let error):
                    self.record(error)
                }
            }
        }
    }

    public func setOnlineOnlyCacheLimit(_ limit: OnlineOnlyCacheLimit) {
        onlineOnlyCacheLimit = limit
        store.onlineOnlyCacheLimit = limit
        worker?.setAutoEvictMaxBytes(limit.rawValue)
        if limit != .manual {
            syncNow()
        }
    }

    public func freeAllTemporaryCopies() {
        freeLocalCopies(under: "")
    }

    public func freeLocalCopies(under path: String) {
        guard let worker, busyFolderPath == nil else { return }
        busyFolderPath = path.isEmpty ? "__all__" : path
        statusNotice = nil
        syncError = nil
        queue.async { [weak self] in
            let result = Result { try worker.freeLocalCopies(under: path) }
            DispatchQueue.main.async { [weak self] in
                guard let self, self.worker === worker else { return }
                self.busyFolderPath = nil
                switch result {
                case .success:
                    self.statusNotice = path.isEmpty
                        ? "Freeing temporary local copies in online-only folders."
                        : "Replacing local copies in \(path) with online-only placeholders."
                    self.syncNow()
                case .failure(let error):
                    self.record(error)
                }
            }
        }
    }

    public func setSyncModeForLocalURLs(_ urls: [URL], mode: SyncMode) {
        guard let worker else {
            syncError = "Configure your TailDrive server in Preferences first."
            return
        }
        let drivePaths = Array(Set(urls.compactMap { worker.drivePath(forLocalURL: $0) })).sorted()
        guard !drivePaths.isEmpty else {
            syncError = "Select files or folders inside \(folder.path(percentEncoded: false))."
            return
        }
        busyFolderPath = drivePaths.first
        statusNotice = nil
        syncError = nil
        queue.async { [weak self] in
            var updatedCount = 0
            var lastError: Error?
            for path in drivePaths {
                do {
                    _ = try worker.setSyncMode(path: path, mode: mode)
                    updatedCount += 1
                } catch {
                    lastError = error
                }
            }
            DispatchQueue.main.async { [weak self] in
                guard let self, self.worker === worker else { return }
                self.busyFolderPath = nil
                if let lastError {
                    self.record(lastError)
                }
                if updatedCount > 0 {
                    let label = updatedCount == 1 ? (drivePaths.first ?? "Item") : "\(updatedCount) items"
                    self.statusNotice = mode == .onlineOnly
                        ? "\(label) set to Online-only — local copies are being replaced with 0 B placeholders."
                        : "\(label) set to Available offline — downloading full copies."
                    self.syncNow()
                }
            }
        }
    }

    public func openPlaceholderFiles(_ urls: [URL]) {
        guard worker != nil else {
            syncError = "Configure your TailDrive server in Preferences before opening online-only files."
            return
        }
        let stubs = urls.compactMap { url -> (URL, PlaceholderStub)? in
            guard let stub = PlaceholderStub.read(from: url) else { return nil }
            return (url, stub)
        }
        guard !stubs.isEmpty else { return }
        for (_, stub) in stubs {
            openPlaceholderInPreviewCache(stub: stub)
        }
    }

    public func openPlaceholderInPreviewCache(stub: PlaceholderStub) {
        statusNotice = "Opening \(stub.name)…"
        syncError = nil
        fetchOnlineOnlyForPreview(stub: stub) { [weak self] result in
            guard let self else { return }
            self.statusNotice = nil
            switch result {
            case .success(let cachedURL):
                self.onOpenHydratedFile?(cachedURL)
            case .failure(let error):
                self.syncError = error.message
            }
        }
    }

    public func fetchOnlineOnlyForPreview(
        stub: PlaceholderStub,
        completion: @escaping @MainActor (Result<URL, PreviewError>) -> Void
    ) {
        guard let worker else {
            completion(.failure(PreviewError("Configure your TailDrive server in Preferences first.")))
            return
        }
        // Fast concurrent preview queue: never stalls behind background sync or thumbnail batching.
        previewQueue.async { [weak self] in
            let deliver: (SyncUpdate) -> Void = { [weak self] update in
                DispatchQueue.main.async { [weak self] in self?.receive(update, from: worker) }
            }
            let result = Result { try worker.fetchPreviewFile(stub: stub, deliver: deliver) }
            DispatchQueue.main.async { [weak self] in
                guard let self, self.worker === worker else { return }
                switch result {
                case .success(let cachedURL):
                    completion(.success(cachedURL))
                case .failure(let error):
                    if let ffi = error as? FfiError, case .Transport = ffi {
                        let size = ByteCountFormatter.string(fromByteCount: Int64(stub.sizeBytes), countStyle: .file)
                        self.connection = self.networkAvailable ? .unreachable : .offline
                        completion(.failure(PreviewError("\(stub.name) is online-only (\(size)). Connect to Tailscale to view it.")))
                    } else {
                        completion(.failure(PreviewError("Could not load \(stub.name): \(Self.message(for: error))")))
                    }
                }
            }
        }
    }

    /// Dropbox-style double-click open: downloads the online-only file in place inside
    /// `~/TailDrive`, verifies SHA-256, replaces the `.taildrive` stub atomically, and
    /// delivers the real local file URL to open in its native macOS app.
    public func hydrateAndOpenPlaceholder(
        stub: PlaceholderStub,
        onProgress: @escaping @MainActor (Double?, Double) -> Void,
        completion: @escaping @MainActor (Result<URL, PreviewError>) -> Void
    ) {
        guard let worker else {
            completion(.failure(PreviewError("Configure your TailDrive server in Preferences first.")))
            return
        }
        worker.control.unblock(stub.path)
        // Dedicated concurrent hydration queue so double-clicked placeholders download in parallel
        // without blocking behind background sync or behind each other.
        hydrationQueue.async { [weak self] in
            let deliver: (SyncUpdate) -> Void = { [weak self] update in
                DispatchQueue.main.async { [weak self] in
                    self?.receive(update, from: worker)
                    if case .transfer(let transfer) = update, transfer.path == stub.path {
                        onProgress(transfer.progress, transfer.bytesPerSecond)
                    }
                }
            }
            let result = Result { try worker.hydrate(path: stub.path, deliver: deliver) }
            DispatchQueue.main.async { [weak self] in
                guard let self, self.worker === worker else { return }
                switch result {
                case .success(let localURL):
                    self.syncNow()
                    completion(.success(localURL))
                case .failure(let error as PreviewError):
                    // The HUD already shows the name. Keep the advice visible even for long names.
                    completion(.failure(error))
                case .failure(let error):
                    if let ffi = error as? FfiError, case .Cancelled = ffi {
                        completion(.failure(PreviewError("Download cancelled.")))
                    } else if let ffi = error as? FfiError, case .Transport = ffi {
                        let size = ByteCountFormatter.string(fromByteCount: Int64(stub.sizeBytes), countStyle: .file)
                        self.connection = self.networkAvailable ? .unreachable : .offline
                        completion(.failure(PreviewError("\(stub.name) is online-only (\(size)). Connect to Tailscale to open it.")))
                    } else {
                        completion(.failure(PreviewError("Could not download \(stub.name): \(Self.message(for: error))")))
                    }
                }
            }
        }
    }

    public func cancelHydration(forPath path: String) {
        worker?.control.block(path)
    }

    public func createShareLinkForLocalURL(
        _ url: URL,
        completion: @escaping @MainActor (Result<URL, PreviewError>) -> Void
    ) {
        guard let worker else {
            completion(.failure(PreviewError("Configure your TailDrive server in Preferences first.")))
            return
        }
        guard let drivePath = worker.drivePath(forLocalURL: url) else {
            completion(.failure(PreviewError("Item is outside your TailDrive folder.")))
            return
        }
        queue.async { [weak self] in
            let result = Result { try worker.createShareLink(forDrivePath: drivePath) }
            DispatchQueue.main.async { [weak self] in
                guard let self, self.worker === worker else { return }
                switch result {
                case .success(let shareURL):
                    self.statusNotice = "Copied share link for \(url.lastPathComponent.replacingOccurrences(of: PlaceholderStub.suffix, with: ""))."
                    completion(.success(shareURL))
                case .failure(let error):
                    self.record(error)
                    completion(.failure(PreviewError(Self.message(for: error))))
                }
            }
        }
    }

    public func webURLForLocalURL(_ url: URL) -> URL? {
        configuration?.server
    }

    /// Opportunistically pre-warms an adjacent sibling file into PreviewCache without blocking UI.
    public func prefetchOnlineOnlyForPreview(stub: PlaceholderStub) {
        guard let worker, stub.sizeBytes > 0, stub.sizeBytes <= 32 * 1024 * 1024 else { return }
        prefetchQueue.async {
            _ = try? worker.fetchPreviewFile(stub: stub, deliver: { _ in })
        }
    }

    /// Streams only the first `maxBytes` via HTTP Range for instant text/code previews on huge files.
    public func fetchOnlineOnlyTextRange(
        stub: PlaceholderStub,
        maxBytes: Int = 256 * 1024,
        completion: @escaping @MainActor (Result<(text: String, truncated: Bool), PreviewError>) -> Void
    ) {
        guard let url = contentStreamURL(forPath: stub.path, version: stub.sha256, inline: false) else {
            completion(.failure(PreviewError("Configure your TailDrive server in Preferences first.")))
            return
        }
        var request = URLRequest(url: url)
        request.cachePolicy = .returnCacheDataElseLoad
        if stub.sizeBytes > UInt64(maxBytes) {
            request.setValue("bytes=0-\(maxBytes - 1)", forHTTPHeaderField: "Range")
        }
        if let token = bearerTokenForViewer(), !token.isEmpty {
            request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        }
        URLSession.shared.dataTask(with: request) { data, response, error in
            DispatchQueue.main.async {
                if let error {
                    completion(.failure(PreviewError("Could not stream \(stub.name): \(error.localizedDescription)")))
                    return
                }
                guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode),
                      let data else {
                    let code = (response as? HTTPURLResponse)?.statusCode ?? 0
                    completion(.failure(PreviewError("Could not load \(stub.name) (HTTP \(code)).")))
                    return
                }
                let sliced = data.prefix(maxBytes)
                let text = String(decoding: sliced, as: UTF8.self)
                let truncated = Int64(stub.sizeBytes) > Int64(maxBytes)
                completion(.success((text, truncated)))
            }
        }.resume()
    }

    public func hydratePlaceholderForOffline(
        stub: PlaceholderStub,
        completion: @escaping @MainActor (Result<URL, PreviewError>) -> Void
    ) {
        guard let worker else {
            completion(.failure(PreviewError("Configure your TailDrive server in Preferences first.")))
            return
        }
        hydrationQueue.async { [weak self] in
            let deliver: (SyncUpdate) -> Void = { [weak self] update in
                DispatchQueue.main.async { [weak self] in self?.receive(update, from: worker) }
            }
            let result = Result { try worker.hydrate(path: stub.path, deliver: deliver) }
            DispatchQueue.main.async { [weak self] in
                guard let self, self.worker === worker else { return }
                switch result {
                case .success(let localURL):
                    self.syncNow()
                    completion(.success(localURL))
                case .failure(let error):
                    completion(.failure(PreviewError("Could not download \(stub.name): \(Self.message(for: error))")))
                }
            }
        }
    }

    public func contentStreamURL(
        forPath path: String,
        version: String? = nil,
        inline: Bool = false
    ) -> URL? {
        guard let base = configuration?.server else { return nil }
        var components = URLComponents(url: base, resolvingAgainstBaseURL: false)
        components?.path = "/v1/files/content"
        var items = [URLQueryItem(name: "path", value: path)]
        if let version, !version.isEmpty {
            items.append(URLQueryItem(name: "v", value: version))
        }
        if inline {
            items.append(URLQueryItem(name: "disposition", value: "inline"))
        }
        components?.setFormQuery(items)
        return components?.url
    }

    public func bearerTokenForViewer() -> String? {
        guard let server = configuration?.server,
              let token = try? store.token(for: server),
              !token.isEmpty else {
            return nil
        }
        return token
    }

    public func prepareForShutdown() {
        timer?.invalidate()
        timer = nil
        network.cancel()
        watcher = nil
        worker?.control.setRunning(false)
    }

    /// Stops syncing, and calls `completion` once the results of running uploads are saved. The
    /// native call needs up to 5 seconds for that. The updater waits 15 seconds for the app to exit.
    public func finishForShutdown(timeout: TimeInterval = 8, completion: @escaping @MainActor () -> Void) {
        prepareForShutdown()
        guard let worker else { return completion() }
        DispatchQueue.global(qos: .userInitiated).async {
            worker.finishUploads(timeout: timeout)
            DispatchQueue.main.async { completion() }
        }
    }

    private func start(_ configuration: DriveConfiguration, token: String) throws {
        let client = try Self.makeClient(configuration, token: token)
        install(
            try SyncWorker(
                configuration: configuration,
                client: client,
                autoEvictMaxBytes: onlineOnlyCacheLimit.rawValue
            ),
            configuration: configuration
        )
    }

    nonisolated private static func makeClient(
        _ configuration: DriveConfiguration, token: String
    ) throws -> TailDriveFfiClient {
        try TailDriveFfiClient(baseUrl: configuration.server.absoluteString, bearerToken: token.isEmpty ? nil : token)
    }

    func install(_ next: SyncWorker, configuration: DriveConfiguration) {
        worker?.control.setRunning(false)
        worker = next
        next.control.setRunning(!paused)
        self.configuration = configuration
        // Debug builds must not redirect the installed app's Finder extension.
        if Bundle.main.bundleIdentifier == "com.taildrive.macos" {
            FinderBridge.publish(folder: configuration.folder)
        }
        syncError = nil
        statusNotice = nil
        quota = nil
        transfers = []
        recent = []
        folders = []
        localTotalBytes = 0
        cloudTotalBytes = 0
        busyFolderPath = nil
        attempts = [:]
        retryDates = [:]
        cancelledPaths = []
        connection = .checking
        localDirty = true
        pendingRescan = false
        scanDate = .distantPast
        watcher = FolderWatcher(folder: configuration.folder) { [weak self] in
            Task { @MainActor in
                guard let self else { return }
                self.localDirty = true
                self.pendingRescan = true
                guard !self.paused else { return }
                if !self.scanning {
                    self.scanDate = min(self.scanDate, Date(timeIntervalSinceNow: 0.5))
                }
            }
        }
    }

    private func tick() {
        guard !saving, !scanning, let worker, Date() >= scanDate else { return }
        let now = Date()
        for (path, _) in retryDates.filter({ $0.value <= now }) {
            worker.control.unblock(path)
            retryDates.removeValue(forKey: path)
            localDirty = true
        }
        let checkOnly = paused
        let assumeLocalClean = !checkOnly && !localDirty && watcher != nil
        if !checkOnly {
            localDirty = false
            pendingRescan = false
        }
        scanning = true
        queue.async { [weak self] in
            let deliver: (SyncUpdate) -> Void = { [weak self] update in
                DispatchQueue.main.async { [weak self] in self?.receive(update, from: worker) }
            }
            let run = Result {
                if checkOnly {
                    try worker.checkHealth(deliver: deliver)
                } else {
                    try worker.sync(assumeLocalClean: assumeLocalClean, deliver: deliver)
                }
            }
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                scanning = false
                if self.worker === worker {
                    switch run {
                    case .success:
                        if syncError != nil { syncError = nil }
                    case .failure(let error):
                        localDirty = true
                        record(error)
                    }
                    let nextRetry = retryDates.values.min() ?? .distantFuture
                    let idleInterval: TimeInterval = (checkOnly || worker.supportsRemoteChangeSeq) ? 15 : 30
                    if pendingRescan || localDirty {
                        scanDate = min(nextRetry, Date(timeIntervalSinceNow: 1.0))
                    } else {
                        scanDate = min(nextRetry, Date(timeIntervalSinceNow: idleInterval))
                    }
                }
            }
        }
    }

    func receive(_ update: SyncUpdate, from sender: SyncWorker) {
        guard sender === worker else { return }
        switch update {
        case .health(let health):
            let recovered = connection != .online && connection != .setup
            if connection != .online { connection = .online }
            if node != health.node { node = health.node }
            if quota != health.quota { quota = health.quota }
            if serverVersion != health.serverVersion { serverVersion = health.serverVersion }
            if serverLatestBuild != health.latestBuildNumber { serverLatestBuild = health.latestBuildNumber }
            if recovered {
                localDirty = true
                unblockFailedTransfers()
            }
        case .quota(let value):
            if quota != value { quota = value }
        case .recent(let paths):
            if recent != paths { recent = paths }
        case .folders(let summaries, let localBytes, let cloudBytes):
            if folders != summaries { folders = summaries }
            if localTotalBytes != localBytes { localTotalBytes = localBytes }
            if cloudTotalBytes != cloudBytes { cloudTotalBytes = cloudBytes }
        case .transfer(let transfer):
            if sender.control.permitsHydration(transfer.path) { updateTransfer(transfer) }
        case .finished(let path):
            cancelledPaths.remove(path)
            sender.control.unblock(path)
            attempts.removeValue(forKey: path)
            retryDates.removeValue(forKey: path)
            removeTransfer(path)
        case .reconcileFinished(let planned):
            let tracked = Set(transfers.map(\.path))
                .union(attempts.keys)
                .union(retryDates.keys)
                .union(cancelledPaths)
            guard !tracked.isEmpty else { return }
            let settled = tracked.subtracting(planned)
            guard !settled.isEmpty else { return }
            for path in settled {
                cancelledPaths.remove(path)
                sender.control.unblock(path)
                attempts.removeValue(forKey: path)
                retryDates.removeValue(forKey: path)
            }
            if transfers.contains(where: { settled.contains($0.path) }) {
                transfers.removeAll { settled.contains($0.path) }
            }
        case .blocked(let path, let error, let direction):
            guard sender.control.permits(path) else {
                // Already blocked. Only the reason may have changed.
                guard !cancelledPaths.contains(path), !Self.isRetryable(error),
                      let transfer = transfers.first(where: { $0.path == path }) else { return }
                let message = Self.message(for: error)
                if case .failed(message) = transfer.state { return }
                attempts.removeValue(forKey: path)
                retryDates.removeValue(forKey: path)
                updateTransfer(Transfer(
                    path: path, progress: nil, bytesPerSecond: 0, state: .failed(message), direction: direction
                ))
                return
            }
            let attempts = self.attempts[path, default: 0]
            let state: Transfer.State
            if Self.isRetryable(error) {
                let delay = SyncRetryPolicy.delay(forAttempt: attempts)
                let retryDate = Date(timeIntervalSinceNow: delay)
                retryDates[path] = retryDate
                scanDate = min(scanDate, retryDate)
                self.attempts[path] = attempts + 1
                if case .Http(_, "ERR_SOURCE_CHANGED", _, _)? = error as? FfiError {
                    state = .stillChanging
                } else {
                    state = .retrying(attempts + 1, reason: Self.message(for: error))
                }
            } else {
                state = .failed(Self.message(for: error))
            }
            sender.control.block(path)
            updateTransfer(Transfer(path: path, progress: nil, bytesPerSecond: 0, state: state, direction: direction))
        case .notice(let message):
            statusNotice = message
        case .rescan:
            pendingRescan = true
            if !scanning {
                scanDate = min(scanDate, Date(timeIntervalSinceNow: 1.0))
            }
        }
    }

    private func networkDidChange(available: Bool) {
        let restored = available && !networkAvailable
        networkAvailable = available
        if restored { syncNow() }
    }

    private func record(_ error: Error) {
        if let ffi = error as? FfiError {
            switch ffi {
            case .Cancelled: return
            case .Http(401, _, _, _), .Http(403, _, _, _):
                connection = .unauthorized
                return
            case .Transport:
                connection = networkAvailable ? .unreachable : .offline
                return
            default: break
            }
        }
        if connection == .checking {
            connection = .error(Self.message(for: error))
        } else {
            syncError = Self.message(for: error)
        }
    }

    private func removeTransfer(_ path: String) {
        guard transfers.contains(where: { $0.path == path }) else { return }
        transfers.removeAll { $0.path == path }
    }

    private func updateTransfer(_ transfer: Transfer) {
        if let index = transfers.firstIndex(where: { $0.path == transfer.path }) {
            transfers[index] = transfer
        } else {
            transfers.insert(transfer, at: 0)
        }
    }

    private static func isRetryable(_ error: Error) -> Bool {
        switch error as? FfiError {
        case .Transport(_, let retryable), .Http(_, _, _, let retryable):
            return retryable
        default:
            return false
        }
    }

    private static func message(for error: Error) -> String {
        switch error as? FfiError {
        case .Http(401, _, _, _), .Http(403, _, _, _):
            return "TailDrive could not authenticate. Check the API token or Tailscale identity."
        case .Http(_, "ERR_CHECKSUM_MISMATCH", _, _), .Integrity:
            return "Integrity mismatch. Retry to verify the file again."
        case .Http(_, "ERR_QUOTA_EXCEEDED", _, _), .Http(_, "ERR_DISK_FLOOR", _, _):
            return "Storage limit reached."
        case .Http(_, _, let message, _), .Transport(let message, _), .Io(let message),
             .InvalidPath(let message), .Configuration(let message):
            return message
        default:
            return error.localizedDescription
        }
    }
}
