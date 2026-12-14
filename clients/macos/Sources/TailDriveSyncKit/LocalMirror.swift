import Foundation
import TailDriveFFI

enum LocalMaterialization: Equatable, Sendable {
    case full
    case placeholder
}

struct LocalEntry: Equatable {
    let kind: FileType
    let size: UInt64
    let sha256: String?
    let materialization: LocalMaterialization

    init(kind: FileType, size: UInt64, sha256: String?, materialization: LocalMaterialization = .full) {
        self.kind = kind
        self.size = size
        self.sha256 = sha256
        self.materialization = materialization
    }
}

struct LocalMirror {
    private struct FileStamp: Equatable {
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

    let root: URL
    private let files = FileManager.default
    private var hashes: [String: (FileStamp, String)] = [:]
    private var placeholders: [String: (FileStamp, PlaceholderStub)] = [:]

    init(root: URL) { self.root = root }

    private static func isIgnoredSystemFile(_ name: String) -> Bool {
        name == ".DS_Store" || name == "Icon\r"
    }

    mutating func scan() throws -> [String: LocalEntry] {
        var entries: [String: LocalEntry] = [:]
        var nextHashes: [String: (FileStamp, String)] = [:]
        var nextPlaceholders: [String: (FileStamp, PlaceholderStub)] = [:]
        var uncachedFiles: [(path: String, url: URL, stamp: FileStamp)] = []
        var pending: [(String, URL)] = [("", root)]
        while let (parent, directory) = pending.popLast() {
            try requireDirectory(directory)
            for child in try files.contentsOfDirectory(at: directory, includingPropertiesForKeys: []) {
                let name = child.lastPathComponent
                if Self.isIgnoredSystemFile(name) { continue }

                var status = stat()
                if lstat(child.path, &status) != 0 {
                    if errno == ENOENT { continue }
                    throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
                }
                let type = status.st_mode & S_IFMT
                guard type == S_IFDIR || type == S_IFREG else { continue }

                if type == S_IFDIR {
                    let path = try TailDriveFFI.normalizeDrivePath(raw: parent.isEmpty ? name : "\(parent)/\(name)")
                    if let existing = entries[path], existing.materialization != .placeholder {
                        throw SyncError.message("Multiple local items map to \(path).")
                    }
                    entries[path] = LocalEntry(kind: .folder, size: 0, sha256: nil, materialization: .full)
                    pending.append((path, child))
                    continue
                }

                let stamp = FileStamp(status)
                if let logicalName = PlaceholderStub.logicalName(fromPlaceholderName: name),
                   stamp.size >= 0, stamp.size <= PlaceholderStub.maxStubBytes,
                   let logicalPath = try? TailDriveFFI.normalizeDrivePath(
                       raw: parent.isEmpty ? logicalName : "\(parent)/\(logicalName)"
                   ) {
                    let stub: PlaceholderStub?
                    if let cached = placeholders[logicalPath], cached.0 == stamp {
                        stub = cached.1
                    } else {
                        stub = PlaceholderStub.read(from: child, expectedPath: logicalPath)
                    }
                    if let stub {
                        nextPlaceholders[logicalPath] = (stamp, stub)
                        // A real local file or folder always takes precedence over a stale placeholder.
                        if entries[logicalPath] == nil {
                            entries[logicalPath] = LocalEntry(
                                kind: .file,
                                size: stub.sizeBytes,
                                sha256: stub.sha256,
                                materialization: .placeholder
                            )
                        }
                        continue
                    }
                }

                let path = try TailDriveFFI.normalizeDrivePath(raw: parent.isEmpty ? name : "\(parent)/\(name)")
                if let existing = entries[path], existing.materialization == .full {
                    throw SyncError.message("Multiple local items map to \(path).")
                }
                if let cached = hashes[path], cached.0 == stamp {
                    nextHashes[path] = (stamp, cached.1)
                    entries[path] = LocalEntry(kind: .file, size: UInt64(stamp.size), sha256: cached.1, materialization: .full)
                } else {
                    // Reserve the slot immediately so duplicate normalized paths are caught during traversal.
                    entries[path] = LocalEntry(kind: .file, size: UInt64(stamp.size), sha256: nil, materialization: .full)
                    uncachedFiles.append((path: path, url: child, stamp: stamp))
                }
            }
        }

        if uncachedFiles.count == 1, let single = uncachedFiles.first {
            let hash = try TailDriveFFI.hashFileSha256(localPath: single.url.path)
            nextHashes[single.path] = (single.stamp, hash)
            entries[single.path] = LocalEntry(
                kind: .file, size: UInt64(single.stamp.size), sha256: hash, materialization: .full
            )
        } else if uncachedFiles.count > 1 {
            let workerCount = min(uncachedFiles.count, max(2, min(4, ProcessInfo.processInfo.activeProcessorCount)))
            let lock = NSLock()
            var hashedResults: [(path: String, stamp: FileStamp, hash: String)] = []
            hashedResults.reserveCapacity(uncachedFiles.count)
            var firstError: Error?
            let sem = DispatchSemaphore(value: workerCount)
            let group = DispatchGroup()
            let queue = DispatchQueue(label: "com.taildrive.macos.scan.hash", qos: .utility, attributes: .concurrent)

            for item in uncachedFiles {
                if lock.withLock({ firstError != nil }) { break }
                sem.wait()
                group.enter()
                queue.async {
                    defer {
                        sem.signal()
                        group.leave()
                    }
                    if lock.withLock({ firstError != nil }) { return }
                    do {
                        let hash = try TailDriveFFI.hashFileSha256(localPath: item.url.path)
                        lock.withLock {
                            hashedResults.append((item.path, item.stamp, hash))
                        }
                    } catch {
                        lock.withLock {
                            if firstError == nil { firstError = error }
                        }
                    }
                }
            }
            group.wait()
            if let firstError { throw firstError }
            for result in hashedResults {
                nextHashes[result.path] = (result.stamp, result.hash)
                entries[result.path] = LocalEntry(
                    kind: .file, size: UInt64(result.stamp.size), sha256: result.hash, materialization: .full
                )
            }
        }

        hashes = nextHashes
        placeholders = nextPlaceholders
        return entries
    }

