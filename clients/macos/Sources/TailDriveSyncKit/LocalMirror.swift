import CryptoKit
import Foundation
import TailDriveFFI

enum LocalMaterialization: Equatable, Sendable {
    case full
    case placeholder
}

struct FileStamp: Hashable, Sendable {
    let device: dev_t
    let inode: ino_t
    let size: off_t
    let modificationSeconds: Int
    let modificationNanoseconds: Int
    let changeSeconds: Int
    let changeNanoseconds: Int

    init(_ status: stat) {
        device = status.st_dev
        inode = status.st_ino
        size = status.st_size
        modificationSeconds = status.st_mtimespec.tv_sec
        modificationNanoseconds = status.st_mtimespec.tv_nsec
        changeSeconds = status.st_ctimespec.tv_sec
        changeNanoseconds = status.st_ctimespec.tv_nsec
    }
}

struct LocalEntry: Equatable {
    let kind: FileType
    let size: UInt64
    let sha256: String?
    let materialization: LocalMaterialization
    let stamp: FileStamp?

    init(
        kind: FileType,
        size: UInt64,
        sha256: String?,
        materialization: LocalMaterialization = .full,
        stamp: FileStamp? = nil
    ) {
        self.kind = kind
        self.size = size
        self.sha256 = sha256
        self.materialization = materialization
        self.stamp = stamp
    }
}

/// A placeholder found somewhere other than the path it was written for, because the user renamed,
/// moved or copied it. Its cloud content is still stored at `source`.
struct MovedPlaceholder {
    let source: String
    let stub: PlaceholderStub
    let entry: LocalEntry
}

/// An item the scan found but could not identify. It may be a synced item under a new name, so
/// nothing that is missing may be deleted from the cloud on the strength of this scan.
struct UnexplainedItem {
    let error: Error
    /// Equal in two scans only if nothing can have been moved into or onto the item in between.
    /// Nil if that cannot be known.
    let fingerprint: Data?
}

/// Tells one folder from another at the same path, also after a restart or remount.
struct FolderIdentity: Codable, Equatable {
    let volume: String?
    let inode: UInt64
    let createdSeconds: Int
    let createdNanoseconds: Int
}

extension POSIXError {
    /// The error of the system call that just failed.
    static var current: POSIXError { POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
}

struct LocalMirror {
    let root: URL
    private let files = FileManager.default
    private var hashes: [String: (FileStamp, String)] = [:]
    private var placeholders: [String: (FileStamp, PlaceholderStub)] = [:]

    /// Items the last scan could not name or read, by path. Sync leaves both copies of these alone.
    private(set) var unexplained: [String: UnexplainedItem] = [:]
    /// Paths taken by a symbolic link or another special file, which sync does not follow.
    private(set) var special: Set<String> = []
    /// A folder changed while the scan ran, so an item may have moved past it unseen.
    private(set) var unsettled = false
    /// The last scan found nothing at all in the sync folder.
    private(set) var isEmpty = false
    /// The folder the last scan read.
    private(set) var identity: FolderIdentity?
    /// Items that disappeared during the last scan. The next scan decides what happened to them.
    private(set) var vanished: Set<String> = []
    /// Placeholders the user moved or copied, by their new path.
    private(set) var moved: [String: MovedPlaceholder] = [:]
    /// Empty `<name>.taildrive` files without metadata, as actual path by the path they stand for.
    private(set) var damaged: [String: String] = [:]

    /// Lets tests change the folder at the worst moment. Called with each path after it is listed.
    var onListed: ((String) -> Void)?

    init(root: URL) { self.root = root }

    private static func isIgnoredSystemFile(_ name: String) -> Bool {
        name == ".DS_Store" || name == "Icon\r"
    }

    /// Folders macOS keeps at the root of a volume, most of them unreadable.
    private static let volumeFolders: Set<String> = [
        ".Trashes", ".Spotlight-V100", ".fseventsd", ".DocumentRevisions-V100", ".TemporaryItems",
    ]

