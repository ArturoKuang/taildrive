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

struct Checkpoint: Codable, Equatable {
    struct Version: Codable, Equatable {
        let sha256: String
        let etag: String?
        let version: UInt64
    }

    enum CodingKeys: String, CodingKey {
        case files, folders, recent, hydratedPaths, hydratedAt, folder, pendingOnlineOnly, unexplained, heldBy
        case sentUploads
    }

    /// Content that was sent to the server without a recorded result.
    struct SentUpload: Codable, Equatable {
        let sha256: String
        let at: Date
        /// The file and the server agreed on other content since. If this content appears in the cloud
        /// now, it may be a late save or another device's file. Nil if unset or written before this existed.
        var reverted: Bool?

        /// The server may take 10 minutes to save an upload after its client is gone. Later, or if
        /// the clock was set back, the same content in the cloud says nothing about this upload.
        func mayStillBeSaved(at now: Date) -> Bool {
            (0..<15 * 60).contains(now.timeIntervalSince(at))
        }
    }

    var files: [String: Version] = [:]
    var folders: Set<String> = []
    var recent: [String] = []
    var hydratedPaths: Set<String> = []
    var hydratedAt: [String: Date] = [:]
    /// The local folder this baseline describes. Nil if an older version wrote it.
    var folder: FolderIdentity?
    /// Renamed online-only folders whose new name does not have the mode on the server yet.
    var pendingOnlineOnly: Set<String> = []
    /// Fingerprints of the items the last scan could not identify, by path.
    var unexplained: [String: Data] = [:]
    /// The lost items each of those may be. Their cloud copies stay while it is there.
    var heldBy: [String: Set<String>] = [:]
    /// Uploads by path that the server may have saved even though they were cancelled or cut off.
    /// If the cloud file has this content, it is this Mac's own version and not a rival.
    var sentUploads: [String: [SentUpload]] = [:]

    init(
        files: [String: Version] = [:],
        folders: Set<String> = [],
        recent: [String] = [],
        hydratedPaths: Set<String> = [],
        hydratedAt: [String: Date] = [:],
        folder: FolderIdentity? = nil
    ) {
        self.files = files
        self.folders = folders
        self.recent = recent
        self.hydratedPaths = hydratedPaths
        self.hydratedAt = hydratedAt
        self.folder = folder
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        files = try container.decodeIfPresent([String: Version].self, forKey: .files) ?? [:]
        recent = try container.decodeIfPresent([String].self, forKey: .recent) ?? []
        hydratedPaths = try container.decodeIfPresent(Set<String>.self, forKey: .hydratedPaths) ?? []
        hydratedAt = try container.decodeIfPresent([String: Date].self, forKey: .hydratedAt) ?? [:]
        folder = try container.decodeIfPresent(FolderIdentity.self, forKey: .folder)
        pendingOnlineOnly = try container.decodeIfPresent(Set<String>.self, forKey: .pendingOnlineOnly) ?? []
        unexplained = try container.decodeIfPresent([String: Data].self, forKey: .unexplained) ?? [:]
        heldBy = try container.decodeIfPresent([String: Set<String>].self, forKey: .heldBy) ?? [:]
        sentUploads = try container.decodeIfPresent([String: [SentUpload]].self, forKey: .sentUploads) ?? [:]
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

    @discardableResult
    mutating func record(_ item: FileItem) -> Bool {
        if item.kind == .folder {
            let inserted = folders.insert(item.path).inserted
            let removed = files.removeValue(forKey: item.path) != nil
            return inserted || removed
        } else if let hash = item.sha256 {
            let next = Version(sha256: hash, etag: item.etag, version: item.version)
            let changed = files[item.path] != next
            if changed { files[item.path] = next }
            // An upload of other content can still be saved, even if the baseline changed: ETags are
            // content hashes, so its `If-Match` holds again once the file has its old content.
            let sent = sentUploads[item.path]
            let open = sent?.filter { $0.sha256 != hash }.map { SentUpload(sha256: $0.sha256, at: $0.at, reverted: true) }
            sentUploads[item.path] = open?.isEmpty == true ? nil : open
            let removedFolder = folders.remove(item.path) != nil
            return changed || sentUploads[item.path] != sent || removedFolder
        }
        return false
    }

    /// Forgets an item, and everything in it if it is a folder. What stays here but is missing on
    /// disk looks like something the user deleted. Below a file that took the place of a folder,
    /// that is true, so those entries stay.
    @discardableResult
    mutating func remove(_ path: String, isFolder: Bool) -> Bool {
        var paths: Set<String> = [path]
        if isFolder {
            let contents = path + "/"
            for known in [Set(files.keys), folders, Set(recent), hydratedPaths, Set(hydratedAt.keys), Set(sentUploads.keys)] {
                paths.formUnion(known.filter { $0.hasPrefix(contents) })
            }
        }
        var changed = false
        for path in paths {
            if files.removeValue(forKey: path) != nil { changed = true }
            if folders.remove(path) != nil { changed = true }
            if hydratedPaths.remove(path) != nil { changed = true }
            if hydratedAt.removeValue(forKey: path) != nil { changed = true }
            if sentUploads.removeValue(forKey: path) != nil { changed = true }
        }
        let oldRecentCount = recent.count
        recent.removeAll { paths.contains($0) }
        return changed || recent.count != oldRecentCount
    }

    /// Returns the entry of an earlier upload of the same content.
    @discardableResult
    mutating func noteSent(_ sha256: String, to path: String) -> SentUpload? {
        let earlier = sentUploads[path]?.first { $0.sha256 == sha256 }
        let others = (sentUploads[path] ?? []).filter { $0.sha256 != sha256 }
        sentUploads[path] = others.suffix(3) + [SentUpload(sha256: sha256, at: Date())]
        return earlier
    }

    /// The server did not save this upload. An `earlier` one of the same content may still be saved.
    mutating func noteRefused(_ sha256: String, to path: String, earlier: SentUpload?) {
        let left = (sentUploads[path] ?? []).filter { $0.sha256 != sha256 } + (earlier.map { [$0] } ?? [])
        sentUploads[path] = left.isEmpty ? nil : left
    }

    /// Records the cloud file if its content came from this Mac.
    mutating func recordIfSent(_ item: FileItem, now: Date = Date()) -> Bool {
        guard let sent = openUpload(of: item, now: now), sent.reverted != true else { return false }
        record(item)
        return true
    }

    /// Forgets the baseline if the cloud file may be a late save of a reverted edit. Without one, the
    /// planner keeps both versions, or brings the file back if it is missing here.
    mutating func forgetIfReverted(_ item: FileItem, now: Date = Date()) -> Bool {
        guard openUpload(of: item, now: now)?.reverted == true else { return false }
        files.removeValue(forKey: item.path)
        sentUploads.removeValue(forKey: item.path)
        return true
    }

    private func openUpload(of item: FileItem, now: Date) -> SentUpload? {
        sentUploads[item.path]?.first { $0.sha256 == item.sha256 && $0.mayStillBeSaved(at: now) }
    }

    @discardableResult
    mutating func clearHydrated(under prefix: String) -> Bool {
        if prefix.isEmpty {
            let changed = !hydratedPaths.isEmpty || !hydratedAt.isEmpty
            hydratedPaths.removeAll()
            hydratedAt.removeAll()
            return changed
        }
        let descendantPrefix = prefix + "/"
        let nextPaths = hydratedPaths.filter { $0 != prefix && !$0.hasPrefix(descendantPrefix) }
        let nextAt = hydratedAt.filter { $0.key != prefix && !$0.key.hasPrefix(descendantPrefix) }
        let changed = nextPaths.count != hydratedPaths.count || nextAt.count != hydratedAt.count
        hydratedPaths = nextPaths
        hydratedAt = nextAt
        return changed
    }

    @discardableResult
    mutating func touch(_ path: String) -> Bool {
        var next = recent
        next.removeAll { $0 == path }
        next.insert(path, at: 0)
        next = Array(next.prefix(5))
        guard next != recent else { return false }
        recent = next
        return true
    }
}

enum SyncUpdate {
    case health(HealthResponse)
    case quota(QuotaInfo)
    case recent([String])
    case folders([FolderSyncSummary], localTotalBytes: UInt64, cloudTotalBytes: UInt64)
    case transfer(Transfer)
    case finished(String)
    case reconcileFinished(keeping: Set<String>)
    case blocked(String, Error, Transfer.Direction)
    case rescan
    case notice(String)
}

final class SyncControl: @unchecked Sendable {
    private let lock = NSLock()
    private var running = false
    private var blocked: Set<String> = []

    func setRunning(_ enabled: Bool) { lock.withLock { running = enabled } }

    func permits(_ path: String? = nil) -> Bool {
        lock.withLock { running && path.map { !blocked.contains($0) } != false }
    }

    /// On-demand placeholder hydration only checks per-path cancellation so double-clicking
    /// an online-only file works cleanly even while background sync is paused or running in parallel.
    func permitsHydration(_ path: String) -> Bool {
        lock.withLock { !blocked.contains(path) }
    }

    func block(_ path: String) { _ = lock.withLock { blocked.insert(path) } }
    func unblock(_ path: String) { _ = lock.withLock { blocked.remove(path) } }
}

private final class ProgressReporter: TransferObserver, @unchecked Sendable {
    let path: String
    let direction: Transfer.Direction
    let ignorePaused: Bool
    let control: SyncControl
    let deliver: (SyncUpdate) -> Void
    let start = ProcessInfo.processInfo.systemUptime
    private let lock = NSLock()
    private var lastReport: TimeInterval = -.infinity

    init(
        path: String,
        direction: Transfer.Direction,
        control: SyncControl,
        ignorePaused: Bool = false,
        deliver: @escaping (SyncUpdate) -> Void
    ) {
        self.path = path
        self.direction = direction
        self.ignorePaused = ignorePaused
        self.control = control
        self.deliver = deliver
    }

    func progress(bytes: UInt64, total: UInt64) -> Bool {
        let allowed = ignorePaused ? control.permitsHydration(path) : control.permits(path)
        guard allowed else { return false }
        let now = ProcessInfo.processInfo.systemUptime
        let shouldEmit = lock.withLock { () -> Bool in
            if now - lastReport >= 0.15 || bytes == total {
                lastReport = now
                return true
            }
            return false
        }
        if shouldEmit {
            let speed = Double(bytes) / max(now - start, 0.001)
            deliver(.transfer(Transfer(
                path: path, progress: total == 0 ? nil : Double(bytes) / Double(total),
                bytesPerSecond: speed, state: .active, direction: direction
            )))
        }
        return true
    }
}

private final class PreviewProgressReporter: TransferObserver, @unchecked Sendable {
    let path: String
    let deliver: (SyncUpdate) -> Void
    let start = ProcessInfo.processInfo.systemUptime
    private let lock = NSLock()
    private var lastReport: TimeInterval = -.infinity