    func destination(for path: String) throws -> URL {
        try requireDirectory(root)
        var url = root
        for segment in path.split(separator: "/") {
            url.appendPathComponent(String(segment))
            if (try? files.attributesOfItem(atPath: url.path)[.type] as? FileAttributeType) == .typeSymbolicLink {
                throw SyncError.message("Sync cannot follow the symbolic link at \(url.path).")
            }
        }
        return url
    }

    func placeholderDestination(for path: String) throws -> URL {
        let target = try destination(for: path)
        let stubURL = PlaceholderStub.placeholderURL(for: target)
        if (try? files.attributesOfItem(atPath: stubURL.path)[.type] as? FileAttributeType) == .typeSymbolicLink {
            throw SyncError.message("Sync cannot follow the symbolic link at \(stubURL.path).")
        }
        return stubURL
    }

    private func requireDirectory(_ url: URL) throws {
        let type = try files.attributesOfItem(atPath: url.path)[.type] as? FileAttributeType
        guard type == .typeDirectory else {
            throw SyncError.message("Sync folder is no longer a directory at \(url.path).")
        }
    }

    func validate(_ url: URL, expected: LocalEntry?, path: String) throws {
        let realType = try? files.attributesOfItem(atPath: url.path)[.type] as? FileAttributeType
        let stubURL = PlaceholderStub.placeholderURL(for: url)
        let stubType = try? files.attributesOfItem(atPath: stubURL.path)[.type] as? FileAttributeType

        guard let expected else {
            if realType != nil { throw SyncError.changed(path) }
            if stubType == .typeRegular, PlaceholderStub.read(from: stubURL, expectedPath: path) != nil {
                throw SyncError.changed(path)
            }
            return
        }
        switch expected.kind {
        case .folder:
            guard realType == .typeDirectory else { throw SyncError.changed(path) }
        case .file:
            switch expected.materialization {
            case .full:
                guard realType == .typeRegular,
                      try TailDriveFFI.hashFileSha256(localPath: url.path) == expected.sha256 else {
                    throw SyncError.changed(path)
                }
            case .placeholder:
                guard realType == nil,
                      stubType == .typeRegular,
                      let stub = PlaceholderStub.read(from: stubURL, expectedPath: path),
                      stub.sha256 == expected.sha256 else {
                    throw SyncError.changed(path)
                }
            }
        }
    }

    func preserveConflict(
        path: String, expected: LocalEntry, occupiedRemotePaths: Set<String>
    ) throws -> String {
        let original = try destination(for: path)
        try validate(original, expected: expected, path: path)
        let source = expected.materialization == .placeholder
            ? PlaceholderStub.placeholderURL(for: original)
            : original
        let host = Host.current().localizedName ?? ProcessInfo.processInfo.hostName
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        let timestamp = formatter.string(from: Date()).replacingOccurrences(of: ":", with: "")
        for attempt in 0..<100 {
            let tag = attempt == 0 ? timestamp : "\(timestamp)-\(attempt)"
            let sibling = try TailDriveFFI.formatConflictPath(path: path, host: host, ts: tag)
            let url = try destination(for: sibling)
            let target = expected.materialization == .placeholder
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
            let type = try? files.attributesOfItem(atPath: stubURL.path)[.type] as? FileAttributeType
            if type == nil { return }
            try validate(url, expected: expected, path: path)
            do {
                try files.removeItem(at: stubURL)
            } catch CocoaError.fileNoSuchFile {
                return
            }
            return
        }

        let type = try? files.attributesOfItem(atPath: url.path)[.type] as? FileAttributeType
        if type == nil { return }
        try validate(url, expected: expected, path: path)
        if expected.kind == .folder {
            let children = try files.contentsOfDirectory(at: url, includingPropertiesForKeys: [])
            for child in children where !Self.isIgnoredSystemFile(child.lastPathComponent) {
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