    /// The status of `path`, or nil if nothing is there. Any other failure throws, because an item
    /// that cannot be looked up is not an item that is gone.
    private static func status(_ path: String) throws -> stat? {
        var status = stat()
        if lstat(path, &status) == 0 { return status }
        guard [ENOENT, ENOTDIR, ENAMETOOLONG].contains(errno) else { throw POSIXError.current }
        return nil
    }

    private static func lstatMode(_ path: String) throws -> mode_t? {
        try status(path).map { $0.st_mode & S_IFMT }
    }

    /// Lists a folder. Unlike FileManager, this never returns a partial list after a read error.
    private static func childNames(_ path: String) throws -> [String] {
        guard let directory = opendir(path) else { throw POSIXError.current }
        defer { closedir(directory) }
        var names: [String] = []
        while true {
            errno = 0
            guard let entry = readdir(directory) else {
                if errno != 0 { throw POSIXError.current }
                return names
            }
            let name = withUnsafePointer(to: &entry.pointee.d_name) {
                String(cString: UnsafeRawPointer($0).assumingMemoryBound(to: CChar.self))
            }
            if name != ".", name != ".." { names.append(name) }
        }
    }

    static func fingerprint(_ stamp: FileStamp) -> Data {
        Data(SHA256.hash(data: Data("\(stamp)".utf8)))
    }

    /// Covers everything inside a folder. See `UnexplainedItem.fingerprint`.
    private static func fingerprint(_ path: String) -> Data? {
        var hasher = SHA256()
        return addFingerprint(of: path, to: &hasher) ? Data(hasher.finalize()) : nil
    }

    private static func addFingerprint(of path: String, to hasher: inout SHA256) -> Bool {
        guard let status = try? status(path) else { return false }
        guard status.st_mode & S_IFMT == S_IFDIR else {
            hasher.update(data: fingerprint(FileStamp(status)))
            return true
        }
        if access(path, X_OK) != 0 {
            // Nothing can enter a folder at any depth without search permission, and granting that
            // changes the folder's own stamp. This holds only for the owner of the folder.
            guard errno == EACCES, status.st_uid == geteuid() else { return false }
            hasher.update(data: fingerprint(FileStamp(status)))
            return true
        }
        // A folder's stamp also changes for reasons that do not matter, such as Finder's own files.
        guard let names = try? childNames(path).filter({ !isIgnoredSystemFile($0) }).sorted() else { return false }
        hasher.update(data: Data("folder \(status.st_ino) \(names.count)\0".utf8))
        for name in names {
            hasher.update(data: Data("\(name)\0".utf8))
            guard addFingerprint(of: path + "/" + name, to: &hasher) else { return false }
        }
        return true
    }

    private func currentIdentity() throws -> FolderIdentity {
        try requireDirectoryPath(root.path)
        guard let status = try Self.status(root.path) else { throw SyncError.changed("") }
        // A new URL, because URL caches resource values.
        let values = try? URL(fileURLWithPath: root.path).resourceValues(forKeys: [.volumeUUIDStringKey])
        return FolderIdentity(
            volume: values?.volumeUUIDString, inode: status.st_ino,
            createdSeconds: status.st_birthtimespec.tv_sec, createdNanoseconds: status.st_birthtimespec.tv_nsec
        )
    }

    /// Fast-path pure-ASCII segment check matching `taildrive_core::path::parse_path`:
    /// non-empty, not "." or "..", printable ASCII (0x20...0x7e) excluding '/' and '\\'.
    static func isFastCanonicalSegment(_ segment: String) -> Bool {
        guard !segment.isEmpty, segment != ".", segment != ".." else { return false }
        for byte in segment.utf8 {
            if byte < 0x20 || byte >= 0x7f || byte == 0x2f || byte == 0x5c {
                return false
            }
        }
        return true
    }

    static func normalizeChildPath(parent: String, name: String) throws -> String {
        let combined = parent.isEmpty ? name : "\(parent)/\(name)"
        if isFastCanonicalSegment(name), combined.utf8.count <= 1024 {
            return combined
        }
        return try TailDriveFFI.normalizeDrivePath(raw: combined)
    }