    init(path: String, deliver: @escaping (SyncUpdate) -> Void) {
        self.path = path
        self.deliver = deliver
    }

    func progress(bytes: UInt64, total: UInt64) -> Bool {
        let now = ProcessInfo.processInfo.systemUptime
        let shouldEmit = lock.withLock { () -> Bool in
            if now - lastReport >= 0.15 || bytes == total {
                lastReport = now
                return true
            }
            return false
        }
        if shouldEmit {
            let speed = Double(bytes) / max(now - start, 0.001)
            deliver(.transfer(Transfer(
                path: path, progress: total == 0 ? nil : Double(bytes) / Double(total),
                bytesPerSecond: speed, state: .active, direction: .download
            )))
        }
        return true
    }
}

private final class SyncCycleState: @unchecked Sendable {
    var local: [String: LocalEntry]
    var remote: [String: FileItem]
    var quota: QuotaInfo
    var unavailable: Set<String> = []
    var reservedUploadGrowth: UInt64 = 0
    var didMutateRemote = false
    var transportError: FfiError?
    var moved: [String: MovedPlaceholder] = [:]
    var unexplained: [String: UnexplainedItem]

    init(
        local: [String: LocalEntry], remote: [String: FileItem], quota: QuotaInfo,
        unexplained: [String: UnexplainedItem]
    ) {
        self.local = local
        self.remote = remote
        self.quota = quota
        self.unexplained = unexplained
    }
}

private struct FolderDecorationState: Equatable {
    let stamp: FileStamp?
    let syncMode: SyncMode
    let inherited: Bool
    let folderBytes: UInt64
}

// SyncModel runs health checks and reconciliation on a serial queue, while transfers inside a sync
// cycle and on-demand hydrations execute concurrently using bounded full-duplex worker pools.
final class SyncWorker: @unchecked Sendable {
    static let defaultMaxConcurrentUploads = 4
    static let defaultMaxConcurrentDownloads = 4
    private static let safetyLocalScanInterval: TimeInterval = 5 * 60
    private static let evictionCheckInterval: TimeInterval = 60
    private static let checkpointSaveCoalesceInterval: TimeInterval = 2.0
    private static let thumbnailFailureBackoffSeconds: [TimeInterval] = [60, 300, 900, 1800]

    let client: TailDriveFfiClient
    private let serverURL: URL
    var mirror: LocalMirror
    /// Replaceable in tests, to fail a request.
    var changeSyncMode: (String, SyncMode) throws -> FileItem
    private let stateFile: URL
    private var checkpoint: Checkpoint
    private var checkpointDirty = false
    private var lastCheckpointSave: TimeInterval = -.infinity
    private let previewCache = PreviewCache()
    private let stateLock = NSLock()
    private let deliverLock = NSLock()
    private let uploadsInFlight = DispatchGroup()
    private let hydrationCondition = NSCondition()
    private var inFlightHydrations: Set<String> = []
    private let policyLock = NSLock()
    private var autoEvictMaxBytes: UInt64
    private let autoEvictMaxIdleAge: TimeInterval
    private let autoEvictMinGraceAge: TimeInterval
    private let maxConcurrentUploads: Int
    private let maxConcurrentDownloads: Int
    // Bounded incremental caches (strictly pruned to live mirror keys on every scan).
    private var treeEndpointSupported = true
    private var serverSupportsChangeSeq = false
    private var cachedRemoteSnapshot: [String: FileItem]?
    private var cachedRemoteChangeSeq: UInt64?
    private var lastLocalScanUptime: TimeInterval = -.infinity
    private var lastEvictionCheckUptime: TimeInterval = -.infinity
    private var pendingThumbnailBackfill = false
    private var rootWentMissing = false
    private var forgotMissingFolder = false
    private var reportedSkips: Set<String> = []
    private var verifiedPlaceholders: [String: FileStamp] = [:]
    private var verifiedThumbnails: [String: (stamp: FileStamp, sha256: String)] = [:]
    private var thumbnailRetryAfter: [String: (sha256: String, attempts: Int, nextAttempt: TimeInterval)] = [:]
    private var appliedFolderDecorations: [String: FolderDecorationState] = [:]
    let control = SyncControl()

    var supportsRemoteChangeSeq: Bool {
        stateLock.withLock { serverSupportsChangeSeq }
    }

    init(
        configuration: DriveConfiguration,
        client: TailDriveFfiClient,
        stateDirectory: URL? = nil,
        autoEvictMaxBytes: UInt64 = OnlineOnlyCacheLimit.gb1.rawValue,
        autoEvictMaxIdleAge: TimeInterval = 7 * 24 * 60 * 60,
        autoEvictMinGraceAge: TimeInterval = 10 * 60,
        maxConcurrentUploads: Int = SyncWorker.defaultMaxConcurrentUploads,
        maxConcurrentDownloads: Int = SyncWorker.defaultMaxConcurrentDownloads
    ) throws {
        self.autoEvictMaxBytes = autoEvictMaxBytes
        self.autoEvictMaxIdleAge = autoEvictMaxIdleAge
        self.autoEvictMinGraceAge = autoEvictMinGraceAge
        self.maxConcurrentUploads = max(1, maxConcurrentUploads)
        self.maxConcurrentDownloads = max(1, maxConcurrentDownloads)
        let files = FileManager.default
        let folder = configuration.folder.standardizedFileURL
        let folderWasMissing = !files.fileExists(atPath: folder.path)
        try files.createDirectory(at: folder, withIntermediateDirectories: true)
        mirror = LocalMirror(root: folder.resolvingSymlinksInPath())
        self.serverURL = configuration.server
        self.client = client
        changeSyncMode = { try client.setSyncMode(path: $0, syncMode: $1).item }
        let state = try stateDirectory ?? files.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true
        ).appendingPathComponent("TailDrive", isDirectory: true)
        let identity = configuration.server.absoluteString + "\n" + mirror.root.path
        let digest = SHA256.hash(data: Data(identity.utf8)).map { String(format: "%02x", $0) }.joined()
        stateFile = state.appendingPathComponent(digest + ".json")
        try files.createDirectory(at: state, withIntermediateDirectories: true)
        // An empty folder we just created is not a user deleting everything. Drop the old baseline
        // on disk too, so a relaunch before the first sync cannot turn it into remote deletes.
        if folderWasMissing, files.fileExists(atPath: stateFile.path) {
            try files.removeItem(at: stateFile)
            forgotMissingFolder = true
        }
        if files.fileExists(atPath: stateFile.path) {
            checkpoint = try JSONDecoder().decode(Checkpoint.self, from: Data(contentsOf: stateFile))
        } else {
            checkpoint = Checkpoint()
        }
    }

    private func markUnavailable(_ path: String, in state: SyncCycleState) {
        _ = stateLock.withLock { state.unavailable.insert(path) }
    }

    private func emit(_ update: SyncUpdate, via deliver: (SyncUpdate) -> Void) {
        deliverLock.withLock { deliver(update) }
    }

    func checkHealth(deliver: (SyncUpdate) -> Void) throws {
        emit(.health(try client.health()), via: deliver)
        let recent = stateLock.withLock { checkpoint.recent }
        emit(.recent(recent), via: deliver)
    }

