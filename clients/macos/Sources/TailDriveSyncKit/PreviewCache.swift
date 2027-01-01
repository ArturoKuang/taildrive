import Foundation

public struct PreviewError: LocalizedError, Sendable {
    public let message: String
    public var errorDescription: String? { message }

    public init(_ message: String) {
        self.message = message
    }
}

/// Bounded LRU disk cache for read-only viewing of online-only TailDrive files.
///
/// Stores downloaded copies under `~/Library/Caches/com.taildrive.macos/previews/<sha256>/<filename>`
/// so users can view images, PDFs, documents, and any other file type without permanently
/// hydrating copies inside `~/TailDrive` or bloating local disk.
public final class PreviewCache: @unchecked Sendable {
    public static let defaultMaxBytes: UInt64 = 512 * 1024 * 1024

    public let root: URL
    public let maxBytes: UInt64
    private let lock = NSLock()

    public init(root: URL? = nil, maxBytes: UInt64 = PreviewCache.defaultMaxBytes) {
        if let root {
            self.root = root
        } else {
            let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
                ?? FileManager.default.temporaryDirectory
            self.root = caches
                .appendingPathComponent("com.taildrive.macos", isDirectory: true)
                .appendingPathComponent("previews", isDirectory: true)
        }
        self.maxBytes = maxBytes
    }

    public func cachedFile(sha256: String, filename: String) -> URL? {
        lock.lock()
        defer { lock.unlock() }
        let target = entryURL(sha256: sha256, filename: filename)
        guard FileManager.default.fileExists(atPath: target.path) else {
            return nil
        }
        touchAccessDate(target)
        return target
    }

    /// Moves a verified downloaded temp file into the bounded LRU cache (marked read-only)
    /// and evicts oldest entries if total cache size exceeds `maxBytes`.
    public func install(from tempURL: URL, sha256: String, filename: String) throws -> URL {
        lock.lock()
        defer { lock.unlock() }
        let files = FileManager.default
        let target = entryURL(sha256: sha256, filename: filename)
        let dir = target.deletingLastPathComponent()
        try files.createDirectory(at: dir, withIntermediateDirectories: true)
        if files.fileExists(atPath: target.path) {
            try? files.setAttributes([.posixPermissions: 0o644], ofItemAtPath: target.path)
            try? files.removeItem(at: target)
        }
        try files.moveItem(at: tempURL, to: target)
        try? files.setAttributes([.posixPermissions: 0o444], ofItemAtPath: target.path)
        touchAccessDate(target)
        pruneIfNeededLocked(keeping: dir)
        return target
    }

    private func entryURL(sha256: String, filename: String) -> URL {
        let safeSha = sha256.lowercased().filter { $0.isASCII && ($0.isHexDigit) }
        let key = safeSha.isEmpty ? "unknown" : safeSha
        let safeName = URL(fileURLWithPath: filename).lastPathComponent
        let cleanName = safeName.isEmpty || safeName == "." || safeName == ".." ? "preview" : safeName
        return root
            .appendingPathComponent(key, isDirectory: true)
            .appendingPathComponent(cleanName, isDirectory: false)
    }

    private func touchAccessDate(_ url: URL) {
        let now = Date()
        try? FileManager.default.setAttributes([.modificationDate: now], ofItemAtPath: url.path)
        try? FileManager.default.setAttributes(
            [.modificationDate: now],
            ofItemAtPath: url.deletingLastPathComponent().path
        )
    }

    private func pruneIfNeededLocked(keeping kept: URL) {
        let files = FileManager.default
        guard let dirs = try? files.contentsOfDirectory(
            at: root,
            includingPropertiesForKeys: [.contentModificationDateKey, .isDirectoryKey],
            options: [.skipsHiddenFiles]
        ) else {
            return
        }

        struct Bucket {
            let dir: URL
            let bytes: UInt64
            let modified: Date
        }

        var buckets: [Bucket] = []
        var total: UInt64 = 0
        for dir in dirs {
            var bucketBytes: UInt64 = 0
            var latest = (try? dir.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate)
                ?? .distantPast
            if let children = try? files.contentsOfDirectory(
                at: dir,
                includingPropertiesForKeys: [.fileSizeKey, .contentModificationDateKey],
                options: []
            ) {
                for child in children {
                    let rv = try? child.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
                    bucketBytes += UInt64(max(0, rv?.fileSize ?? 0))
                    if let m = rv?.contentModificationDate, m > latest { latest = m }
                }
            }
            total += bucketBytes
            buckets.append(Bucket(dir: dir, bytes: bucketBytes, modified: latest))
        }

        guard total > maxBytes else { return }
        buckets.sort { $0.modified < $1.modified }
        let target = maxBytes * 3 / 4
        for bucket in buckets {
            if total <= target { break }
            if bucket.dir.lastPathComponent == kept.lastPathComponent { continue }
            if let children = try? files.contentsOfDirectory(at: bucket.dir, includingPropertiesForKeys: nil) {
                for child in children {
                    try? files.setAttributes([.posixPermissions: 0o644], ofItemAtPath: child.path)
                }
            }
            if (try? files.removeItem(at: bucket.dir)) != nil {
                total = total >= bucket.bytes ? total - bucket.bytes : 0
            }
        }
    }
}