    mutating func scan() throws -> [String: LocalEntry] {
        var entries: [String: LocalEntry] = [:]
        entries.reserveCapacity(hashes.count + placeholders.count + 64)
        var nextHashes: [String: (FileStamp, String)] = [:]
        nextHashes.reserveCapacity(hashes.count)
        var nextPlaceholders: [String: (FileStamp, PlaceholderStub)] = [:]
        nextPlaceholders.reserveCapacity(placeholders.count)
        var uncachedFiles: [(path: String, filePath: String, stamp: FileStamp)] = []
        var nextUnexplained: [String: UnexplainedItem] = [:]
        var nextSpecial: Set<String> = []
        var nextVanished: Set<String> = []
        var nextUnsettled = false
        var foundAnything = false
        let nextIdentity = try currentIdentity()
        var nextMoved: [String: MovedPlaceholder] = [:]
        var nextDamaged: [String: String] = [:]
        /// `stamp` is the item's status from before the check for changes during the scan.
        func skip(_ path: String, at filePath: String, _ error: Error, stamp: FileStamp? = nil) {
            let fingerprint: Data?
            do {
                guard try Self.status(filePath) != nil else {
                    nextVanished.insert(path)
                    return
                }
                fingerprint = stamp.map(Self.fingerprint) ?? Self.fingerprint(filePath)
            } catch {
                // Not even its status can be read, usually because its folder cannot be searched.
                fingerprint = Self.fingerprint((filePath as NSString).deletingLastPathComponent)
            }
            nextUnexplained[path] = UnexplainedItem(error: error, fingerprint: fingerprint)
        }
        func childPath(_ parent: String, _ name: String, at filePath: String) -> String? {
            do {
                return try Self.normalizeChildPath(parent: parent, name: name)
            } catch {
                skip(parent.isEmpty ? name : "\(parent)/\(name)", at: filePath, error)
                return nil
            }
        }
        var pending: [(String, String)] = [("", root.path)]
        var listed: [(path: String, before: stat)] = []
        while let (parent, dirPath) = pending.popLast() {
            try autoreleasepool {
                let childNames: [String]
                do {
                    try requireDirectoryPath(dirPath)
                    if let before = try Self.status(dirPath) { listed.append((dirPath, before)) }
                    childNames = try Self.childNames(dirPath)
                } catch where !parent.isEmpty {
                    skip(parent, at: dirPath, error)
                    return
                }
                onListed?(parent)
                let dirPrefix = dirPath == "/" ? "/" : dirPath + "/"
                for name in childNames {
                    if Self.isIgnoredSystemFile(name) { continue }
                    if parent.isEmpty, Self.volumeFolders.contains(name) {
                        nextSpecial.insert(name)
                        continue
                    }
                    foundAnything = true
                    let filePath = dirPrefix + name
                    // The path a placeholder stands for, or else the item's own path.
                    let logicalPath = PlaceholderStub.logicalName(fromPlaceholderName: name)
                        .flatMap { try? Self.normalizeChildPath(parent: parent, name: $0) }

                    let status: stat
                    do {
                        guard let found = try Self.status(filePath) else {
                            // Listed a moment ago and gone now. The next scan decides what happened.
                            if let path = childPath(parent, name, at: filePath) { nextVanished.insert(path) }
                            if let logicalPath { nextVanished.insert(logicalPath) }
                            continue
                        }
                        status = found
                    } catch {
                        skip(logicalPath ?? (parent.isEmpty ? name : "\(parent)/\(name)"), at: filePath, error)
                        continue
                    }
                    let type = status.st_mode & S_IFMT
                    guard type == S_IFDIR || type == S_IFREG else {
                        if let path = childPath(parent, name, at: filePath) { nextSpecial.insert(path) }
                        if let logicalPath { nextSpecial.insert(logicalPath) }
                        continue
                    }
                    let stamp = FileStamp(status)

                    if type == S_IFDIR {
                        guard let path = childPath(parent, name, at: filePath) else { continue }
                        if let existing = entries[path], existing.materialization != .placeholder {
                            throw SyncError.message("Multiple local items map to \(path).")
                        }
                        entries[path] = LocalEntry(
                            kind: .folder, size: 0, sha256: nil, materialization: .full, stamp: stamp
                        )
                        pending.append((path, filePath))
                        continue
                    }

                    if let logicalPath, stamp.size >= 0, stamp.size <= PlaceholderStub.maxStubBytes {
                        let inspection: PlaceholderStub.Inspection
                        if let cached = placeholders[logicalPath], cached.0 == stamp {
                            inspection = .placeholder(cached.1, path: logicalPath)
                        } else {
                            inspection = PlaceholderStub.inspect(URL(fileURLWithPath: filePath, isDirectory: false))
                        }
                        switch inspection {
                        case .placeholder(let stub, logicalPath):
                            nextPlaceholders[logicalPath] = (stamp, stub)
                            // A real local file or folder always takes precedence over a stale placeholder.
                            if entries[logicalPath] == nil {
                                entries[logicalPath] = LocalEntry(
                                    kind: .file,
                                    size: stub.sizeBytes,
                                    sha256: stub.sha256,
                                    materialization: .placeholder,
                                    stamp: stamp
                                )
                            }
                            continue
                        case .placeholder(let other, let source):
                            nextMoved[logicalPath] = MovedPlaceholder(
                                source: source, stub: other,
                                entry: LocalEntry(
                                    kind: .file, size: other.sizeBytes, sha256: other.sha256,
                                    materialization: .placeholder, stamp: stamp
                                )
                            )
                            continue
                        case .unknown(let error):
                            skip(logicalPath, at: filePath, error)
                            continue
                        case .notPlaceholder:
                            if stamp.size == 0, let actual = try? Self.normalizeChildPath(parent: parent, name: name) {
                                nextDamaged[logicalPath] = actual
                            }
                        }
                    }

                    guard let path = childPath(parent, name, at: filePath) else { continue }
                    if stamp.size == 0 {
                        // A placeholder that lost its extension looks like an empty user file.
                        switch PlaceholderStub.inspect(URL(fileURLWithPath: filePath, isDirectory: false)) {
                        case .notPlaceholder:
                            break
                        case .placeholder:
                            skip(path, at: filePath, SyncError.message(
                                "This is an online-only placeholder. Add .taildrive back to its name."
                            ))
                            continue
                        case .unknown(let error):
                            skip(path, at: filePath, error)
                            continue
                        }
                    }
                    if let existing = entries[path], existing.materialization == .full {
                        throw SyncError.message("Multiple local items map to \(path).")
                    }
                    if let cached = hashes[path], cached.0 == stamp {
                        nextHashes[path] = (stamp, cached.1)
                        entries[path] = LocalEntry(
                            kind: .file,
                            size: UInt64(stamp.size),
                            sha256: cached.1,
                            materialization: .full,
                            stamp: stamp
                        )
                    } else {
                        // Reserve the slot immediately so duplicate normalized paths are caught during traversal.
                        entries[path] = LocalEntry(
                            kind: .file,
                            size: UInt64(stamp.size),
                            sha256: nil,
                            materialization: .full,
                            stamp: stamp
                        )
                        uncachedFiles.append((path: path, filePath: filePath, stamp: stamp))
                    }
                }
            }
        }

        // An item that moved into a folder after it was listed was seen nowhere.
        for folder in listed {
            guard let after = try? Self.status(folder.path), after.st_ino == folder.before.st_ino,
                  after.st_mtimespec.tv_sec == folder.before.st_mtimespec.tv_sec,
                  after.st_mtimespec.tv_nsec == folder.before.st_mtimespec.tv_nsec else {
                nextUnsettled = true
                break
            }
        }

        if !uncachedFiles.isEmpty {
            let workerCount = min(uncachedFiles.count, max(2, min(4, ProcessInfo.processInfo.activeProcessorCount)))
            let lock = NSLock()
            var hashedResults: [(path: String, stamp: FileStamp, hash: String)] = []
            hashedResults.reserveCapacity(uncachedFiles.count)
            var failures: [(path: String, filePath: String, stamp: FileStamp, error: Error)] = []
            let sem = DispatchSemaphore(value: workerCount)
            let group = DispatchGroup()
            let queue = DispatchQueue(label: "com.taildrive.macos.scan.hash", qos: .utility, attributes: .concurrent)

            for item in uncachedFiles {
                sem.wait()
                group.enter()
                queue.async {
                    defer {
                        sem.signal()
                        group.leave()
                    }
                    do {
                        let hash = try TailDriveFFI.hashFileSha256(localPath: item.filePath)
                        lock.withLock {
                            hashedResults.append((item.path, item.stamp, hash))
                        }
                    } catch {
                        lock.withLock { failures.append((item.path, item.filePath, item.stamp, error)) }
                    }
                }
            }
            group.wait()
            for failure in failures {
                entries.removeValue(forKey: failure.path)
                skip(failure.path, at: failure.filePath, failure.error, stamp: failure.stamp)
            }
            for result in hashedResults {
                nextHashes[result.path] = (result.stamp, result.hash)
                entries[result.path] = LocalEntry(
                    kind: .file,
                    size: UInt64(result.stamp.size),
                    sha256: result.hash,
                    materialization: .full,
                    stamp: result.stamp
                )
            }
        }

        // A lost or replaced root is a failed scan, not a folder full of missing files.
        guard try currentIdentity() == nextIdentity else {
            throw SyncError.message("The sync folder was replaced during the scan.")
        }

        hashes = nextHashes
        placeholders = nextPlaceholders
        unexplained = nextUnexplained
        special = nextSpecial
        unsettled = nextUnsettled
        isEmpty = !foundAnything
        identity = nextIdentity
        vanished = nextVanished
        moved = nextMoved
        damaged = nextDamaged
        return entries
    }