    func sync(assumeLocalClean: Bool = false, deliver: @escaping (SyncUpdate) -> Void) throws {
        let safeDeliver: (SyncUpdate) -> Void = { [weak self] update in
            guard let self else { return }
            self.emit(update, via: deliver)
        }
        let health = try client.health()
        let nowUptime = ProcessInfo.processInfo.systemUptime
        stateLock.withLock {
            if health.changeSeq != nil {
                serverSupportsChangeSeq = true
            }
        }
        safeDeliver(.health(health))
        safeDeliver(.recent(stateLock.withLock { checkpoint.recent }))
        guard control.permits() else { return }

        // Fast-path idle short-circuit: when server `changeSeq` is unchanged, our recursive
        // FSEvents watcher observed zero local edits (within the safety-net interval), and no
        // thumbnail backfill or periodic auto-eviction check is due, avoid O(N) work completely.
        let canReuseRemote: ([String: FileItem]?, UInt64?) = stateLock.withLock {
            if let remoteSeq = health.changeSeq,
               let cachedSeq = cachedRemoteChangeSeq,
               remoteSeq == cachedSeq,
               let cachedSnap = cachedRemoteSnapshot {
                return (cachedSnap, cachedSeq)
            }
            return (nil, nil)
        }
        if let _ = canReuseRemote.0, assumeLocalClean {
            let needsSafetyScan = (nowUptime - lastLocalScanUptime) >= Self.safetyLocalScanInterval
            let hasHydrated = stateLock.withLock { !checkpoint.hydratedPaths.isEmpty }
            let needsEvictCheck = hasHydrated && (nowUptime - lastEvictionCheckUptime) >= Self.evictionCheckInterval
            if !needsSafetyScan && !needsEvictCheck && !pendingThumbnailBackfill {
                return
            }
        }

        let remoteSnap: [String: FileItem]
        let fetchedChangeSeq: UInt64?
        if let reused = canReuseRemote.0 {
            remoteSnap = reused
            fetchedChangeSeq = canReuseRemote.1
        } else {
            let fetched = try fetchRemoteSnapshot()
            remoteSnap = fetched.items
            fetchedChangeSeq = fetched.changeSeq
        }

        let localSnap: [String: LocalEntry]
        do {
            localSnap = try mirror.scan()
        } catch {
            if !mirror.rootExists { rootWentMissing = true }
            throw error
        }
        if let notice = stateLock.withLock({
            restoreFromCloudIfFolderChanged(local: localSnap, remote: remoteSnap)
        }) {
            safeDeliver(.notice(notice))
        }
        stateLock.withLock { recordSentUploads(remote: remoteSnap) }
        lastLocalScanUptime = ProcessInfo.processInfo.systemUptime
        let state = SyncCycleState(
            local: localSnap, remote: remoteSnap, quota: health.quota, unexplained: mirror.unexplained
        )

        // Ensure any dirty checkpoint edits are flushed even if the cycle exits early or throws.
        defer {
            stateLock.withLock {
                try? saveIfDirtyLocked(force: true)
            }
        }

        // Clean up any stale `.taildrive` stubs when the real full file is already present.
        for (path, entry) in state.local where entry.kind == .file && entry.materialization == .full {
            mirror.removeStalePlaceholderIfPresent(for: path)
        }

        prepareDisplacedPlaceholders(state: state, deliver: safeDeliver)

        // Leave items the scan could not identify alone, and everything below them, in both directions.
        let blockedLinks = mirror.special.filter { state.remote[$0] != nil }
        let skippedPaths = Set(state.unexplained.keys).union(blockedLinks)
        state.unavailable.formUnion(skippedPaths.union(mirror.vanished).union(mirror.special))
        let held = withFolders(holdUnprovenRemovals(state: state))

        let localEntries = state.local.map { path, entry in
            SyncEntry(path: path, kind: entry.kind, sha256: entry.sha256)
        }
        let remoteEntries = state.remote.values.map { item in
            SyncEntry(path: item.path, kind: item.kind, sha256: item.sha256)
        }
        let baselineEntries: [SyncEntry] = stateLock.withLock {
            var entries: [SyncEntry] = checkpoint.files.map { path, version in
                SyncEntry(path: path, kind: .file, sha256: version.sha256)
            }
            for folder in checkpoint.folders where checkpoint.files[folder] == nil {
                entries.append(SyncEntry(path: folder, kind: .folder, sha256: nil))
            }
            return entries
        }

        var withheld: Set<String> = []
        let actions = try TailDriveFFI.planFolderSync(
            localEntries: localEntries, remoteEntries: remoteEntries, baselineEntries: baselineEntries
        ).filter {
            switch $0 {
            case .deleteRemote(let path), .upload(let path):
                if held.contains(path) {
                    withheld.insert(path)
                    return false
                }
            default: break
            }
            return !state.unavailable.contains($0.path) && !hasAncestor($0.path, in: state.unavailable)
        }
        let actionPaths = Set(actions.map(\.path))
        for (path, moved) in state.moved where !actionPaths.contains(path) {
            // Not moving in this cycle, for example because the new path is unreadable. Keep the content.
            state.unavailable.insert(moved.source)
        }
        let planned = actionPaths.union(skippedPaths)
        reportSkips(skippedPaths, state: state, withheld: withheld, deliver: safeDeliver)
        // Something moved while the scan ran. Nothing is wrong with the items, so just look again.
        if !withheld.isEmpty, mirror.unsettled { safeDeliver(.rescan) }
        let current = Set(state.local.keys).union(state.remote.keys)
        let initialRecent: [String] = try stateLock.withLock {
            var dirty = false
            let nextFiles = checkpoint.files.filter { current.contains($0.key) }
            if nextFiles.count != checkpoint.files.count {
                checkpoint.files = nextFiles
                dirty = true
            }
            let nextFolders = checkpoint.folders.filter { current.contains($0) }
            if nextFolders.count != checkpoint.folders.count {
                checkpoint.folders = nextFolders
                dirty = true
            }
            let nextSent = checkpoint.sentUploads.filter { current.contains($0.key) }
            if nextSent.count != checkpoint.sentUploads.count {
                checkpoint.sentUploads = nextSent
                dirty = true
            }
            let nextRecent = checkpoint.recent.filter { state.local[$0] != nil }
            if nextRecent != checkpoint.recent {
                checkpoint.recent = nextRecent
                dirty = true
            }
            for (path, item) in state.remote {
                if item.kind == .folder, state.local[path]?.kind == .folder {
                    if checkpoint.folders.insert(path).inserted { dirty = true }
                } else if item.sha256 != nil, state.local[path]?.sha256 == item.sha256 {
                    if checkpoint.record(item) { dirty = true }
                }
            }
            if dirty {
                checkpointDirty = true
                try saveIfDirtyLocked(force: true)
            }
            return checkpoint.recent
        }
        safeDeliver(.recent(initialRecent))
        emitSummaries(remote: state.remote, local: state.local, deliver: safeDeliver)

        // Partition planned actions into dependency-preserving parallel waves:
        // Wave A: top-down structural actions (local/remote folder creation & conflict moves)
        // Wave B: full-duplex parallel uploads AND downloads (disjoint file paths, parent folders ready)
        // Wave C: bottom-up deletes by depth (children deleted before parent folders)
        var localStructural: [SyncAction] = []
        var remoteFoldersByDepth: [Int: [SyncAction]] = [:]
        var uploadActions: [SyncAction] = []
        var downloadActions: [SyncAction] = []
        var deletesByDepth: [Int: [SyncAction]] = [:]
        var relocations: [String] = []

        for action in actions {
            if state.moved[action.path] != nil {
                relocations.append(action.path)
                continue
            }
            switch action {
            case .conflict(let path) where state.local[path]?.materialization == .placeholder
                && state.remote[path]?.kind == .file:
                // A placeholder holds no user edit, so an outdated one is refreshed, not preserved.
                downloadActions.append(.download(path: path))
            case .createLocalFolder, .conflict:
                localStructural.append(action)
            case .createRemoteFolder(let path):
                remoteFoldersByDepth[pathDepth(path), default: []].append(action)
            case .upload:
                uploadActions.append(action)
            case .download:
                downloadActions.append(action)
            case .deleteRemote(let path), .deleteLocal(let path):
                deletesByDepth[pathDepth(path), default: []].append(action)
            }
        }

        // Wave A1: local folder creations and conflict moves (instant local syscalls, top-down).
        for action in localStructural {
            guard control.permits() else { return }
            try runSingleSerialAction(action, state: state, deliver: safeDeliver)
        }

        // Wave A2: remote folder creations top-down by depth (parallel within each depth wave).
        for depth in remoteFoldersByDepth.keys.sorted() {
            guard control.permits() else { return }
            try runParallelRemoteFolderWave(remoteFoldersByDepth[depth] ?? [], state: state, deliver: safeDeliver)
        }

        // Wave A3: move cloud content to follow placeholders the user renamed, moved or copied.
        // This runs before uploads and deletes can touch the paths that content still lives at.
        guard control.permits() else { return }
        uploadActions += try relocateMovedPlaceholders(
            relocations, newFolders: Set(remoteFoldersByDepth.values.joined().map(\.path)),
            state: state, deliver: safeDeliver
        )

        // Wave B: full-duplex parallel file uploads AND downloads.
        guard control.permits() else { return }
        try runFullDuplexTransferWave(
            uploads: uploadActions,
            downloads: downloadActions,
            state: state,
            deliver: safeDeliver
        )

        // Wave C: bottom-up deletes by depth (deepest children first so folders are empty).
        for depth in deletesByDepth.keys.sorted(by: >) {
            guard control.permits() else { return }
            try runDeleteWave(deletesByDepth[depth] ?? [], state: state, deliver: safeDeliver)
        }

        // Reconcile materialization state (evict verified offline copies in online-only folders;
        // hydrate placeholders in parallel when switched back to available offline or locally hydrated).
        let sortedRemotePaths = state.remote.keys.sorted()
        var pendingHydrations: [(item: FileItem, localEntry: LocalEntry)] = []

        for path in sortedRemotePaths {
            guard control.permits() else { return }
            guard !state.unavailable.contains(path),
                  control.permits(path),
                  let item = state.remote[path],
                  item.kind == .file,
                  let remoteHash = item.sha256,
                  let localEntry = state.local[path],
                  localEntry.kind == .file,
                  localEntry.sha256 == remoteHash else {
                continue
            }

            let wantFull = shouldMaterialize(item)
            if !wantFull && localEntry.materialization == .full {
                // A late save may still replace the cloud copy. Until then this is the only safe one.
                if stateLock.withLock({ checkpoint.sentUploads[path] != nil }) { continue }
                do {
                    try autoreleasepool {
                        try mirror.writePlaceholder(for: item, server: serverURL, expected: localEntry)
                    }
                    verifiedPlaceholders.removeValue(forKey: path)
                    verifiedThumbnails.removeValue(forKey: path)
                    stateLock.withLock {
                        state.local[path] = LocalEntry(
                            kind: .file, size: item.sizeBytes, sha256: remoteHash, materialization: .placeholder
                        )
                        if checkpoint.record(item) { checkpointDirty = true }
                    }
                    safeDeliver(.finished(path))
                } catch SyncError.changed {
                    state.unavailable.insert(path)
                } catch {
                    state.unavailable.insert(path)
                    safeDeliver(.blocked(path, error, .download))
                }
            } else if !wantFull && localEntry.materialization == .placeholder {
                // Skip already-verified 0-byte xattr+tagged placeholders unless inode/size/mtime/ctime changed.
                if let stamp = localEntry.stamp, verifiedPlaceholders[path] == stamp {
                    continue
                }
                autoreleasepool {
                    if let stubURL = try? mirror.placeholderDestination(for: path) {
                        if PlaceholderStub.needsFormatOrTagUpgrade(at: stubURL) {
                            try? mirror.writePlaceholder(for: item, server: serverURL, expected: localEntry)
                            verifiedPlaceholders.removeValue(forKey: path)
                            verifiedThumbnails.removeValue(forKey: path)
                        } else if let stamp = localEntry.stamp {
                            verifiedPlaceholders[path] = stamp
                        }
                    }
                }
            } else if wantFull && localEntry.materialization == .placeholder {
                pendingHydrations.append((item: item, localEntry: localEntry))
            }
        }

        if !pendingHydrations.isEmpty {
            guard control.permits() else { return }
            try runParallelHydrationWave(pendingHydrations, state: state, deliver: safeDeliver)
        }

        // Reconcile native Finder folder decorations (skipping unchanged folders via in-memory stamp cache).
        for path in sortedRemotePaths {
            guard control.permits() else { return }
            guard let item = state.remote[path], item.kind == .folder,
                  let localEntry = state.local[path], localEntry.kind == .folder else {
                continue
            }
            let effectiveBytes: UInt64 = (item.syncMode == .onlineOnly && !item.syncModeInherited)
                ? (item.folderBytes ?? 0)
                : 0
            let desired = FolderDecorationState(
                stamp: localEntry.stamp,
                syncMode: item.syncMode,
                inherited: item.syncModeInherited,
                folderBytes: effectiveBytes
            )
            if localEntry.stamp != nil, appliedFolderDecorations[path] == desired {
                continue
            }
            autoreleasepool {
                guard let folderURL = try? mirror.destination(for: path) else { return }
                if item.syncMode == .onlineOnly {
                    FinderDecoration.setOnlineOnlyTag(true, at: folderURL)
                    if !item.syncModeInherited {
                        FinderDecoration.setCloudFolderIcon(true, at: folderURL)
                        let sizeText = ByteCountFormatter.string(
                            fromByteCount: Int64(effectiveBytes), countStyle: .file
                        )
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
                var status = stat()
                let updatedStamp = lstat(folderURL.path, &status) == 0 ? FileStamp(status) : localEntry.stamp
                appliedFolderDecorations[path] = FolderDecorationState(
                    stamp: updatedStamp,
                    syncMode: item.syncMode,
                    inherited: item.syncModeInherited,
                    folderBytes: effectiveBytes
                )
            }
        }

        // Prune hydrated pins for paths that are deleted or no longer online-only globally.
        try stateLock.withLock {
            let prunedHydrated = checkpoint.hydratedPaths.filter { path in
                guard let item = state.remote[path] else { return false }
                return item.kind == .file && item.syncMode == .onlineOnly
            }
            if prunedHydrated != checkpoint.hydratedPaths {
                checkpoint.hydratedPaths = prunedHydrated
                checkpoint.hydratedAt = checkpoint.hydratedAt.filter { prunedHydrated.contains($0.key) }
                checkpointDirty = true
            }
            try saveIfDirtyLocked(force: true)
        }

        // Dropbox-style automatic space reclamation: revert idle, verified-synced temporary
        // copies inside online-only folders back to 0-byte placeholders when over cache budget
        // or past the idle expiry window.
        try evictIdleHydratedCopiesIfNeeded(remote: state.remote, local: &state.local, deliver: safeDeliver)
        lastEvictionCheckUptime = ProcessInfo.processInfo.systemUptime

        // Prune all in-memory stamp caches to live keys so deleted paths never leak memory.
        verifiedPlaceholders = verifiedPlaceholders.filter { state.local[$0.key]?.materialization == .placeholder }
        verifiedThumbnails = verifiedThumbnails.filter { state.local[$0.key]?.materialization == .placeholder }
        thumbnailRetryAfter = thumbnailRetryAfter.filter { state.remote[$0.key] != nil }
        appliedFolderDecorations = appliedFolderDecorations.filter { state.local[$0.key]?.kind == .folder }

        // Cache converged remote tree snapshot keyed by server `changeSeq` only when this cycle
        // did not mutate the server and had no skipped/unavailable paths.
        stateLock.withLock {
            if let seq = fetchedChangeSeq, !state.didMutateRemote,
               state.unavailable.isSubset(of: skippedPaths.union(mirror.special)) {
                cachedRemoteSnapshot = state.remote
                cachedRemoteChangeSeq = seq
            } else if state.didMutateRemote {
                cachedRemoteSnapshot = nil
                cachedRemoteChangeSeq = nil
            }
        }

        safeDeliver(.reconcileFinished(keeping: planned))
        emitSummaries(remote: state.remote, local: state.local, deliver: safeDeliver)
        populateMissingThumbnails(remote: state.remote, local: state.local, deliver: safeDeliver)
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

        let (hydratedPathsSnapshot, hydratedAtSnapshot) = stateLock.withLock {
            (checkpoint.hydratedPaths.filter { checkpoint.sentUploads[$0] == nil }, checkpoint.hydratedAt)
        }
        for path in hydratedPathsSnapshot {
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
            let hydratedDate = hydratedAtSnapshot[path] ?? .distantPast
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
                stateLock.withLock {
                    checkpoint.hydratedPaths.remove(candidate.path)
                    checkpoint.hydratedAt.removeValue(forKey: candidate.path)
                }
                totalHydratedBytes = totalHydratedBytes >= candidate.bytes ? totalHydratedBytes - candidate.bytes : 0
                evictedAny = true
                deliver(.finished(candidate.path))
            } catch {
                // Skip if file was concurrently modified or busy; never lose user edits.
            }
        }
        if evictedAny {
            try stateLock.withLock {
                checkpointDirty = true
                try saveIfDirtyLocked(force: true)
            }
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
        let staged = tempDir.appendingPathComponent(UUID().uuidString)
        defer { try? files.removeItem(at: staged) }

        let safeDeliver: (SyncUpdate) -> Void = { [weak self] update in
            guard let self else { return }
            self.emit(update, via: deliver)
        }
        let observer = PreviewProgressReporter(path: path, deliver: safeDeliver)
        defer { safeDeliver(.finished(path)) }
        try client.downloadWithProgress(remotePath: path, destLocalPath: staged.path, observer: observer)
        // The file may have changed on the server since the stub was written, so key by its real hash.
        let shaToKey = try TailDriveFFI.hashFileSha256(localPath: staged.path)
        return try previewCache.install(from: staged, sha256: shaToKey, filename: stub.name)
    }

    private func populateMissingThumbnails(
        remote: [String: FileItem],
        local: [String: LocalEntry],
        deliver: @escaping (SyncUpdate) -> Void
    ) {
        let now = ProcessInfo.processInfo.systemUptime
        var candidates: [(item: FileItem, sha256: String, stubURL: URL)] = []
        for path in remote.keys.sorted() {
            guard let item = remote[path],
                  item.kind == .file,
                  item.syncMode == .onlineOnly,
                  let sha = item.sha256,
                  let localEntry = local[path],
                  localEntry.materialization == .placeholder,
                  FinderDecoration.isThumbnailableMedia(name: item.name, mime: item.mime) else {
                continue
            }
            if let stamp = localEntry.stamp,
               let cached = verifiedThumbnails[path],
               cached.stamp == stamp,
               cached.sha256 == sha {
                continue
            }
            if let backoff = thumbnailRetryAfter[path],
               backoff.sha256 == sha,
               now < backoff.nextAttempt {
                continue
            }
            autoreleasepool {
                guard let stubURL = try? mirror.placeholderDestination(for: path),
                      FileManager.default.fileExists(atPath: stubURL.path) else {
                    return
                }
                if FinderDecoration.hasThumbnailState(forSha: sha, at: stubURL) {
                    if let stamp = localEntry.stamp {
                        verifiedThumbnails[path] = (stamp: stamp, sha256: sha)
                    }
                    thumbnailRetryAfter.removeValue(forKey: path)
                } else {
                    candidates.append((item, sha, stubURL))
                }
            }
        }
        guard !candidates.isEmpty else {
            pendingThumbnailBackfill = false
            return
        }

        let batchLimit = 64
        let hasMore = candidates.count > batchLimit
        let batch = Array(candidates.prefix(batchLimit))
        let queue = DispatchQueue(label: "com.taildrive.thumbnails", attributes: .concurrent)
        let limitSem = DispatchSemaphore(value: 4)
        let group = DispatchGroup()
        let resultLock = NSLock()
        var progressedCount = 0
        var updatedStamps: [(path: String, sha256: String, stamp: FileStamp?)] = []
        var failedPaths: [(path: String, sha256: String)] = []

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
                autoreleasepool {
                    do {
                        let jpeg = try client.fetchThumbnail(path: entry.item.path, size: 512)
                        if !jpeg.isEmpty {
                            FinderDecoration.writeThumbnail(jpeg, sha256: entry.sha256, at: entry.stubURL)
                        } else {
                            FinderDecoration.markThumbnailUnavailable(sha256: entry.sha256, at: entry.stubURL)
                        }
                        var status = stat()
                        let stamp = lstat(entry.stubURL.path, &status) == 0 ? FileStamp(status) : nil
                        resultLock.withLock {
                            progressedCount += 1
                            updatedStamps.append((entry.item.path, entry.sha256, stamp))
                        }
                    } catch FfiError.Http(415, _, _, _) {
                        FinderDecoration.markThumbnailUnavailable(sha256: entry.sha256, at: entry.stubURL)
                        var status = stat()
                        let stamp = lstat(entry.stubURL.path, &status) == 0 ? FileStamp(status) : nil
                        resultLock.withLock {
                            progressedCount += 1
                            updatedStamps.append((entry.item.path, entry.sha256, stamp))
                        }
                    } catch FfiError.Http(404, _, _, _) {
                        // File was removed remotely; ignore until next reconciliation.
                    } catch {
                        // Transient error or unsupported server: back off so we never spin-loop.
                        resultLock.withLock {
                            failedPaths.append((entry.item.path, entry.sha256))
                        }
                    }
                }
            }
        }
        group.wait()

        let finishedAt = ProcessInfo.processInfo.systemUptime
        for updated in updatedStamps {
            thumbnailRetryAfter.removeValue(forKey: updated.path)
            if let stamp = updated.stamp {
                verifiedThumbnails[updated.path] = (stamp: stamp, sha256: updated.sha256)
                verifiedPlaceholders[updated.path] = stamp
            } else {
                verifiedThumbnails.removeValue(forKey: updated.path)
            }
        }
        for failed in failedPaths {
            let prev = thumbnailRetryAfter[failed.path]
            let attempts = (prev?.sha256 == failed.sha256 ? (prev?.attempts ?? 0) : 0) + 1
            let idx = min(attempts - 1, Self.thumbnailFailureBackoffSeconds.count - 1)
            let delay = Self.thumbnailFailureBackoffSeconds[idx]
            thumbnailRetryAfter[failed.path] = (
                sha256: failed.sha256,
                attempts: attempts,
                nextAttempt: finishedAt + delay
            )
        }

        if hasMore && progressedCount > 0 && control.permits() {
            pendingThumbnailBackfill = true
            deliver(.rescan)
        } else {
            pendingThumbnailBackfill = false
        }
    }

