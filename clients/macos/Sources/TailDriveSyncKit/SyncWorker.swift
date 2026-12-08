import Foundation
import CryptoKit
import TailDriveFFI

public struct FolderSyncSummary: Identifiable, Equatable, Sendable {
    public var id: String { path }
    public let path: String
    public let name: String
    public let syncMode: SyncMode
    public let remoteFileCount: Int
    public let remoteBytes: UInt64
    public let localBytes: UInt64
    public let hydratedFileCount: Int
    public let placeholderCount: Int

    public init(
        path: String,
        name: String,
        syncMode: SyncMode,
        remoteFileCount: Int,
        remoteBytes: UInt64,
        localBytes: UInt64,
        hydratedFileCount: Int,
        placeholderCount: Int
    ) {
        self.path = path
        self.name = name
        self.syncMode = syncMode
        self.remoteFileCount = remoteFileCount
        self.remoteBytes = remoteBytes
        self.localBytes = localBytes
        self.hydratedFileCount = hydratedFileCount
        self.placeholderCount = placeholderCount
    }
}

struct Checkpoint: Codable {
    struct Version: Codable {
        let sha256: String
        let etag: String?
        let version: UInt64
    }

    enum CodingKeys: String, CodingKey {
        case files, folders, recent, hydratedPaths, hydratedAt
    }

    var files: [String: Version] = [:]
    var folders: Set<String> = []
    var recent: [String] = []
    var hydratedPaths: Set<String> = []
    var hydratedAt: [String: Date] = [:]

    init(
        files: [String: Version] = [:],
        folders: Set<String> = [],
        recent: [String] = [],
        hydratedPaths: Set<String> = [],
        hydratedAt: [String: Date] = [:]
    ) {
        self.files = files
        self.folders = folders
        self.recent = recent
        self.hydratedPaths = hydratedPaths
        self.hydratedAt = hydratedAt
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        files = try container.decodeIfPresent([String: Version].self, forKey: .files) ?? [:]
        recent = try container.decodeIfPresent([String].self, forKey: .recent) ?? []
        hydratedPaths = try container.decodeIfPresent(Set<String>.self, forKey: .hydratedPaths) ?? []
        hydratedAt = try container.decodeIfPresent([String: Date].self, forKey: .hydratedAt) ?? [:]
        if let decodedFolders = try container.decodeIfPresent(Set<String>.self, forKey: .folders) {
            folders = decodedFolders
        } else {
            // Legacy checkpoint upgrade: infer synced parent folders from synced files
            // without marking any previously untracked folder as deleted.
            var inferred: Set<String> = []
            for path in files.keys {
                var current = path
                while let slash = current.lastIndex(of: "/") {
                    current = String(current[..<slash])
                    if !current.isEmpty { inferred.insert(current) }
                }
            }
            folders = inferred
        }
    }

    mutating func record(_ item: FileItem) {
        if item.kind == .folder {
            folders.insert(item.path)
            files.removeValue(forKey: item.path)
        } else if let hash = item.sha256 {
            files[item.path] = Version(sha256: hash, etag: item.etag, version: item.version)
            folders.remove(item.path)
        }
    }

    mutating func remove(_ path: String) {
        files.removeValue(forKey: path)
        folders.remove(path)
        recent.removeAll { $0 == path }
        hydratedPaths.remove(path)
        hydratedAt.removeValue(forKey: path)
    }

    mutating func clearHydrated(under prefix: String) {
        if prefix.isEmpty {
            hydratedPaths.removeAll()
            hydratedAt.removeAll()
            return
        }
        let descendantPrefix = prefix + "/"
        hydratedPaths = hydratedPaths.filter { $0 != prefix && !$0.hasPrefix(descendantPrefix) }
        hydratedAt = hydratedAt.filter { $0.key != prefix && !$0.key.hasPrefix(descendantPrefix) }
    }

    mutating func touch(_ path: String) {
        recent.removeAll { $0 == path }
        recent.insert(path, at: 0)
        recent = Array(recent.prefix(5))
    }
}

enum SyncUpdate {
    case health(HealthResponse)
    case quota(QuotaInfo)
    case recent([String])
    case folders([FolderSyncSummary], localTotalBytes: UInt64, cloudTotalBytes: UInt64)
    case transfer(Transfer)
    case finished(String)
    case blocked(String, Error)
    case rescan
}

final class SyncControl: @unchecked Sendable {
    private let lock = NSLock()
    private var running = false
    private var blocked: Set<String> = []

    func setRunning(_ enabled: Bool) { lock.withLock { running = enabled } }