    func destination(for path: String) throws -> URL {
        try requireDirectoryPath(root.path)
        var currentPath = root.path
        for segment in path.split(separator: "/") {
            if currentPath == "/" {
                currentPath.append(contentsOf: segment)
            } else {
                currentPath.append("/")
                currentPath.append(contentsOf: segment)
            }
            if try Self.lstatMode(currentPath) == S_IFLNK {
                throw SyncError.message("Sync cannot follow the symbolic link at \(currentPath).")
            }
        }
        return URL(fileURLWithPath: currentPath)
    }

    func placeholderDestination(for path: String) throws -> URL {
        let target = try destination(for: path)
        let stubURL = PlaceholderStub.placeholderURL(for: target)
        if let type = try Self.lstatMode(stubURL.path) {
            if type == S_IFLNK {
                throw SyncError.message("Sync cannot follow the symbolic link at \(stubURL.path).")
            }
            guard try hasExactPath(path + PlaceholderStub.suffix) else { throw SyncError.changed(path) }
        }
        return stubURL
    }

    /// Check the spelling on disk, including parent folders. Swift string equality accepts
    /// canonically equivalent Unicode spellings but keeps case distinct, just like the scan.
    func hasExactPath(_ path: String) throws -> Bool {
        // A fresh URL avoids cached names after a rename. Compare only the part inside the mirror
        // (e.g. /var may resolve to /private/var), without listing a large directory for every file.
        let url = root.appendingPathComponent(path, isDirectory: false)
        if let actual = try? url.resourceValues(forKeys: [.canonicalPathKey]).canonicalPath {
            return actual.hasSuffix("/" + path)
        }
        guard try Self.lstatMode(url.path) != nil else { return false }
        var directory = root.path
        for segment in path.split(separator: "/") {
            guard try Self.childNames(directory).contains(String(segment)) else { return false }
            directory += "/" + segment
        }
        return true
    }