    /// Hydrates a single online-only `.taildrive` placeholder on demand and returns the
    /// real local file URL ready to open in macOS. Thread-safe for concurrent hydration of
    /// distinct paths while coalescing duplicate requests for the exact same path.
    func hydrate(path rawPath: String, deliver: @escaping (SyncUpdate) -> Void) throws -> URL {
        let safeDeliver: (SyncUpdate) -> Void = { [weak self] update in
            guard let self else { return }
            self.emit(update, via: deliver)
        }
        let path = try TailDriveFFI.normalizeDrivePath(raw: rawPath)
        let target = try mirror.destination(for: path)
        let files = FileManager.default

        hydrationCondition.lock()
        while inFlightHydrations.contains(path) {
            hydrationCondition.wait()
        }
        inFlightHydrations.insert(path)
        hydrationCondition.unlock()
        defer {
            hydrationCondition.lock()
            inFlightHydrations.remove(path)
            hydrationCondition.broadcast()
            hydrationCondition.unlock()
        }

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

        do {
            try downloadAndInstall(item: item, expected: expected, ignorePaused: true, deliver: safeDeliver)
        } catch {
            // The caller reports the error. Clear the transfer row and any cancellation block.
            safeDeliver(.finished(path))
            throw error
        }
        let recent = try stateLock.withLock {
            if item.syncMode == .onlineOnly {
                checkpoint.hydratedPaths.insert(path)
                checkpoint.hydratedAt[path] = Date()
            }
            checkpoint.record(item)
            checkpoint.touch(path)
            checkpointDirty = true
            try saveIfDirtyLocked(force: true)
            return checkpoint.recent
        }
        safeDeliver(.finished(path))
        safeDeliver(.recent(recent))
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
        try stateLock.withLock {
            cachedRemoteSnapshot = nil
            cachedRemoteChangeSeq = nil
            // The user's own choice replaces a mode change that is still waiting.
            if checkpoint.pendingOnlineOnly.remove(response.item.path) != nil { checkpointDirty = true }
            if mode == .onlineOnly, checkpoint.clearHydrated(under: response.item.path) {
                checkpointDirty = true
                try saveIfDirtyLocked(force: true)
            }
        }
        return response
    }