    func permits(_ path: String? = nil) -> Bool {
        lock.withLock { running && path.map { !blocked.contains($0) } != false }
    }

    func block(_ path: String) { _ = lock.withLock { blocked.insert(path) } }
    func unblock(_ path: String) { _ = lock.withLock { blocked.remove(path) } }
}

private final class ProgressReporter: TransferObserver, @unchecked Sendable {
    let path: String
    let control: SyncControl
    let deliver: (SyncUpdate) -> Void
    let start = ProcessInfo.processInfo.systemUptime
    private var lastReport: TimeInterval = -.infinity

    init(path: String, control: SyncControl, deliver: @escaping (SyncUpdate) -> Void) {
        self.path = path
        self.control = control
        self.deliver = deliver
    }

    func progress(bytes: UInt64, total: UInt64) -> Bool {
        guard control.permits(path) else { return false }
        let now = ProcessInfo.processInfo.systemUptime
        if now - lastReport >= 0.15 || bytes == total {
            lastReport = now
            let speed = Double(bytes) / max(now - start, 0.001)
            deliver(.transfer(Transfer(
                path: path, progress: total == 0 ? nil : Double(bytes) / Double(total),
                bytesPerSecond: speed, state: .active
            )))
        }
        return true
    }
}

private final class PreviewProgressReporter: TransferObserver, @unchecked Sendable {
    let path: String
    let deliver: (SyncUpdate) -> Void
    let start = ProcessInfo.processInfo.systemUptime
    private var lastReport: TimeInterval = -.infinity

    init(path: String, deliver: @escaping (SyncUpdate) -> Void) {
        self.path = path
        self.deliver = deliver
    }

    func progress(bytes: UInt64, total: UInt64) -> Bool {
        let now = ProcessInfo.processInfo.systemUptime
        if now - lastReport >= 0.15 || bytes == total {
            lastReport = now
            let speed = Double(bytes) / max(now - start, 0.001)
            deliver(.transfer(Transfer(
                path: path, progress: total == 0 ? nil : Double(bytes) / Double(total),
                bytesPerSecond: speed, state: .active
            )))
        }
        return true
    }
}

// SyncModel runs health checks and reconciliation on the same serial queue.
final class SyncWorker: @unchecked Sendable {
    private let client: TailDriveFfiClient
    private let serverURL: URL
    private var mirror: LocalMirror
    private let stateFile: URL
    private var checkpoint: Checkpoint
    private let previewCache = PreviewCache()
    private let policyLock = NSLock()
    private var autoEvictMaxBytes: UInt64
    private let autoEvictMaxIdleAge: TimeInterval
    private let autoEvictMinGraceAge: TimeInterval
    let control = SyncControl()