    /// A renamed placeholder can still carry its old path until the next sync. Opening it
    /// must not return an unrelated file that now has that name.
    func isDownloaded(_ target: URL, path: String) throws -> Bool {
        let type = try Self.lstatMode(target.path)
        let collision = PreviewError("Names differ only by case. Rename one file or folder.")
        if type != nil, try !hasExactPath(path) { throw collision }
        let stub = PlaceholderStub.placeholderURL(for: target)
        if PlaceholderStub.read(from: stub, expectedPath: path) != nil,
           try !hasExactPath(path + PlaceholderStub.suffix) { throw collision }
        return type == S_IFREG
    }

    var rootExists: Bool { (try? Self.lstatMode(root.path)) == S_IFDIR }

    private func requireDirectoryPath(_ path: String) throws {
        guard try Self.lstatMode(path) == S_IFDIR else {
            throw SyncError.message("Sync folder is no longer a directory at \(path).")
        }
    }

    func validate(_ url: URL, expected: LocalEntry?, path: String) throws {
        let realType = try Self.lstatMode(url.path)
        let stubURL = PlaceholderStub.placeholderURL(for: url)
        let stubType = try Self.lstatMode(stubURL.path)

        guard let expected else {
            if realType != nil { throw SyncError.changed(path) }
            if stubType == S_IFREG {
                switch PlaceholderStub.inspect(stubURL) {
                case .placeholder(_, path): throw SyncError.changed(path)
                case .unknown(let error): throw error
                case .placeholder, .notPlaceholder: break
                }
            }
            if let slash = path.lastIndex(of: "/"),
               try Self.lstatMode(url.deletingLastPathComponent().path) == S_IFDIR,
               try !hasExactPath(String(path[..<slash])) {
                throw SyncError.changed(path)
            }
            return
        }
        switch expected.kind {
        case .folder:
            guard realType == S_IFDIR else { throw SyncError.changed(path) }
        case .file:
            switch expected.materialization {
            case .full:
                guard realType == S_IFREG,
                      try TailDriveFFI.hashFileSha256(localPath: url.path) == expected.sha256 else {
                    throw SyncError.changed(path)
                }
            case .placeholder:
                guard realType == nil,
                      stubType == S_IFREG,
                      let stub = PlaceholderStub.read(from: stubURL, expectedPath: path),
                      stub.sha256 == expected.sha256 else {
                    throw SyncError.changed(path)
                }
            }
        }
        let actualPath = expected.materialization == .placeholder ? path + PlaceholderStub.suffix : path
        guard try hasExactPath(actualPath) else { throw SyncError.changed(path) }
    }