    func freeLocalCopies(under path: String) throws {
        try stateLock.withLock {
            if checkpoint.clearHydrated(under: path) {
                checkpointDirty = true
                try saveIfDirtyLocked(force: true)
            }
        }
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
        item.syncMode == .offline || stateLock.withLock { checkpoint.hydratedPaths.contains(item.path) }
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

    private func fetchRemoteSnapshot() throws -> (items: [String: FileItem], changeSeq: UInt64?) {
        let tryTree = stateLock.withLock { treeEndpointSupported }
        if tryTree {
            do {
                return try fetchRemoteTreeSnapshot()
            } catch FfiError.Http(404, _, _, _) {
                stateLock.withLock { treeEndpointSupported = false }
            }
        }
        return (items: try remoteSnapshot(), changeSeq: nil)
    }

    private func fetchRemoteTreeSnapshot() throws -> (items: [String: FileItem], changeSeq: UInt64?) {
        var items: [String: FileItem] = [:]
        var cursor: String?
        var firstChangeSeq: UInt64?
        var consistent = true

        repeat {
            guard control.permits() else { throw FfiError.Cancelled }
            let page = try client.listTree(cursor: cursor, limit: 5000)
            if let first = firstChangeSeq {
                if page.changeSeq != first { consistent = false }
            } else {
                firstChangeSeq = page.changeSeq
            }
            items.reserveCapacity(items.count + page.items.count)
            for item in page.items where item.name != ".DS_Store" {
                items[item.path] = item
            }
            cursor = page.nextCursor
        } while cursor != nil

        return (items: items, changeSeq: consistent ? firstChangeSeq : nil)
    }

    private func remoteSnapshot() throws -> [String: FileItem] {
        let cond = NSCondition()
        var pending = [""]
        var active = 0
        var items: [String: FileItem] = [:]
        var firstError: Error?

        let workerCount = 4
        let queue = DispatchQueue(label: "com.taildrive.macos.snapshot", qos: .utility, attributes: .concurrent)
        let group = DispatchGroup()

        for _ in 0..<workerCount {
            group.enter()
            queue.async { [client, control] in
                defer { group.leave() }
                while true {
                    cond.lock()
                    while pending.isEmpty && active > 0 && firstError == nil {
                        cond.wait()
                    }
                    if firstError != nil || pending.isEmpty {
                        cond.unlock()
                        return
                    }
                    let folder = pending.removeLast()
                    active += 1
                    cond.unlock()

                    do {
                        var folderItems: [FileItem] = []
                        var discoveredFolders: [String] = []
                        var cursor: String?
                        repeat {
                            guard control.permits() else { throw FfiError.Cancelled }
                            let page = try client.listFiles(path: folder, cursor: cursor, limit: 1000)
                            for item in page.items where item.name != ".DS_Store" {
                                folderItems.append(item)
                                if item.kind == .folder { discoveredFolders.append(item.path) }
                            }
                            cursor = page.nextCursor
                        } while cursor != nil

                        cond.lock()
                        for item in folderItems { items[item.path] = item }
                        pending.append(contentsOf: discoveredFolders)
                        active -= 1
                        cond.broadcast()
                        cond.unlock()
                    } catch {
                        cond.lock()
                        if firstError == nil { firstError = error }
                        active -= 1
                        cond.broadcast()
                        cond.unlock()
                        return
                    }
                }
            }
        }
        group.wait()
        if let firstError { throw firstError }
        return items
    }

    private func runSingleSerialAction(
        _ action: SyncAction,
        state: SyncCycleState,
        deliver: @escaping (SyncUpdate) -> Void
    ) throws {
        let path = action.path
        guard control.permits(path), !hasAncestor(path, in: state.unavailable) else {
            state.unavailable.insert(path)
            return
        }
        let target = try mirror.destination(for: path)
        do {
            var shouldRescan = false
            let recent: [String] = try stateLock.withLock {
                switch action {
                case .createLocalFolder:
                    try mirror.validate(target, expected: nil, path: path)
                    try FileManager.default.createDirectory(at: target, withIntermediateDirectories: false)
                    state.local[path] = LocalEntry(kind: .folder, size: 0, sha256: nil, materialization: .full)
                    if checkpoint.folders.insert(path).inserted { checkpointDirty = true }
                case .conflict:
                    guard let localEntry = state.local[path] else { throw SyncError.changed(path) }
                    try saveConflictLocked(path: path, local: localEntry, remote: state.remote)
                    checkpointDirty = true
                    shouldRescan = true
                default:
                    break
                }
                try saveIfDirtyLocked(force: false)
                return checkpoint.recent
            }
            if shouldRescan { deliver(.rescan) }
            deliver(.finished(path))
            deliver(.recent(recent))
        } catch SyncError.changed {
            state.unavailable.insert(path)
            deliver(.finished(path))
        } catch FfiError.Cancelled {
            state.unavailable.insert(path)
        } catch {
            state.unavailable.insert(path)
            deliver(.blocked(path, error, action.transferDirection))
            if let ffi = error as? FfiError, case .Transport = ffi { throw ffi }
        }
    }

    private func runParallelRemoteFolderWave(
        _ actions: [SyncAction],
        state: SyncCycleState,
        deliver: @escaping (SyncUpdate) -> Void
    ) throws {
        guard !actions.isEmpty else { return }
        let queue = DispatchQueue(label: "com.taildrive.macos.mkdir", qos: .utility, attributes: .concurrent)
        let sem = DispatchSemaphore(value: maxConcurrentUploads)
        let group = DispatchGroup()

        for action in actions {
            let path = action.path
            let canStart: LocalEntry? = stateLock.withLock {
                guard state.transportError == nil,
                      control.permits(),
                      control.permits(path),
                      !hasAncestor(path, in: state.unavailable),
                      let entry = state.local[path] else {
                    state.unavailable.insert(path)
                    return nil
                }
                return entry
            }
            guard let localEntry = canStart else { continue }

            sem.wait()
            group.enter()
            queue.async { [self] in
                defer {
                    sem.signal()
                    group.leave()
                }
                if stateLock.withLock({ state.transportError != nil }) || !control.permits(path) {
                    markUnavailable(path, in: state)
                    return
                }
                do {
                    let target = try mirror.destination(for: path)
                    try mirror.validate(target, expected: localEntry, path: path)
                    let created = try client.createFolder(path: path)
                    let recent = try stateLock.withLock {
                        state.didMutateRemote = true
                        state.remote[path] = created
                        if checkpoint.folders.insert(path).inserted { checkpointDirty = true }
                        try saveIfDirtyLocked(force: false)
                        return checkpoint.recent
                    }
                    deliver(.finished(path))
                    deliver(.recent(recent))
                } catch SyncError.changed {
                    markUnavailable(path, in: state)
                    deliver(.finished(path))
                } catch FfiError.Cancelled {
                    markUnavailable(path, in: state)
                } catch {
                    stateLock.withLock {
                        state.unavailable.insert(path)
                        if let ffi = error as? FfiError, case .Transport = ffi, state.transportError == nil {
                            state.transportError = ffi
                        }
                    }
                    deliver(.blocked(path, error, .upload))
                }
            }
        }
        group.wait()
        if let transport = stateLock.withLock({ state.transportError }) {
            throw transport
        }
    }

    /// The baseline describes one particular folder. If that folder is empty or another one took its
    /// place, forget the baseline, so everything is restored from the cloud and nothing is deleted.
    /// Returns what to tell the user if that brings back anything.
    private func restoreFromCloudIfFolderChanged(
        local: [String: LocalEntry], remote: [String: FileItem]
    ) -> String? {
        let known = Set(checkpoint.files.keys).union(checkpoint.folders)
        let returning = forgotMissingFolder
            ? !remote.isEmpty
            : known.contains { local[$0] == nil && remote[$0] != nil }
        defer {
            rootWentMissing = false
            forgotMissingFolder = false
        }
        var notice: String?
        if returning {
            notice = mirror.isEmpty
                ? "The sync folder was empty, so TailDrive is restoring it from the cloud. To delete everything, use TailDrive on the web."
                : "TailDrive cannot tell whether you deleted the missing files, so it is restoring them from the cloud."
        }
        let isBaselineFolder = checkpoint.folder == mirror.identity
        if mirror.isEmpty || (checkpoint.folder != nil && !isBaselineFolder) {
            guard checkpoint != Checkpoint(folder: mirror.identity) else { return notice }
            checkpoint = Checkpoint()
        } else if rootWentMissing || !isBaselineFolder {
            // The same folder came back, or the baseline predates folder identities. The files that are
            // here still match it, but what is missing may not have been removed by the user.
            checkpoint.files = checkpoint.files.filter { local[$0.key] != nil }
            checkpoint.folders = checkpoint.folders.filter { local[$0] != nil }
            checkpoint.sentUploads = checkpoint.sentUploads.filter { local[$0.key] != nil }
        } else {
            return forgotMissingFolder ? notice : nil
        }
        checkpoint.folder = mirror.identity
        checkpointDirty = true
        return notice
    }

    /// A cancelled upload may have been saved. Then the baseline is that version, whatever the user
    /// did with the file since.
    private func recordSentUploads(remote: [String: FileItem]) {
        let now = Date()
        for (path, uploads) in checkpoint.sentUploads {
            if let item = remote[path],
               checkpoint.recordIfSent(item, now: now) || checkpoint.forgetIfReverted(item, now: now) {
                checkpointDirty = true
                continue
            }
            let open = uploads.filter { $0.mayStillBeSaved(at: now) }
            if open.count != uploads.count {
                checkpoint.sentUploads[path] = open.isEmpty ? nil : open
                checkpointDirty = true
            }
        }
    }

    /// Whether the server may have saved an upload that ended with `error`. The core sends the request
    /// that saves the file once, so an answer from the server settles it, including 409 and 404. A 5xx
    /// can follow the save or come from a proxy, except 507, which the server sends instead of saving.
    private static func mayHaveSaved(_ error: Error) -> Bool {
        switch error as? FfiError {
        case .Http(let status, _, _, _): return status == 408 || (status >= 500 && status != 507)
        case .Io, .Integrity, .InvalidPath, .Configuration: return false
        case .Transport, .Cancelled, nil: return true
        }
    }

    /// Sends a file and remembers its content while it is unknown whether the server saved it.
    private func upload(
        _ file: URL, sha256: String, to path: String, ifMatch: String?, deliver: @escaping (SyncUpdate) -> Void
    ) throws -> UploadResult {
        func update<T>(_ change: (inout Checkpoint) -> T) -> T {
            stateLock.withLock {
                let result = change(&checkpoint)
                checkpointDirty = true
                try? saveIfDirtyLocked(force: false)
                return result
            }
        }
        let earlier = update { $0.noteSent(sha256, to: path) }
        do {
            return try client.uploadWithProgress(
                remotePath: path, localFilePath: file.path, ifMatch: ifMatch,
                observer: ProgressReporter(path: path, direction: .upload, control: control, deliver: deliver)
            )
        } catch {
            if Self.mayHaveSaved(error) {
                update { _ = $0.noteSent(sha256, to: path) }
            } else {
                update { $0.noteRefused(sha256, to: path, earlier: earlier) }
            }
            throw error
        }
    }

    /// Call after `control.setRunning(false)`, before the app exits. A stopped upload may take some
    /// seconds to find out whether the server saved the file, and that result must reach the disk.
    func finishUploads(timeout: TimeInterval) {
        _ = uploadsInFlight.wait(timeout: .now() + timeout)
        stateLock.withLock { try? saveIfDirtyLocked(force: true) }
    }

    /// Returns the lost items whose cloud copy must stay, because this scan does not prove that the
    /// user removed them. An unexplained item may be any of them under a new name. An item is lost if
    /// it is missing, or if another file took the place of its placeholder.
    private func holdUnprovenRemovals(state: SyncCycleState) -> Set<String> {
        stateLock.withLock {
            let lost = Set(checkpoint.files.keys).union(checkpoint.folders).filter { path in
                guard let entry = state.local[path] else { return true }
                return (entry.materialization == .full || state.moved[path] != nil)
                    && state.remote[path]?.syncMode == .onlineOnly
                    && checkpoint.files[path].map { $0.sha256 != entry.sha256 } ?? false
                    && !checkpoint.hydratedPaths.contains(path)
            }
            var known: [String: Data] = [:]
            var heldBy: [String: Set<String>] = [:]
            for (path, item) in state.unexplained {
                let isUnchanged = item.fingerprint != nil && item.fingerprint == checkpoint.unexplained[path]
                // An item that has not changed since an earlier scan cannot hold what went missing after it.
                let held = isUnchanged ? checkpoint.heldBy[path]?.intersection(lost) ?? [] : lost
                if !held.isEmpty { heldBy[path] = held }
                // If something moved during the scan, it may be in this fingerprint and in the listing of
                // its old folder. Then this scan is no proof for the next one.
                if isUnchanged || !mirror.unsettled { known[path] = item.fingerprint }
            }
            if known != checkpoint.unexplained || heldBy != checkpoint.heldBy {
                checkpoint.unexplained = known
                checkpoint.heldBy = heldBy
                checkpointDirty = true
            }
            return mirror.unsettled ? lost : heldBy.values.reduce(into: []) { $0.formUnion($1) }
        }
    }

    /// Adds the folders around each path.
    private func withFolders(_ paths: Set<String>) -> Set<String> {
        var result = paths
        for path in paths {
            var parent = path[...]
            while let slash = parent.lastIndex(of: "/") {
                parent = parent[..<slash]
                guard result.insert(String(parent)).inserted else { break }
            }
        }
        return result
    }

    private func reportSkips(
        _ skippedPaths: Set<String>, state: SyncCycleState, withheld: Set<String>, deliver: (SyncUpdate) -> Void
    ) {
        for path in reportedSkips.subtracting(skippedPaths) {
            control.unblock(path)
            deliver(.finished(path))
        }
        for path in skippedPaths.sorted() {
            guard let item = state.unexplained[path] else {
                deliver(.blocked(path, SyncError.message("Sync cannot follow the symbolic link at \(path)."), .upload))
                continue
            }
            let held = stateLock.withLock { checkpoint.heldBy[path] } ?? []
            let error = !withheld.isDisjoint(with: withFolders(held))
                ? SyncError.message(
                    "\(item.error.localizedDescription) Items you deleted or replaced stay in the cloud until this is fixed."
                )
                : item.error
            deliver(.blocked(path, error, .upload))
        }
        reportedSkips = skippedPaths
    }

    /// Reconciles placeholders that do not match their path before planning, so none of them is
    /// mistaken for an empty user file or makes its cloud copy look deleted.
    private func prepareDisplacedPlaceholders(state: SyncCycleState, deliver: (SyncUpdate) -> Void) {
        for (path, actual) in mirror.damaged {
            // A synced file of the user's that happens to have this name.
            guard state.remote[actual] == nil, let empty = state.local.removeValue(forKey: actual) else { continue }
            guard state.local[path] == nil, let item = state.remote[path], item.kind == .file else {
                state.unexplained[actual] = UnexplainedItem(
                    error: SyncError.message("This placeholder lost the name of its cloud file."),
                    fingerprint: empty.stamp.map(LocalMirror.fingerprint)
                )
                continue
            }
            do {
                try mirror.repairPlaceholder(for: item, server: serverURL)
                state.local[path] = LocalEntry(
                    kind: .file, size: item.sizeBytes, sha256: item.sha256, materialization: .placeholder
                )
            } catch {
                state.unavailable.formUnion([path, actual])
            }
        }
        for (path, moved) in mirror.moved {
            do {
                if state.local[path] != nil {
                    // A real item already has this name. Keep both and follow the placeholder next time.
                    state.unavailable.insert(moved.source)
                    try mirror.setAside(moved, at: path, occupiedRemotePaths: Set(state.remote.keys))
                    deliver(.rescan)
                } else if let item = state.remote[path], item.kind == .file, item.sha256 == moved.stub.sha256 {
                    // The content is already here, for example after quitting mid-move.
                    try mirror.adopt(moved, as: item, server: serverURL)
                    state.local[path] = LocalEntry(
                        kind: .file, size: item.sizeBytes, sha256: item.sha256, materialization: .placeholder
                    )
                } else {
                    state.local[path] = moved.entry
                    state.moved[path] = moved
                }
            } catch {
                state.unavailable.formUnion([path, moved.source])
            }
        }
    }

    /// Copies cloud content to the new path of each moved placeholder. The planner then deletes the
    /// old path only if the user really moved it. A failure keeps the old path untouched.
    /// Returns uploads for content that had to be brought back to disk first.
    private func relocateMovedPlaceholders(
        _ paths: [String],
        newFolders: Set<String>,
        state: SyncCycleState,
        deliver: @escaping (SyncUpdate) -> Void
    ) throws -> [SyncAction] {
        restoreOnlineOnlyMode(for: paths, newFolders: newFolders, state: state)
        guard !paths.isEmpty else { return [] }
        // Swapped or chained names overwrite each other's source, so those go through local disk.
        let targets = Set(paths)
        let needsLocalCopy = Set(paths.filter { state.moved[$0].map { targets.contains($0.source) } ?? false })

        for wave in [paths.filter(needsLocalCopy.contains), paths.filter { !needsLocalCopy.contains($0) }] {
            let queue = DispatchQueue(label: "com.taildrive.macos.relocate", qos: .utility, attributes: .concurrent)
            let sem = DispatchSemaphore(value: maxConcurrentDownloads)
            let group = DispatchGroup()
            for path in wave {
                guard let moved = state.moved[path] else { continue }
                sem.wait()
                group.enter()
                queue.async { [self] in
                    defer {
                        sem.signal()
                        group.leave()
                    }
                    do {
                        try relocate(
                            moved, to: path, keepLocal: needsLocalCopy.contains(path), state: state, deliver: deliver
                        )
                        deliver(.finished(path))
                    } catch {
                        stateLock.withLock {
                            state.unavailable.formUnion([path, moved.source])
                            if let ffi = error as? FfiError, case .Transport = ffi, state.transportError == nil {
                                state.transportError = ffi
                            }
                        }
                        switch error {
                        case SyncError.changed: deliver(.finished(path))
                        case FfiError.Cancelled: break
                        default: deliver(.blocked(path, error, .upload))
                        }
                    }
                }
            }
            group.wait()
            if let transport = stateLock.withLock({ state.transportError }) { throw transport }
        }
        return needsLocalCopy.filter { !state.unavailable.contains($0) }.sorted().map { .upload(path: $0) }
    }

    /// A renamed online-only folder arrives as a new folder. Carry its mode over before filling it.
    /// A failed request is repeated in later cycles, because the folder is new only once.
    private func restoreOnlineOnlyMode(for paths: [String], newFolders: Set<String>, state: SyncCycleState) {
        var wanted = stateLock.withLock { checkpoint.pendingOnlineOnly }
            .filter { state.remote[$0]?.kind == .folder && state.local[$0]?.kind == .folder }
        for path in paths {
            guard let source = state.moved[path]?.source else { continue }
            var old = source.split(separator: "/").dropLast()
            var new = path.split(separator: "/").dropLast()
            while !old.isEmpty, !new.isEmpty {
                let folder = new.joined(separator: "/")
                let origin = old.joined(separator: "/")
                if newFolders.contains(folder), !state.unavailable.contains(folder), state.local[origin] == nil,
                   let item = state.remote[origin], item.syncMode == .onlineOnly, !item.syncModeInherited {
                    wanted.insert(folder)
                }
                guard old.last == new.last else { break }
                old.removeLast()
                new.removeLast()
            }
        }
        var failed: Set<String> = []
        for folder in wanted.sorted() {
            do {
                state.remote[folder] = try changeSyncMode(folder, .onlineOnly)
                state.didMutateRemote = true
            } catch {
                // Without the mode everything inside would download, so the folder waits.
                failed.insert(folder)
            }
        }
        state.unavailable.formUnion(failed)
        stateLock.withLock {
            if checkpoint.pendingOnlineOnly != failed {
                checkpoint.pendingOnlineOnly = failed
                checkpointDirty = true
            }
        }
    }

    private func relocate(
        _ moved: MovedPlaceholder,
        to path: String,
        keepLocal: Bool,
        state: SyncCycleState,
        deliver: @escaping (SyncUpdate) -> Void
    ) throws {
        uploadsInFlight.enter()
        defer { uploadsInFlight.leave() }
        let (origin, existing, ready) = stateLock.withLock {
            (state.remote[moved.source], state.remote[path],
             state.transportError == nil && control.permits(path) && !state.unavailable.contains(path)
                 && !hasAncestor(path, in: state.unavailable))
        }
        guard ready else { throw FfiError.Cancelled }
        guard let origin, origin.kind == .file, let hash = origin.sha256 else {
            throw SyncError.message("The cloud copy of \(moved.source) no longer exists.")
        }
        let baseline = stateLock.withLock { checkpoint.files[path]?.sha256 }
        if let existing, existing.kind == .file, existing.sha256 == hash {
            // Another device already stored the same content under the new name.
            try mirror.adopt(moved, as: existing, server: serverURL)
            stateLock.withLock {
                state.local[path] = LocalEntry(
                    kind: .file, size: existing.sizeBytes, sha256: hash, materialization: .placeholder
                )
                if checkpoint.record(existing) { checkpointDirty = true }
            }
            return
        }
        if let existing, existing.kind != .file || existing.sha256 != baseline {
            // Someone else's content is at the new name. Use a conflict name and retry.
            let occupied = try stateLock.withLock { () -> Set<String> in
                try forgetBeforeMoveLocked(path, isFolder: false)
                return Set(state.remote.keys)
            }
            try mirror.setAside(moved, at: path, occupiedRemotePaths: occupied)
            deliver(.rescan)
            throw SyncError.changed(path)
        }

        let files = FileManager.default
        let work = try files.url(
            for: .itemReplacementDirectory, in: .userDomainMask, appropriateFor: mirror.root, create: true
        )
        defer { try? files.removeItem(at: work) }
        let staged = work.appendingPathComponent("content")
        try client.downloadWithProgress(
            remotePath: moved.source, destLocalPath: staged.path,
            observer: ProgressReporter(path: path, direction: .download, control: control, deliver: deliver)
        )
        guard try TailDriveFFI.hashFileSha256(localPath: staged.path) == hash else { throw SyncError.changed(path) }

        if keepLocal {
            try mirror.materialize(moved, from: staged, at: path)
            stateLock.withLock {
                state.local[path] = LocalEntry(kind: .file, size: origin.sizeBytes, sha256: hash)
            }
            return
        }

        let result: UploadResult
        do {
            // Replaces only the version from the snapshot, or creates the file if there was none.
            result = try upload(staged, sha256: hash, to: path, ifMatch: existing?.etag, deliver: deliver)
        } catch let error as FfiError {
            guard let message = Self.lostRace(error) else { throw error }
            guard try remoteItem(path)?.etag != existing?.etag else { throw retryLater(message) }
            // Another device wrote to the new path first. The next cycle moves the placeholder to a
            // conflict name, or adopts the file if it has the same content.
            deliver(.rescan)
            throw SyncError.changed(path)
        }
        var item = result.item
        stateLock.withLock {
            state.didMutateRemote = true
            state.quota = result.quota
            state.remote[path] = item
        }
        if origin.syncMode == .onlineOnly, !origin.syncModeInherited, item.syncMode != .onlineOnly {
            item = try client.setSyncMode(path: path, syncMode: .onlineOnly).item
        }
        // The old path may go only while the new one holds this content.
        guard item.sha256 == hash else { throw SyncError.changed(path) }
        try mirror.adopt(moved, as: item, server: serverURL)
        try stateLock.withLock {
            state.remote[path] = item
            state.local[path] = LocalEntry(
                kind: .file, size: item.sizeBytes, sha256: item.sha256, materialization: .placeholder
            )
            checkpoint.record(item)
            checkpointDirty = true
            try saveIfDirtyLocked(force: false)
        }
    }

    private func runFullDuplexTransferWave(
        uploads: [SyncAction],
        downloads: [SyncAction],
        state: SyncCycleState,
        deliver: @escaping (SyncUpdate) -> Void
    ) throws {
        // Materialize online-only `.taildrive` placeholders immediately (zero network I/O).
        var networkDownloads: [SyncAction] = []
        for action in downloads {
            let path = action.path
            guard control.permits() else { return }
            let blocked = stateLock.withLock {
                !control.permits(path) || hasAncestor(path, in: state.unavailable)
            }
            if blocked {
                markUnavailable(path, in: state)
                continue
            }
            guard let item = state.remote[path], let hash = item.sha256 else {
                markUnavailable(path, in: state)
                deliver(.finished(path))
                continue
            }
            if shouldMaterialize(item) {
                networkDownloads.append(action)
            } else {
                do {
                    let expected = state.local[path]
                    try autoreleasepool {
                        try mirror.writePlaceholder(for: item, server: serverURL, expected: expected)
                    }
                    verifiedPlaceholders.removeValue(forKey: path)
                    verifiedThumbnails.removeValue(forKey: path)
                    let recent = try stateLock.withLock {
                        state.local[path] = LocalEntry(
                            kind: .file, size: item.sizeBytes, sha256: hash, materialization: .placeholder
                        )
                        if checkpoint.record(item) { checkpointDirty = true }
                        if checkpoint.touch(path) { checkpointDirty = true }
                        try saveIfDirtyLocked(force: false)
                        return checkpoint.recent
                    }
                    deliver(.finished(path))
                    deliver(.recent(recent))
                } catch SyncError.changed {
                    markUnavailable(path, in: state)
                    deliver(.finished(path))
                } catch {
                    markUnavailable(path, in: state)
                    deliver(.blocked(path, error, .download))
                }
            }
        }

        var networkUploads: [SyncAction] = []
        for action in uploads {
            let path = action.path
            let blocked = stateLock.withLock {
                !control.permits(path) || state.unavailable.contains(path)
                    || hasAncestor(path, in: state.unavailable)
            }
            if blocked {
                markUnavailable(path, in: state)
            } else {
                networkUploads.append(action)
            }
        }

        guard !networkUploads.isEmpty || !networkDownloads.isEmpty else { return }

        let transferQueue = DispatchQueue(
            label: "com.taildrive.macos.transfers", qos: .utility, attributes: .concurrent
        )
        let group = DispatchGroup()

        // Launch upload and download dispatchers simultaneously so neither direction ever waits
        // behind the other (true full-duplex parallel uploading and downloading).
        if !networkUploads.isEmpty {
            group.enter()
            transferQueue.async { [self] in
                defer { group.leave() }
                let sem = DispatchSemaphore(value: maxConcurrentUploads)
                let uploadGroup = DispatchGroup()
                for action in networkUploads {
                    if stateLock.withLock({ state.transportError != nil }) || !control.permits() { break }
                    sem.wait()
                    uploadGroup.enter()
                    transferQueue.async { [self] in
                        defer {
                            sem.signal()
                            uploadGroup.leave()
                        }
                        executeUploadAction(path: action.path, state: state, deliver: deliver)
                    }
                }
                uploadGroup.wait()
            }
        }

        if !networkDownloads.isEmpty {
            group.enter()
            transferQueue.async { [self] in
                defer { group.leave() }
                let sem = DispatchSemaphore(value: maxConcurrentDownloads)
                let downloadGroup = DispatchGroup()
                for action in networkDownloads {
                    if stateLock.withLock({ state.transportError != nil }) || !control.permits() { break }
                    sem.wait()
                    downloadGroup.enter()
                    transferQueue.async { [self] in
                        defer {
                            sem.signal()
                            downloadGroup.leave()
                        }
                        executeDownloadAction(path: action.path, state: state, deliver: deliver)
                    }
                }
                downloadGroup.wait()
            }
        }

        group.wait()
        if let transport = stateLock.withLock({ state.transportError }) {
            throw transport
        }
    }

    private func executeUploadAction(
        path: String,
        state: SyncCycleState,
        deliver: @escaping (SyncUpdate) -> Void
    ) {
        uploadsInFlight.enter()
        defer { uploadsInFlight.leave() }
        var reservedGrowth: UInt64 = 0
        defer {
            if reservedGrowth > 0 {
                stateLock.withLock {
                    state.reservedUploadGrowth = state.reservedUploadGrowth >= reservedGrowth
                        ? state.reservedUploadGrowth - reservedGrowth
                        : 0
                }
            }
        }

        do {
            let prep: (localEntry: LocalEntry, current: FileItem?, etag: String?)? = try stateLock.withLock {
                guard state.transportError == nil, control.permits(), control.permits(path) else {
                    state.unavailable.insert(path)
                    return nil
                }
                guard let localEntry = state.local[path], localEntry.materialization == .full else {
                    throw SyncError.changed(path)
                }
                let current = state.remote[path]
                let etag = current?.etag
                if current != nil && etag == nil {
                    throw SyncError.message("Missing server version for \(path).")
                }
                let oldSize = current?.sizeBytes ?? 0
                let growth = localEntry.size > oldSize ? localEntry.size - oldSize : 0
                let available = state.quota.remainingBytes > state.reservedUploadGrowth
                    ? state.quota.remainingBytes - state.reservedUploadGrowth
                    : 0
                if growth > available {
                    throw SyncError.message("Storage limit reached.")
                }
                state.reservedUploadGrowth += growth
                reservedGrowth = growth
                return (localEntry, current, etag)
            }
            guard let (localEntry, current, etag) = prep else { return }

            let target = try mirror.destination(for: path)
            do {
                try mirror.validate(target, expected: localEntry, path: path)
            } catch SyncError.changed where FileManager.default.fileExists(atPath: target.path) {
                // The path is not blocked, so the next scan may upload the new version at once.
                markUnavailable(path, in: state)
                deliver(.transfer(Transfer(
                    path: path, progress: nil, bytesPerSecond: 0, state: .stillChanging, direction: .upload
                )))
                return
            }
            if current == nil, try remoteItem(path) != nil { throw SyncError.changed(path) }

            guard let hash = localEntry.sha256 else { throw SyncError.changed(path) }
            do {
                let result = try upload(target, sha256: hash, to: path, ifMatch: etag, deliver: deliver)
                let (newQuota, recent) = try stateLock.withLock { () -> (QuotaInfo, [String]) in
                    if reservedGrowth > 0 {
                        state.reservedUploadGrowth = state.reservedUploadGrowth >= reservedGrowth
                            ? state.reservedUploadGrowth - reservedGrowth
                            : 0
                        reservedGrowth = 0
                    }
                    state.didMutateRemote = true
                    state.quota = result.quota
                    state.remote[path] = result.item
                    if checkpoint.record(result.item) { checkpointDirty = true }
                    if checkpoint.touch(path) { checkpointDirty = true }
                    try saveIfDirtyLocked(force: false)
                    return (result.quota, checkpoint.recent)
                }
                deliver(.quota(newQuota))
                deliver(.finished(path))
                deliver(.recent(recent))
            } catch let error as FfiError {
                guard let message = Self.lostRace(error) else { throw error }
                let winner = try remoteItem(path)
                if etag == nil ? winner == nil : winner?.etag == etag { throw retryLater(message) }
                // An earlier upload from this Mac that seemed cancelled. The next cycle replaces it.
                if let winner, stateLock.withLock({ checkpoint.recordIfSent(winner) }) {
                    stateLock.withLock { checkpointDirty = true }
                    deliver(.rescan)
                    throw SyncError.changed(path)
                }
                // Deleted, or the same content. The next cycle uploads or records it.
                if winner == nil || winner?.sha256 == localEntry.sha256 {
                    deliver(.rescan)
                    throw SyncError.changed(path)
                }
                let recent = try stateLock.withLock { () -> [String] in
                    state.didMutateRemote = true
                    try saveConflictLocked(path: path, local: localEntry, remote: state.remote)
                    checkpointDirty = true
                    try saveIfDirtyLocked(force: true)
                    return checkpoint.recent
                }
                deliver(.rescan)
                deliver(.finished(path))
                deliver(.recent(recent))
            }
        } catch SyncError.changed {
            markUnavailable(path, in: state)
            deliver(.finished(path))
        } catch FfiError.Cancelled {
            markUnavailable(path, in: state)
        } catch {
            stateLock.withLock {
                state.unavailable.insert(path)
                if let ffi = error as? FfiError, case .Transport = ffi, state.transportError == nil {
                    state.transportError = ffi
                }
            }
            deliver(.blocked(path, error, .upload))
        }
    }

    private func executeDownloadAction(
        path: String,
        state: SyncCycleState,
        deliver: @escaping (SyncUpdate) -> Void
    ) {
        do {
            let prep: (item: FileItem, hash: String, expected: LocalEntry?)? = try stateLock.withLock {
                guard state.transportError == nil, control.permits(), control.permits(path) else {
                    state.unavailable.insert(path)
                    return nil
                }
                guard let item = state.remote[path], let hash = item.sha256 else {
                    throw SyncError.changed(path)
                }
                return (item, hash, state.local[path])
            }
            guard let (item, hash, expected) = prep else { return }

            let alreadyHydrating = {
                hydrationCondition.lock()
                defer { hydrationCondition.unlock() }
                return inFlightHydrations.contains(path)
            }()
            if alreadyHydrating {
                markUnavailable(path, in: state)
                return
            }

            try downloadAndInstall(item: item, expected: expected, deliver: deliver)
            let recent = try stateLock.withLock { () -> [String] in
                state.local[path] = LocalEntry(
                    kind: .file, size: item.sizeBytes, sha256: hash, materialization: .full
                )
                if checkpoint.record(item) { checkpointDirty = true }
                if checkpoint.touch(path) { checkpointDirty = true }
                try saveIfDirtyLocked(force: false)
                return checkpoint.recent
            }
            deliver(.finished(path))
            deliver(.recent(recent))
        } catch SyncError.changed {
            markUnavailable(path, in: state)
            deliver(.finished(path))
        } catch FfiError.Cancelled {
            markUnavailable(path, in: state)
        } catch {
            stateLock.withLock {
                state.unavailable.insert(path)
                if let ffi = error as? FfiError, case .Transport = ffi, state.transportError == nil {
                    state.transportError = ffi
                }
            }
            deliver(.blocked(path, error, .download))
        }
    }

    private func runDeleteWave(
        _ actions: [SyncAction],
        state: SyncCycleState,
        deliver: @escaping (SyncUpdate) -> Void
    ) throws {
        var remoteDeletes: [SyncAction] = []
        for action in actions {
            guard control.permits() else { return }
            let path = action.path
            let blocked = stateLock.withLock {
                !control.permits(path) || state.unavailable.contains(path)
                    || hasDescendant(path, in: state.unavailable)
            }
            if blocked {
                markUnavailable(path, in: state)
                continue
            }
            switch action {
            case .deleteLocal:
                do {
                    let target = try mirror.destination(for: path)
                    guard let localEntry = state.local[path] else { throw SyncError.changed(path) }
                    try mirror.delete(target, expected: localEntry, path: path)
                    let recent = try stateLock.withLock { () -> [String] in
                        state.local.removeValue(forKey: path)
                        if checkpoint.remove(path, isFolder: localEntry.kind == .folder) { checkpointDirty = true }
                        try saveIfDirtyLocked(force: false)
                        return checkpoint.recent
                    }
                    deliver(.finished(path))
                    deliver(.recent(recent))
                } catch SyncError.changed {
                    markUnavailable(path, in: state)
                    deliver(.finished(path))
                } catch {
                    markUnavailable(path, in: state)
                    deliver(.blocked(path, error, .download))
                }
            case .deleteRemote:
                remoteDeletes.append(action)
            default:
                break
            }
        }

        guard !remoteDeletes.isEmpty else { return }
        let queue = DispatchQueue(label: "com.taildrive.macos.delete", qos: .utility, attributes: .concurrent)
        let sem = DispatchSemaphore(value: maxConcurrentUploads)
        let group = DispatchGroup()

        for action in remoteDeletes {
            if stateLock.withLock({ state.transportError != nil }) || !control.permits() { break }
            let path = action.path
            sem.wait()
            group.enter()
            queue.async { [self] in
                defer {
                    sem.signal()
                    group.leave()
                }
                if stateLock.withLock({ state.transportError != nil }) || !control.permits(path) {
                    markUnavailable(path, in: state)
                    return
                }
                do {
                    guard let planned = stateLock.withLock({ state.remote[path] }) else {
                        throw SyncError.changed(path)
                    }
                    try mirror.validateAbsent(path)
                    var updatedQuota: QuotaInfo?
                    do {
                        let result = try client.deleteUnchanged(path: path, id: planned.id, etag: planned.etag)
                        updatedQuota = result.quota
                    } catch let error as FfiError {
                        if case .Http(404, "ERR_NOT_FOUND", _, _) = error {
                            // Already removed on the server.
                        } else if case .Http(409, let code, _, _) = error,
                                  code == "ERR_NOT_EMPTY" || code == "ERR_CONFLICT" {
                            // Another device added to the folder or replaced this version.
                            deliver(.rescan)
                            throw SyncError.changed(path)
                        } else {
                            throw error
                        }
                    }
                    let recent = try stateLock.withLock { () -> [String] in
                        state.didMutateRemote = true
                        if let updatedQuota { state.quota = updatedQuota }
                        state.remote.removeValue(forKey: path)
                        if checkpoint.remove(path, isFolder: planned.kind == .folder) { checkpointDirty = true }
                        try saveIfDirtyLocked(force: false)
                        return checkpoint.recent
                    }
                    if let updatedQuota { deliver(.quota(updatedQuota)) }
                    deliver(.finished(path))
                    deliver(.recent(recent))
                } catch SyncError.changed {
                    markUnavailable(path, in: state)
                    deliver(.finished(path))
                } catch FfiError.Cancelled {
                    markUnavailable(path, in: state)
                } catch {
                    stateLock.withLock {
                        state.unavailable.insert(path)
                        if let ffi = error as? FfiError, case .Transport = ffi, state.transportError == nil {
                            state.transportError = ffi
                        }
                    }
                    deliver(.blocked(path, error, .upload))
                }
            }
        }
        group.wait()
        if let transport = stateLock.withLock({ state.transportError }) {
            throw transport
        }
    }

    private func runParallelHydrationWave(
        _ items: [(item: FileItem, localEntry: LocalEntry)],
        state: SyncCycleState,
        deliver: @escaping (SyncUpdate) -> Void
    ) throws {
        let queue = DispatchQueue(label: "com.taildrive.macos.materialize", qos: .utility, attributes: .concurrent)
        let sem = DispatchSemaphore(value: maxConcurrentDownloads)
        let group = DispatchGroup()

        for entry in items {
            if stateLock.withLock({ state.transportError != nil }) || !control.permits() { break }
            let path = entry.item.path
            sem.wait()
            group.enter()
            queue.async { [self] in
                defer {
                    sem.signal()
                    group.leave()
                }
                if stateLock.withLock({ state.transportError != nil }) || !control.permits(path) {
                    markUnavailable(path, in: state)
                    return
                }
                let alreadyHydrating = {
                    hydrationCondition.lock()
                    defer { hydrationCondition.unlock() }
                    return inFlightHydrations.contains(path)
                }()
                if alreadyHydrating { return }

                do {
                    guard let remoteHash = entry.item.sha256 else { throw SyncError.changed(path) }
                    try downloadAndInstall(item: entry.item, expected: entry.localEntry, deliver: deliver)
                    try stateLock.withLock {
                        state.local[path] = LocalEntry(
                            kind: .file, size: entry.item.sizeBytes, sha256: remoteHash, materialization: .full
                        )
                        if checkpoint.record(entry.item) { checkpointDirty = true }
                        try saveIfDirtyLocked(force: false)
                    }
                    deliver(.finished(path))
                } catch SyncError.changed {
                    markUnavailable(path, in: state)
                } catch FfiError.Cancelled {
                    markUnavailable(path, in: state)
                } catch {
                    stateLock.withLock {
                        state.unavailable.insert(path)
                        if let ffi = error as? FfiError, case .Transport = ffi, state.transportError == nil {
                            state.transportError = ffi
                        }
                    }
                    deliver(.blocked(path, error, .download))
                }
            }
        }
        group.wait()
        if let transport = stateLock.withLock({ state.transportError }) {
            throw transport
        }
    }

    private func downloadAndInstall(
        item: FileItem,
        expected: LocalEntry?,
        ignorePaused: Bool = false,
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
        let observer = ProgressReporter(
            path: item.path,
            direction: .download,
            control: control,
            ignorePaused: ignorePaused,
            deliver: deliver
        )
        try client.downloadWithProgress(remotePath: item.path, destLocalPath: staged.path, observer: observer)
        let allowed = ignorePaused ? control.permitsHydration(item.path) : control.permits(item.path)
        guard allowed else { throw FfiError.Cancelled }
        guard try TailDriveFFI.hashFileSha256(localPath: staged.path) == hash else {
            throw SyncError.changed(item.path)
        }
        try mirror.install(staged, expected: expected, path: item.path)
    }

    /// Why the server refused an upload, if another one may have been first. A large upload gets a
    /// 404 then, because the other one ended its session.
    private static func lostRace(_ error: FfiError) -> String? {
        switch error {
        case .Http(409, "ERR_CONFLICT", let message, _), .Http(404, "ERR_NOT_FOUND", let message, _):
            return message
        default: return nil
        }
    }

    /// The server refused a write although the version there is the one from the snapshot. Usually
    /// another device is still uploading to this path, so there is nothing to compare yet.
    private func retryLater(_ message: String) -> FfiError {
        .Http(status: 409, code: "ERR_CONFLICT", message: message, retryable: true)
    }

    /// Call before moving the item at `path` to a conflict name. After a crash, a path that is in
    /// the checkpoint but not on disk looks like one the user deleted.
    private func forgetBeforeMoveLocked(_ path: String, isFolder: Bool) throws {
        if checkpoint.remove(path, isFolder: isFolder) { checkpointDirty = true }
        try saveIfDirtyLocked(force: true)
    }

    private func saveConflictLocked(
        path: String, local: LocalEntry, remote: [String: FileItem]
    ) throws {
        guard control.permits(path) else { throw FfiError.Cancelled }
        try forgetBeforeMoveLocked(path, isFolder: local.kind == .folder)
        let sibling = try mirror.preserveConflict(
            path: path, expected: local, occupiedRemotePaths: Set(remote.keys)
        )
        if local.kind == .file { checkpoint.touch(sibling) }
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

    private func saveIfDirtyLocked(force: Bool) throws {
        guard checkpointDirty else { return }
        let now = ProcessInfo.processInfo.systemUptime
        if !force, now - lastCheckpointSave < Self.checkpointSaveCoalesceInterval {
            return
        }
        try autoreleasepool {
            try JSONEncoder().encode(checkpoint).write(to: stateFile, options: .atomic)
        }
        checkpointDirty = false
        lastCheckpointSave = now
    }

    private func pathDepth(_ path: String) -> Int {
        path.reduce(into: 0) { if $1 == "/" { $0 += 1 } }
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

    var transferDirection: Transfer.Direction {
        switch self {
        case .upload, .createRemoteFolder, .deleteRemote:
            return .upload
        case .download, .createLocalFolder, .deleteLocal, .conflict:
            return .download
        }
    }
}