    init(
        configuration: DriveConfiguration,
        client: TailDriveFfiClient,
        stateDirectory: URL? = nil,
        autoEvictMaxBytes: UInt64 = OnlineOnlyCacheLimit.gb1.rawValue,
        autoEvictMaxIdleAge: TimeInterval = 7 * 24 * 60 * 60,
        autoEvictMinGraceAge: TimeInterval = 10 * 60
    ) throws {
        self.autoEvictMaxBytes = autoEvictMaxBytes
        self.autoEvictMaxIdleAge = autoEvictMaxIdleAge
        self.autoEvictMinGraceAge = autoEvictMinGraceAge
        let files = FileManager.default
        let folder = configuration.folder.standardizedFileURL
        try files.createDirectory(at: folder, withIntermediateDirectories: true)
        mirror = LocalMirror(root: folder.resolvingSymlinksInPath())
        self.serverURL = configuration.server
        self.client = client
        let state = try stateDirectory ?? files.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true
        ).appendingPathComponent("TailDrive", isDirectory: true)
        let identity = configuration.server.absoluteString + "\n" + mirror.root.path
        let digest = SHA256.hash(data: Data(identity.utf8)).map { String(format: "%02x", $0) }.joined()
        stateFile = state.appendingPathComponent(digest + ".json")
        try files.createDirectory(at: state, withIntermediateDirectories: true)
        if files.fileExists(atPath: stateFile.path) {
            checkpoint = try JSONDecoder().decode(Checkpoint.self, from: Data(contentsOf: stateFile))
        } else {
            checkpoint = Checkpoint()
        }
    }

    func checkHealth(deliver: (SyncUpdate) -> Void) throws {
        deliver(.health(try client.health()))
        deliver(.recent(checkpoint.recent))
    }

    func sync(deliver: @escaping (SyncUpdate) -> Void) throws {
        let health = try client.health()
        deliver(.health(health))
        deliver(.recent(checkpoint.recent))
        guard control.permits() else { return }
        var quota = health.quota
        var remote = try remoteSnapshot()
        var local = try mirror.scan()

        // Clean up any stale `.taildrive` stubs when the real full file is already present.
        for (path, entry) in local where entry.kind == .file && entry.materialization == .full {
            mirror.removeStalePlaceholderIfPresent(for: path)
        }

        let localEntries = local.map { path, entry in
            SyncEntry(path: path, kind: entry.kind, sha256: entry.sha256)
        }
        let remoteEntries = remote.values.map { item in
            SyncEntry(path: item.path, kind: item.kind, sha256: item.sha256)
        }
        var baselineEntries: [SyncEntry] = checkpoint.files.map { path, version in
            SyncEntry(path: path, kind: .file, sha256: version.sha256)
        }
        for folder in checkpoint.folders where checkpoint.files[folder] == nil {
            baselineEntries.append(SyncEntry(path: folder, kind: .folder, sha256: nil))
        }

        let actions = try TailDriveFFI.planFolderSync(
            localEntries: localEntries, remoteEntries: remoteEntries, baselineEntries: baselineEntries
        )
        let planned = Set(actions.map(\.path))
        let current = Set(local.keys).union(remote.keys)
        checkpoint.files = checkpoint.files.filter { current.contains($0.key) }
        checkpoint.folders = checkpoint.folders.filter { current.contains($0) }
        checkpoint.recent = checkpoint.recent.filter { local[$0] != nil }
        for (path, item) in remote {
            if item.kind == .folder, local[path]?.kind == .folder {
                checkpoint.folders.insert(path)
            } else if item.sha256 != nil, local[path]?.sha256 == item.sha256 {
                checkpoint.record(item)
            }
        }
        try save()
        deliver(.recent(checkpoint.recent))
        emitSummaries(remote: remote, local: local, deliver: deliver)

        var unavailable: Set<String> = []
        for action in actions {
            let path = action.path
            guard control.permits() else { return }
            let blockedByTree = action.isDelete
                ? hasDescendant(path, in: unavailable)
                : hasAncestor(path, in: unavailable)
            guard control.permits(path), !blockedByTree else {
                unavailable.insert(path)
                continue
            }
            do {
                try apply(action, local: &local, remote: &remote, quota: &quota, deliver: deliver)
                try save()
                deliver(.finished(path))
                deliver(.recent(checkpoint.recent))
            } catch SyncError.changed {
                unavailable.insert(path)
                deliver(.finished(path))
            } catch FfiError.Cancelled {
                unavailable.insert(path)
            } catch {
                unavailable.insert(path)
                deliver(.blocked(path, error))
                if let ffi = error as? FfiError, case .Transport = ffi { throw ffi }
            }
        }

        // Reconcile materialization state (evict verified offline copies in online-only folders;
        // hydrate placeholders when switched back to available offline or locally hydrated).
        let sortedRemotePaths = remote.keys.sorted()
        for path in sortedRemotePaths {
            guard control.permits() else { return }
            guard !unavailable.contains(path),
                  control.permits(path),
                  let item = remote[path],
                  item.kind == .file,
                  let remoteHash = item.sha256,
                  let localEntry = local[path],
                  localEntry.kind == .file,
                  localEntry.sha256 == remoteHash else {
                continue
            }

            let wantFull = shouldMaterialize(item)
            if !wantFull && localEntry.materialization == .full {
                do {
                    try mirror.writePlaceholder(for: item, server: serverURL, expected: localEntry)
                    local[path] = LocalEntry(
                        kind: .file, size: item.sizeBytes, sha256: remoteHash, materialization: .placeholder
                    )
                    checkpoint.record(item)
                    deliver(.finished(path))
                } catch SyncError.changed {
                    unavailable.insert(path)
                } catch {
                    unavailable.insert(path)
                    deliver(.blocked(path, error))
                }
            } else if !wantFull && localEntry.materialization == .placeholder {
                // Upgrade any legacy non-zero-byte stub or untagged placeholder to 0-byte xattr + Finder tag.
                if let stubURL = try? mirror.placeholderDestination(for: path),
                   PlaceholderStub.needsFormatOrTagUpgrade(at: stubURL) {
                    try? mirror.writePlaceholder(for: item, server: serverURL, expected: localEntry)
                }
            } else if wantFull && localEntry.materialization == .placeholder {
                do {
                    try downloadAndInstall(item: item, expected: localEntry, deliver: deliver)
                    local[path] = LocalEntry(
                        kind: .file, size: item.sizeBytes, sha256: remoteHash, materialization: .full
                    )
                    checkpoint.record(item)
                    try save()
                    deliver(.finished(path))
                } catch SyncError.changed {
                    unavailable.insert(path)
                } catch FfiError.Cancelled {
                    unavailable.insert(path)
                } catch {
                    unavailable.insert(path)
                    deliver(.blocked(path, error))
                    if let ffi = error as? FfiError, case .Transport = ffi { throw ffi }
                }
            }
        }

        // Reconcile native Finder folder decorations (blue "Online-only" tag on all online-only
        // folders, plus custom Cloud Folder icon + Get Info comment on explicitly online-only folders).
        for path in sortedRemotePaths {
            guard control.permits() else { return }
            guard let item = remote[path], item.kind == .folder,
                  local[path]?.kind == .folder,
                  let folderURL = try? mirror.destination(for: path) else {
                continue
            }
            if item.syncMode == .onlineOnly {
                FinderDecoration.setOnlineOnlyTag(true, at: folderURL)
                if !item.syncModeInherited {
                    FinderDecoration.setCloudFolderIcon(true, at: folderURL)
                    let bytes = item.folderBytes ?? 0
                    let sizeText = ByteCountFormatter.string(fromByteCount: Int64(bytes), countStyle: .file)
                    FinderDecoration.setFinderComment(
                        "Online-only folder in TailDrive (\(sizeText) in cloud, 0 B on disk)",
                        at: folderURL
                    )
                } else {
                    FinderDecoration.setCloudFolderIcon(false, at: folderURL)
                    FinderDecoration.setFinderComment(nil, at: folderURL)
                }
            } else {
                FinderDecoration.setOnlineOnlyTag(false, at: folderURL)
                FinderDecoration.setCloudFolderIcon(false, at: folderURL)
                FinderDecoration.setFinderComment(nil, at: folderURL)
            }
        }

        // Prune hydrated pins for paths that are deleted or no longer online-only globally.
        let prunedHydrated = checkpoint.hydratedPaths.filter { path in
            guard let item = remote[path] else { return false }
            return item.kind == .file && item.syncMode == .onlineOnly
        }
        if prunedHydrated != checkpoint.hydratedPaths {
            checkpoint.hydratedPaths = prunedHydrated
            checkpoint.hydratedAt = checkpoint.hydratedAt.filter { prunedHydrated.contains($0.key) }
            try save()
        }

        // Dropbox-style automatic space reclamation: revert idle, verified-synced temporary
        // copies inside online-only folders back to 0-byte placeholders when over cache budget
        // or past the idle expiry window.
        try evictIdleHydratedCopiesIfNeeded(remote: remote, local: &local, deliver: deliver)

        for path in current.subtracting(planned) { deliver(.finished(path)) }
        emitSummaries(remote: remote, local: local, deliver: deliver)
        populateMissingThumbnails(remote: remote, local: local, deliver: deliver)
    }

    func setAutoEvictMaxBytes(_ bytes: UInt64) {
        policyLock.withLock { autoEvictMaxBytes = bytes }
    }

    private func evictIdleHydratedCopiesIfNeeded(
        remote: [String: FileItem],
        local: inout [String: LocalEntry],
        deliver: @escaping (SyncUpdate) -> Void
    ) throws {
        let maxBytes = policyLock.withLock { autoEvictMaxBytes }
        guard maxBytes > 0 else { return }
        let now = Date()

        struct Candidate {
            let path: String
            let item: FileItem
            let localEntry: LocalEntry
            let lastTouched: Date
            let bytes: UInt64
        }

        var candidates: [Candidate] = []
        var totalHydratedBytes: UInt64 = 0

        for path in checkpoint.hydratedPaths {
            guard let item = remote[path],
                  item.kind == .file,
                  item.syncMode == .onlineOnly,
                  let remoteHash = item.sha256,
                  let localEntry = local[path],
                  localEntry.kind == .file,
                  localEntry.materialization == .full,
                  localEntry.sha256 == remoteHash,
                  let localURL = try? mirror.destination(for: path) else {
                continue
            }
            let (sum, overflow) = totalHydratedBytes.addingReportingOverflow(localEntry.size)
            totalHydratedBytes = overflow ? UInt64.max : sum
            let attrs = try? FileManager.default.attributesOfItem(atPath: localURL.path)
            let mtime = (attrs?[.modificationDate] as? Date) ?? .distantPast
            let hydratedDate = checkpoint.hydratedAt[path] ?? .distantPast
            let lastTouched = max(mtime, hydratedDate)
            candidates.append(Candidate(
                path: path,
                item: item,
                localEntry: localEntry,
                lastTouched: lastTouched,
                bytes: localEntry.size
            ))
        }

        guard !candidates.isEmpty else { return }
        candidates.sort { $0.lastTouched < $1.lastTouched }

        let targetBytes = maxBytes * 3 / 4
        let exceededBudget = totalHydratedBytes > maxBytes
        var evictedAny = false
        for candidate in candidates {
            let age = now.timeIntervalSince(candidate.lastTouched)
            guard age >= autoEvictMinGraceAge else { continue }
            let overBudget = exceededBudget && totalHydratedBytes > targetBytes
            let expired = age >= autoEvictMaxIdleAge
            guard overBudget || expired else { continue }
            do {
                try mirror.writePlaceholder(for: candidate.item, server: serverURL, expected: candidate.localEntry)
                local[candidate.path] = LocalEntry(
                    kind: .file,
                    size: candidate.item.sizeBytes,
                    sha256: candidate.item.sha256,
                    materialization: .placeholder
                )
                checkpoint.hydratedPaths.remove(candidate.path)
                checkpoint.hydratedAt.removeValue(forKey: candidate.path)
                totalHydratedBytes = totalHydratedBytes >= candidate.bytes ? totalHydratedBytes - candidate.bytes : 0
                evictedAny = true
                deliver(.finished(candidate.path))
            } catch {
                // Skip if file was concurrently modified or busy; never lose user edits.
            }
        }
        if evictedAny {
            try save()
        }
    }

    /// Downloads an online-only file into the bounded read-only PreviewCache without modifying
    /// the 0-byte `.taildrive` placeholder inside `~/TailDrive`. Thread-safe for concurrent preview calls.
    func fetchPreviewFile(
        stub: PlaceholderStub,
        deliver: @escaping (SyncUpdate) -> Void
    ) throws -> URL {
        if let cached = previewCache.cachedFile(sha256: stub.sha256, filename: stub.name) {
            return cached
        }
        let path = try TailDriveFFI.normalizeDrivePath(raw: stub.path)
        let files = FileManager.default
        let tempDir = files.temporaryDirectory.appendingPathComponent("taildrive-preview-stage", isDirectory: true)
        try files.createDirectory(at: tempDir, withIntermediateDirectories: true)
        let staged = tempDir.appendingPathComponent("\(UUID().uuidString)-\(stub.name)")
        defer { try? files.removeItem(at: staged) }

        let observer = PreviewProgressReporter(path: path, deliver: deliver)
        try client.downloadWithProgress(remotePath: path, destLocalPath: staged.path, observer: observer)
        deliver(.finished(path))
        // downloadWithProgress already verified X-Content-SHA256 in Rust; avoid re-hashing the whole file.
        let shaToKey = stub.sha256.isEmpty
            ? ((try? TailDriveFFI.hashFileSha256(localPath: staged.path)) ?? "")
            : stub.sha256
        return try previewCache.install(from: staged, sha256: shaToKey, filename: stub.name)
    }

    private func populateMissingThumbnails(
        remote: [String: FileItem],
        local: [String: LocalEntry],
        deliver: @escaping (SyncUpdate) -> Void
    ) {
        var candidates: [(item: FileItem, sha256: String, stubURL: URL)] = []
        for path in remote.keys.sorted() {
            guard let item = remote[path],
                  item.kind == .file,
                  item.syncMode == .onlineOnly,
                  let sha = item.sha256,
                  local[path]?.materialization == .placeholder,
                  FinderDecoration.isThumbnailableMedia(name: item.name, mime: item.mime),
                  let stubURL = try? mirror.placeholderDestination(for: path),
                  FileManager.default.fileExists(atPath: stubURL.path),
                  !FinderDecoration.hasThumbnailState(forSha: sha, at: stubURL) else {
                continue
            }
            candidates.append((item, sha, stubURL))
        }
        guard !candidates.isEmpty else { return }

        let batchLimit = 64
        let hasMore = candidates.count > batchLimit
        let batch = Array(candidates.prefix(batchLimit))
        let queue = DispatchQueue(label: "com.taildrive.thumbnails", attributes: .concurrent)
        let limitSem = DispatchSemaphore(value: 4)
        let group = DispatchGroup()

        for entry in batch {
            guard control.permits() else { break }
            limitSem.wait()
            group.enter()
            queue.async { [client, control] in
                defer {
                    limitSem.signal()
                    group.leave()
                }
                guard control.permits() else { return }
                do {
                    let jpeg = try client.fetchThumbnail(path: entry.item.path, size: 512)
                    if !jpeg.isEmpty {
                        FinderDecoration.writeThumbnail(jpeg, sha256: entry.sha256, at: entry.stubURL)
                    }
                } catch FfiError.Http(415, _, _, _) {
                    FinderDecoration.markThumbnailUnavailable(sha256: entry.sha256, at: entry.stubURL)
                } catch FfiError.Http(404, _, _, _) {
                    // File was removed remotely; ignore until next reconciliation.
                } catch {
                    // Transient error or server doesn't support thumbnails yet; retry on next sync.
                }
            }
        }
        group.wait()

        if hasMore && control.permits() {
            deliver(.rescan)
        }
    }

    /// Hydrates a single online-only `.taildrive` placeholder on demand and returns the
    /// real local file URL ready to open in macOS.
    func hydrate(path rawPath: String, deliver: @escaping (SyncUpdate) -> Void) throws -> URL {
        let path = try TailDriveFFI.normalizeDrivePath(raw: rawPath)
        let target = try mirror.destination(for: path)
        let files = FileManager.default

        // Already hydrated on disk: clean up any stale stub and open immediately.
        if let type = try? files.attributesOfItem(atPath: target.path)[.type] as? FileAttributeType,
           type == .typeRegular {
            mirror.removeStalePlaceholderIfPresent(for: path)
            return target
        }

        guard let item = try remoteItem(path), item.kind == .file, item.sha256 != nil else {
            throw SyncError.message("\(path) is no longer available on the server.")
        }

        let stubURL = try mirror.placeholderDestination(for: path)
        let expected: LocalEntry?
        if let stub = PlaceholderStub.read(from: stubURL, expectedPath: path) {
            expected = LocalEntry(
                kind: .file, size: stub.sizeBytes, sha256: stub.sha256, materialization: .placeholder
            )
        } else {
            expected = nil
        }

        let wasRunning = control.permits()
        if !wasRunning { control.setRunning(true) }
        defer { if !wasRunning { control.setRunning(false) } }

        try downloadAndInstall(item: item, expected: expected, deliver: deliver)
        if item.syncMode == .onlineOnly {
            checkpoint.hydratedPaths.insert(path)
            checkpoint.hydratedAt[path] = Date()
        }
        checkpoint.record(item)
        checkpoint.touch(path)
        try save()
        deliver(.finished(path))
        deliver(.recent(checkpoint.recent))
        return target
    }

    func createShareLink(forDrivePath rawPath: String, expiresInSeconds: UInt64 = 7 * 24 * 60 * 60) throws -> URL {
        let path = try TailDriveFFI.normalizeDrivePath(raw: rawPath)
        let share = try client.createShare(path: path, expiresInSeconds: expiresInSeconds)
        guard let resolved = URL(string: share.url, relativeTo: serverURL)?.absoluteURL else {
            throw SyncError.message("Server returned an invalid share URL.")
        }
        return resolved
    }

    func setSyncMode(path: String, mode: SyncMode) throws -> SetSyncModeResponse {
        let response = try client.setSyncMode(path: path, syncMode: mode)
        if mode == .onlineOnly {
            checkpoint.clearHydrated(under: response.item.path)
            try save()
        }
        return response
    }

    func freeLocalCopies(under path: String) throws {
        checkpoint.clearHydrated(under: path)
        try save()
    }

    func drivePath(forLocalURL url: URL) -> String? {
        let resolved = url.standardizedFileURL.resolvingSymlinksInPath().path
        let rootPath = mirror.root.path
        let prefix = rootPath.hasSuffix("/") ? rootPath : rootPath + "/"
        guard resolved.hasPrefix(prefix) else { return nil }
        var relative = String(resolved.dropFirst(prefix.count))
        while relative.hasSuffix("/") { relative.removeLast() }
        guard !relative.isEmpty else { return nil }
        if PlaceholderStub.isPlaceholderName(relative),
           let stub = PlaceholderStub.read(from: url) {
            return stub.path
        }
        return try? TailDriveFFI.normalizeDrivePath(raw: relative)
    }

    func localRevealURL(for path: String) -> URL {
        guard let target = try? mirror.destination(for: path) else {
            return mirror.root.appendingPathComponent(path)
        }
        if FileManager.default.fileExists(atPath: target.path) {
            return target
        }
        let stub = PlaceholderStub.placeholderURL(for: target)
        if FileManager.default.fileExists(atPath: stub.path) {
            return stub
        }
        return target
    }

    private func shouldMaterialize(_ item: FileItem) -> Bool {
        item.syncMode == .offline || checkpoint.hydratedPaths.contains(item.path)
    }

    private func emitSummaries(
        remote: [String: FileItem],
        local: [String: LocalEntry],
        deliver: (SyncUpdate) -> Void
    ) {
        var topFolders: [String: FileItem] = [:]
        var cloudTotal: UInt64 = 0
        var localTotal: UInt64 = 0

        for item in remote.values {
            if item.kind == .folder && !item.path.contains("/") {
                topFolders[item.path] = item
            } else if item.kind == .file {
                cloudTotal += item.sizeBytes
            }
        }
        for entry in local.values where entry.kind == .file && entry.materialization == .full {
            localTotal += entry.size
        }

        let summaries: [FolderSyncSummary] = topFolders.values
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
            .map { folder in
                let prefix = folder.path + "/"
                var remoteFiles = 0
                var remoteBytes: UInt64 = 0
                var localBytes: UInt64 = 0
                var hydratedCount = 0
                var placeholderCount = 0

                for (path, item) in remote where item.kind == .file && path.hasPrefix(prefix) {
                    remoteFiles += 1
                    remoteBytes += item.sizeBytes
                    if let localEntry = local[path], localEntry.kind == .file {
                        switch localEntry.materialization {
                        case .full:
                            localBytes += localEntry.size
                            if item.syncMode == .onlineOnly {
                                hydratedCount += 1
                            }
                        case .placeholder:
                            placeholderCount += 1
                        }
                    }
                }
                return FolderSyncSummary(
                    path: folder.path,
                    name: folder.name,
                    syncMode: folder.syncMode,
                    remoteFileCount: remoteFiles,
                    remoteBytes: remoteBytes,
                    localBytes: localBytes,
                    hydratedFileCount: hydratedCount,
                    placeholderCount: placeholderCount
                )
            }
        deliver(.folders(summaries, localTotalBytes: localTotal, cloudTotalBytes: cloudTotal))
    }

    private func remoteSnapshot() throws -> [String: FileItem] {
        var items: [String: FileItem] = [:]
        var folders = [""]
        while let folder = folders.popLast() {
            guard control.permits() else { throw FfiError.Cancelled }
            var cursor: String?
            repeat {
                let page = try client.listFiles(path: folder, cursor: cursor, limit: 1000)
                for item in page.items where item.name != ".DS_Store" {
                    items[item.path] = item
                    if item.kind == .folder { folders.append(item.path) }
                }
                cursor = page.nextCursor
            } while cursor != nil
        }
        return items
    }

    private func apply(
        _ action: SyncAction,
        local: inout [String: LocalEntry],
        remote: inout [String: FileItem],
        quota: inout QuotaInfo,
        deliver: @escaping (SyncUpdate) -> Void
    ) throws {
        let path = action.path
        let localEntry = local[path]
        let target = try mirror.destination(for: path)
        switch action {
        case .createRemoteFolder:
            guard let localEntry else { throw SyncError.changed(path) }
            try mirror.validate(target, expected: localEntry, path: path)
            let created = try client.createFolder(path: path)
            remote[path] = created
            checkpoint.folders.insert(path)
        case .createLocalFolder:
            try mirror.validate(target, expected: nil, path: path)
            try FileManager.default.createDirectory(at: target, withIntermediateDirectories: false)
            local[path] = LocalEntry(kind: .folder, size: 0, sha256: nil, materialization: .full)
            checkpoint.folders.insert(path)
        case .deleteRemote:
            try mirror.validate(target, expected: nil, path: path)
            do {
                let result = try client.deletePath(path: path, recursive: false)
                quota = result.quota
                deliver(.quota(quota))
            } catch let error as FfiError {
                if case .Http(404, "ERR_NOT_FOUND", _, _) = error {
                    // Already removed on the server.
                } else if case .Http(409, "ERR_NOT_EMPTY", _, _) = error {
                    deliver(.rescan)
                    throw SyncError.changed(path)
                } else {
                    throw error
                }
            }
            remote.removeValue(forKey: path)
            checkpoint.remove(path)
        case .deleteLocal:
            guard let localEntry else { throw SyncError.changed(path) }
            try mirror.delete(target, expected: localEntry, path: path)
            local.removeValue(forKey: path)
            checkpoint.remove(path)
        case .upload:
            guard let localEntry, localEntry.materialization == .full else { throw SyncError.changed(path) }
            try mirror.validate(target, expected: localEntry, path: path)
            let current = remote[path]
            let etag = current?.etag
            if current != nil && etag == nil { throw SyncError.message("Missing server version for \(path).") }
            if current == nil, try remoteItem(path) != nil { throw SyncError.changed(path) }
            let size = current?.sizeBytes ?? 0
            if localEntry.size > size && localEntry.size - size > quota.remainingBytes {
                throw SyncError.message("Storage limit reached.")
            }
            let observer = ProgressReporter(path: path, control: control, deliver: deliver)
            do {
                let result = try client.uploadWithProgress(
                    remotePath: path, localFilePath: target.path, ifMatch: etag, observer: observer
                )
                quota = result.quota
                deliver(.quota(quota))
                remote[path] = result.item
                checkpoint.record(result.item)
                checkpoint.touch(path)
            } catch let error as FfiError {
                guard case .Http(409, "ERR_CONFLICT", _, _) = error, let etag,
                      try remoteItem(path)?.etag != etag else { throw error }
                try saveConflict(path: path, local: localEntry, remote: remote, deliver: deliver)
            }
        case .download:
            guard let item = remote[path], let hash = item.sha256 else { throw SyncError.changed(path) }
            if shouldMaterialize(item) {
                try downloadAndInstall(item: item, expected: localEntry, deliver: deliver)
                local[path] = LocalEntry(
                    kind: .file, size: item.sizeBytes, sha256: hash, materialization: .full
                )
            } else {
                try mirror.writePlaceholder(for: item, server: serverURL, expected: localEntry)
                local[path] = LocalEntry(
                    kind: .file, size: item.sizeBytes, sha256: hash, materialization: .placeholder
                )
            }
            checkpoint.record(item)
            checkpoint.touch(path)
        case .conflict:
            guard let localEntry else { throw SyncError.changed(path) }
            try saveConflict(path: path, local: localEntry, remote: remote, deliver: deliver)
        }
    }

    private func downloadAndInstall(
        item: FileItem,
        expected: LocalEntry?,
        deliver: @escaping (SyncUpdate) -> Void
    ) throws {
        guard let hash = item.sha256 else { throw SyncError.changed(item.path) }
        let target = try mirror.destination(for: item.path)
        let files = FileManager.default
        let work = try files.url(
            for: .itemReplacementDirectory, in: .userDomainMask,
            appropriateFor: target.deletingLastPathComponent(), create: true
        )
        defer { try? files.removeItem(at: work) }
        let staged = work.appendingPathComponent("download")
        let observer = ProgressReporter(path: item.path, control: control, deliver: deliver)
        try client.downloadWithProgress(remotePath: item.path, destLocalPath: staged.path, observer: observer)
        guard control.permits(item.path) else { throw FfiError.Cancelled }
        guard try TailDriveFFI.hashFileSha256(localPath: staged.path) == hash else {
            throw SyncError.changed(item.path)
        }
        try mirror.install(staged, expected: expected, path: item.path)
    }

    private func saveConflict(
        path: String, local: LocalEntry, remote: [String: FileItem], deliver: (SyncUpdate) -> Void
    ) throws {
        guard control.permits(path) else { throw FfiError.Cancelled }
        let sibling = try mirror.preserveConflict(
            path: path, expected: local, occupiedRemotePaths: Set(remote.keys)
        )
        checkpoint.remove(path)
        if local.kind == .file { checkpoint.touch(sibling) }
        deliver(.rescan)
    }

    private func remoteItem(_ path: String) throws -> FileItem? {
        let folder = path.lastIndex(of: "/").map { String(path[..<$0]) } ?? ""
        var cursor: String?
        repeat {
            let page = try client.listFiles(path: folder, cursor: cursor, limit: 1000)
            if let item = page.items.first(where: { $0.path == path }) { return item }
            cursor = page.nextCursor
        } while cursor != nil
        return nil
    }

    private func save() throws {
        try JSONEncoder().encode(checkpoint).write(to: stateFile, options: .atomic)
    }

    private func hasAncestor(_ path: String, in paths: Set<String>) -> Bool {
        path.indices.contains { path[$0] == "/" && paths.contains(String(path[..<$0])) }
    }

    private func hasDescendant(_ path: String, in paths: Set<String>) -> Bool {
        let prefix = path + "/"
        return paths.contains { $0.hasPrefix(prefix) }
    }
}

private extension SyncAction {
    var path: String {
        switch self {
        case .upload(let path), .download(let path), .createRemoteFolder(let path),
             .createLocalFolder(let path), .deleteRemote(let path), .deleteLocal(let path),
             .conflict(let path):
            return path
        }
    }

    var isDelete: Bool {
        switch self {
        case .deleteRemote, .deleteLocal: return true
        default: return false
        }
    }
}