    /// Confirms `path` is still gone before its remote copy is deleted. After a case-only rename,
    /// `lstat` on the old name finds the new one, so an apparent match is checked name by name.
    func validateAbsent(_ path: String) throws {
        let target = try destination(for: path)
        do {
            try validate(target, expected: nil, path: path)
        } catch SyncError.changed {
            var directory = root.path
            for segment in path.split(separator: "/") {
                let names = try files.contentsOfDirectory(atPath: directory)
                let name = String(segment)
                guard names.contains(name) || names.contains(name + PlaceholderStub.suffix) else { return }
                directory += "/" + segment
            }
            throw SyncError.changed(path)
        }
    }

    func preserveConflict(
        path: String, expected: LocalEntry, occupiedRemotePaths: Set<String>
    ) throws -> String {
        let original = try destination(for: path)
        try validate(original, expected: expected, path: path)
        let isPlaceholder = expected.materialization == .placeholder
        return try moveToConflictName(
            isPlaceholder ? PlaceholderStub.placeholderURL(for: original) : original,
            path: path, isPlaceholder: isPlaceholder, occupiedRemotePaths: occupiedRemotePaths
        )
    }

    /// Renames a moved placeholder whose new name is already taken by other content.
    func setAside(_ moved: MovedPlaceholder, at path: String, occupiedRemotePaths: Set<String>) throws {
        let url = try confirmedURL(of: moved, at: path)
        _ = try moveToConflictName(url, path: path, isPlaceholder: true, occupiedRemotePaths: occupiedRemotePaths)
    }

