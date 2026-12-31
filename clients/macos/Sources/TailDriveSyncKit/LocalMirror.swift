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

struct LocalMirror {
    let root: URL
    private let files = FileManager.default
    private var hashes: [String: (FileStamp, String)] = [:]
    private var placeholders: [String: (FileStamp, PlaceholderStub)] = [:]

    /// Items the last scan could not name or read, by path. Sync leaves both copies of these alone.
    private(set) var skipped: [String: Error] = [:]
    /// Items that disappeared during the last scan. The next scan decides what happened to them.
    private(set) var vanished: Set<String> = []
    /// Placeholders the user moved or copied, by their new path.
    private(set) var moved: [String: MovedPlaceholder] = [:]
    /// Empty `<name>.taildrive` files without metadata, as actual path by the path they stand for.
    private(set) var damaged: [String: String] = [:]

    init(root: URL) { self.root = root }

    private static func isIgnoredSystemFile(_ name: String) -> Bool {
        name == ".DS_Store" || name == "Icon\r"
    }

    private static func lstatMode(_ path: String) -> mode_t? {
        var status = stat()
        guard lstat(path, &status) == 0 else { return nil }
        return status.st_mode & S_IFMT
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
        var nextSkipped: [String: Error] = [:]
        var nextVanished: Set<String> = []
        var nextMoved: [String: MovedPlaceholder] = [:]
        var nextDamaged: [String: String] = [:]
        func skip(_ path: String, at filePath: String, _ error: Error) {
            if Self.lstatMode(filePath) == nil {
                nextVanished.insert(path)
            } else {
                nextSkipped[path] = error
            }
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
        while let (parent, dirPath) = pending.popLast() {
            try autoreleasepool {
                let childNames: [String]
                do {
                    try requireDirectoryPath(dirPath)
                    childNames = try files.contentsOfDirectory(atPath: dirPath)
                } catch where !parent.isEmpty {
                    skip(parent, at: dirPath, error)
                    return
                }
                let dirPrefix = dirPath == "/" ? "/" : dirPath + "/"
                for name in childNames {
                    if Self.isIgnoredSystemFile(name) { continue }
                    let filePath = dirPrefix + name

                    var status = stat()
                    if lstat(filePath, &status) != 0 {
                        let code = errno
                        if code == ENOENT { continue }
                        if let path = childPath(parent, name, at: filePath) {
                            nextSkipped[path] = POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
                        }
                        continue
                    }
                    let type = status.st_mode & S_IFMT
                    guard type == S_IFDIR || type == S_IFREG else { continue }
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

                    if let logicalName = PlaceholderStub.logicalName(fromPlaceholderName: name),
                       stamp.size >= 0, stamp.size <= PlaceholderStub.maxStubBytes,
                       let logicalPath = try? Self.normalizeChildPath(parent: parent, name: logicalName) {
                        let stub: PlaceholderStub?
                        if let cached = placeholders[logicalPath], cached.0 == stamp {
                            stub = cached.1
                        } else {
                            stub = PlaceholderStub.read(
                                from: URL(fileURLWithPath: filePath, isDirectory: false),
                                expectedPath: logicalPath
                            )
                        }
                        if let stub {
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
                        }
                        let fileURL = URL(fileURLWithPath: filePath, isDirectory: false)
                        if let other = PlaceholderStub.read(from: fileURL),
                           let source = try? TailDriveFFI.normalizeDrivePath(raw: other.path) {
                            nextMoved[logicalPath] = MovedPlaceholder(
                                source: source, stub: other,
                                entry: LocalEntry(
                                    kind: .file, size: other.sizeBytes, sha256: other.sha256,
                                    materialization: .placeholder, stamp: stamp
                                )
                            )
                            continue
                        }
                        if stamp.size == 0, let actual = try? Self.normalizeChildPath(parent: parent, name: name) {
                            nextDamaged[logicalPath] = actual
                        }
                    }

                    guard let path = childPath(parent, name, at: filePath) else { continue }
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

        if !uncachedFiles.isEmpty {
            let workerCount = min(uncachedFiles.count, max(2, min(4, ProcessInfo.processInfo.activeProcessorCount)))
            let lock = NSLock()
            var hashedResults: [(path: String, stamp: FileStamp, hash: String)] = []
            hashedResults.reserveCapacity(uncachedFiles.count)
            var failures: [(path: String, filePath: String, error: Error)] = []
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
                        lock.withLock { failures.append((item.path, item.filePath, error)) }
                    }
                }
            }
            group.wait()
            // A lost root is a failed scan, not a folder full of unreadable files.
            if !failures.isEmpty { try requireDirectoryPath(root.path) }
            for failure in failures {
                entries.removeValue(forKey: failure.path)
                skip(failure.path, at: failure.filePath, failure.error)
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

        hashes = nextHashes
        placeholders = nextPlaceholders
        skipped = nextSkipped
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
            if Self.lstatMode(currentPath) == S_IFLNK {
                throw SyncError.message("Sync cannot follow the symbolic link at \(currentPath).")
            }
        }
        return URL(fileURLWithPath: currentPath)
    }

    func placeholderDestination(for path: String) throws -> URL {
        let target = try destination(for: path)
        let stubURL = PlaceholderStub.placeholderURL(for: target)
        if Self.lstatMode(stubURL.path) == S_IFLNK {
            throw SyncError.message("Sync cannot follow the symbolic link at \(stubURL.path).")
        }
        return stubURL
    }

    var rootExists: Bool { Self.lstatMode(root.path) == S_IFDIR }

    private func requireDirectoryPath(_ path: String) throws {
        guard Self.lstatMode(path) == S_IFDIR else {
            throw SyncError.message("Sync folder is no longer a directory at \(path).")
        }
    }

    func validate(_ url: URL, expected: LocalEntry?, path: String) throws {
        let realType = Self.lstatMode(url.path)
        let stubURL = PlaceholderStub.placeholderURL(for: url)
        let stubType = Self.lstatMode(stubURL.path)

        guard let expected else {
            if realType != nil { throw SyncError.changed(path) }
            if stubType == S_IFREG, PlaceholderStub.read(from: stubURL, expectedPath: path) != nil {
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
        guard let stub = PlaceholderStub(item: item, server: server) else { throw SyncError.changed(item.path) }
        try PlaceholderStub.write(stub, to: url)
    }

    /// Replaces a moved placeholder with its downloaded content.
    func materialize(_ moved: MovedPlaceholder, from staged: URL, at path: String) throws {
        let stubURL = try confirmedURL(of: moved, at: path)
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

    func install(_ staged: URL, expected: LocalEntry?, path: String) throws {
        let destination = try destination(for: path)
        try validate(destination, expected: expected, path: path)
        let hadRealFile = expected?.materialization == .full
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
        guard let stub = PlaceholderStub(item: item, server: server) else {
            throw SyncError.changed(item.path)
        }
        let target = try destination(for: item.path)
        try validate(target, expected: expected, path: item.path)
        let stubURL = try placeholderDestination(for: item.path)
        // On a case-insensitive volume this may be the placeholder of `A.txt` when writing `a.txt`.
        // Replacing it would look like a local deletion of the other file.
        if expected == nil, Self.lstatMode(stubURL.path) != nil { throw SyncError.changed(item.path) }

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
        guard PlaceholderStub.read(from: stubURL, expectedPath: path) != nil else { return }
        try? files.removeItem(at: stubURL)
    }

    func delete(_ url: URL, expected: LocalEntry, path: String) throws {
        if expected.kind == .file && expected.materialization == .placeholder {
            let stubURL = PlaceholderStub.placeholderURL(for: url)
            if Self.lstatMode(stubURL.path) == nil { return }
            try validate(url, expected: expected, path: path)
            do {
                try files.removeItem(at: stubURL)
            } catch CocoaError.fileNoSuchFile {
                return
            }
            return
        }

        if Self.lstatMode(url.path) == nil { return }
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