    /// Rewrites a moved placeholder in place once its content is stored under `item.path`.
    func adopt(_ moved: MovedPlaceholder, as item: FileItem, server: URL) throws {
        let url = try confirmedURL(of: moved, at: item.path)
        guard let stub = PlaceholderStub(
            item: item, server: server, permissions: moved.stub.permissions
        ) else { throw SyncError.changed(item.path) }
        try PlaceholderStub.write(stub, to: url)
    }

    /// Replaces a moved placeholder with its downloaded content.
    func materialize(_ moved: MovedPlaceholder, from staged: URL, at path: String) throws {
        let stubURL = try confirmedURL(of: moved, at: path)
        Self.setPermissions(moved.stub.permissions, of: staged)
        try files.moveItem(at: staged, to: destination(for: path))
        try files.removeItem(at: stubURL)
    }

    /// Writes fresh metadata to an empty placeholder that lost its extended attributes.
    func repairPlaceholder(for item: FileItem, server: URL) throws {
        let url = try placeholderDestination(for: item.path)
        var status = stat()
        guard let stub = PlaceholderStub(item: item, server: server),
              try Self.lstatMode(destination(for: item.path).path) == nil,
              lstat(url.path, &status) == 0, status.st_mode & S_IFMT == S_IFREG, status.st_size == 0 else {
            throw SyncError.changed(item.path)
        }
        try PlaceholderStub.write(stub, to: url)
    }

    private func confirmedURL(of moved: MovedPlaceholder, at path: String) throws -> URL {
        let url = try placeholderDestination(for: path)
        guard PlaceholderStub.read(from: url) == moved.stub else { throw SyncError.changed(path) }
        return url
    }

    private func moveToConflictName(
        _ source: URL, path: String, isPlaceholder: Bool, occupiedRemotePaths: Set<String>
    ) throws -> String {
        let host = Host.current().localizedName ?? ProcessInfo.processInfo.hostName
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        let timestamp = formatter.string(from: Date()).replacingOccurrences(of: ":", with: "")
        for attempt in 0..<100 {
            let tag = attempt == 0 ? timestamp : "\(timestamp)-\(attempt)"
            let sibling = try TailDriveFFI.formatConflictPath(path: path, host: host, ts: tag)
            let url = try destination(for: sibling)
            let target = isPlaceholder
                ? PlaceholderStub.placeholderURL(for: url)
                : url
            if occupiedRemotePaths.contains(sibling) { continue }
            if (try? files.attributesOfItem(atPath: target.path)) != nil { continue }
            try files.moveItem(at: source, to: target)
            return sibling
        }
        throw SyncError.message("Could not find an available conflict name for \(path).")
    }

    /// The permissions to keep for the item at `url`, in the form a placeholder records them.
    private func permissions(at url: URL, expected: LocalEntry?, path: String) -> String? {
        switch expected?.materialization {
        case nil:
            return PlaceholderStub.newFilePermissions
        case .full:
            return (try? Self.status(url.path)).map { String($0.st_mode & 0o777, radix: 8) }
        case .placeholder:
            return PlaceholderStub.read(
                from: PlaceholderStub.placeholderURL(for: url), expectedPath: path
            )?.permissions
        }
    }

    /// Downloads arrive with mode 0600, and stay that way if the right permissions are unknown: the
    /// file may have been private before an older version replaced it with a placeholder.
    /// Best effort, because some volumes have no permissions.
    private static func setPermissions(_ permissions: String?, of staged: URL) {
        guard let permissions else { return }
        if permissions != PlaceholderStub.newFilePermissions {
            if let mode = mode_t(permissions, radix: 8) { _ = chmod(staged.path, mode & 0o777) }
            return
        }
        // Creating a file is the only way to learn the umask without changing it for every thread.
        let probe = staged.path + ".mode"
        let descriptor = open(probe, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0o666)
        guard descriptor >= 0 else { return }
        defer {
            close(descriptor)
            unlink(probe)
        }
        var status = stat()
        guard fstat(descriptor, &status) == 0 else { return }
        _ = chmod(staged.path, status.st_mode & 0o777)
    }

    func install(_ staged: URL, expected: LocalEntry?, path: String) throws {
        let destination = try destination(for: path)
        try validate(destination, expected: expected, path: path)
        let hadRealFile = expected?.materialization == .full
        Self.setPermissions(permissions(at: destination, expected: expected, path: path), of: staged)
        if !hadRealFile {
            try files.moveItem(at: staged, to: destination)
        } else if rename(staged.path, destination.path) != 0 {
            throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
        }
        FinderDecoration.setOnlineOnlyTag(false, at: destination)
        FinderDecoration.setFinderComment(nil, at: destination)
        removeStalePlaceholderIfPresent(at: destination, path: path)
    }

    /// Writes or updates an online-only `.taildrive` placeholder for `item`.
    ///
    /// When `expected` is a `.full` local file, this re-verifies the live file's
    /// SHA-256 against `item.sha256` right before removing the offline copy so
    /// unbacked-up local edits are NEVER lost.
    func writePlaceholder(for item: FileItem, server: URL, expected: LocalEntry?) throws {
        let target = try destination(for: item.path)
        try validate(target, expected: expected, path: item.path)
        guard let stub = PlaceholderStub(
            item: item, server: server, permissions: permissions(at: target, expected: expected, path: item.path)
        ) else {
            throw SyncError.changed(item.path)
        }
        let stubURL = try placeholderDestination(for: item.path)
        // On a case-insensitive volume this may be the placeholder of `A.txt` when writing `a.txt`.
        // Replacing it would look like a local deletion of the other file.
        if try Self.lstatMode(stubURL.path) != nil,
           expected == nil || PlaceholderStub.read(from: stubURL, expectedPath: item.path) == nil {
            throw SyncError.changed(item.path)
        }

        if let expected, expected.kind == .file, expected.materialization == .full {
            // Double-verify live on-disk hash matches remote item right before eviction.
            guard try TailDriveFFI.hashFileSha256(localPath: target.path).lowercased() == stub.sha256 else {
                throw SyncError.changed(item.path)
            }
            try PlaceholderStub.write(stub, to: stubURL)
            // Verify one final time before removing the offline file; rollback stub if edited concurrently.
            guard try TailDriveFFI.hashFileSha256(localPath: target.path).lowercased() == stub.sha256 else {
                try? files.removeItem(at: stubURL)
                throw SyncError.changed(item.path)
            }
            do {
                try files.removeItem(at: target)
            } catch CocoaError.fileNoSuchFile {
                return
            }
        } else {
            try PlaceholderStub.write(stub, to: stubURL)
        }
    }

    func removeStalePlaceholderIfPresent(for path: String) {
        guard let target = try? destination(for: path) else { return }
        removeStalePlaceholderIfPresent(at: target, path: path)
    }

    private func removeStalePlaceholderIfPresent(at target: URL, path: String) {
        let stubURL = PlaceholderStub.placeholderURL(for: target)
        // A renamed stub can still contain its old path until the next sync adopts it.
        guard PlaceholderStub.read(from: stubURL, expectedPath: path) != nil,
              (try? hasExactPath(path)) == true,
              (try? hasExactPath(path + PlaceholderStub.suffix)) == true else { return }
        try? files.removeItem(at: stubURL)
    }

    func delete(_ url: URL, expected: LocalEntry, path: String) throws {
        if expected.kind == .file && expected.materialization == .placeholder {
            let stubURL = PlaceholderStub.placeholderURL(for: url)
            if try Self.lstatMode(stubURL.path) == nil { return }
            try validate(url, expected: expected, path: path)
            do {
                try files.removeItem(at: stubURL)
            } catch CocoaError.fileNoSuchFile {
                return
            }
            return
        }

        if try Self.lstatMode(url.path) == nil { return }
        try validate(url, expected: expected, path: path)
        if expected.kind == .folder {
            let children = try files.contentsOfDirectory(atPath: url.path)
            for child in children where !Self.isIgnoredSystemFile(child) {
                throw SyncError.changed(path)
            }
        }
        do {
            try files.removeItem(at: url)
        } catch CocoaError.fileNoSuchFile {
            return
        }
    }
}
