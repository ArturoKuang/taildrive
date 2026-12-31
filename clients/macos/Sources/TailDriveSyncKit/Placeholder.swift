import Foundation
import TailDriveFFI

/// Zero-byte APFS placeholder representing an online-only TailDrive file.
///
/// Stored as a 0-byte `<filename>.taildrive` file whose JSON metadata lives in the
/// `com.taildrive.placeholder` extended attribute (occupying **0 data blocks on disk**),
/// with `hasHiddenExtension = true`, the blue `"Online-only"` Finder tag, and a Finder
/// Get Info comment showing the real cloud size. Double-clicking opens it via TailDrive.app,
/// which downloads the real file, verifies SHA-256, removes the stub, and opens the
/// hydrated file in its default application.
public struct PlaceholderStub: Codable, Equatable, Sendable {
    public static let currentVersion = 1
    public static let stubType = "taildrive_placeholder"
    public static let fileExtension = "taildrive"
    public static let suffix = "." + fileExtension
    public static let xattrName = "com.taildrive.placeholder"
    public static let maxStubBytes: Int64 = 16 * 1024

    public let version: Int
    public let type: String
    public let path: String
    public let name: String
    public let sizeBytes: UInt64
    public let sha256: String
    public let etag: String?
    public let mime: String?
    public let updatedAt: String
    public let server: String
    public let downloadURL: String
    public let webURL: String
    /// The octal mode of the file this stands for, or `newFilePermissions`. Nil if unknown, because
    /// an older version wrote the placeholder.
    public let permissions: String?

    /// For a file that has only existed in the cloud: whatever a new file gets when it is opened.
    static let newFilePermissions = "default"

    enum CodingKeys: String, CodingKey {
        case version
        case type
        case path
        case name
        case sizeBytes = "size_bytes"
        case sha256
        case etag
        case mime
        case updatedAt = "updated_at"
        case server
        case downloadURL = "download_url"
        case webURL = "web_url"
        case permissions
    }

    public init?(item: FileItem, server: URL, permissions: String? = nil) {
        guard item.kind == .file, let sha256 = item.sha256, Self.isValidSha256(sha256) else {
            return nil
        }
        var components = URLComponents(url: server, resolvingAgainstBaseURL: false)
        components?.path = "/v1/files/content"
        components?.setFormQuery([URLQueryItem(name: "path", value: item.path)])

        self.version = Self.currentVersion
        self.type = Self.stubType
        self.path = item.path
        self.name = item.name
        self.sizeBytes = item.sizeBytes
        self.sha256 = sha256.lowercased()
        self.etag = item.etag
        self.mime = item.mime
        self.updatedAt = item.updatedAt
        self.server = server.absoluteString
        self.downloadURL = components?.url?.absoluteString ?? server.absoluteString
        self.webURL = server.absoluteString
        self.permissions = permissions
    }

    public static func isPlaceholderName(_ name: String) -> Bool {
        name.hasSuffix(suffix) && name.count > suffix.count
    }

    public static func logicalName(fromPlaceholderName name: String) -> String? {
        guard isPlaceholderName(name) else { return nil }
        return String(name.dropLast(suffix.count))
    }

    public static func placeholderURL(for realURL: URL) -> URL {
        realURL
            .deletingLastPathComponent()
            .appendingPathComponent(realURL.lastPathComponent + suffix)
    }

    /// What a file turned out to be. `unknown` must never be treated as `notPlaceholder`: it may be
    /// the only trace of a file whose content exists only in the cloud.
    enum Inspection {
        case placeholder(PlaceholderStub, path: String)
        case notPlaceholder
        case unknown(Error)
    }

    static func inspect(_ url: URL) -> Inspection {
        var status = stat()
        guard lstat(url.path, &status) == 0 else {
            return errno == ENOENT ? .notPlaceholder : .unknown(POSIXError.current)
        }
        guard (status.st_mode & S_IFMT) == S_IFREG, status.st_size <= maxStubBytes else { return .notPlaceholder }

        // Prefer 0-byte APFS xattr storage; fall back to v1 file-body JSON for seamless upgrades.
        let length = getxattr(url.path, xattrName, nil, 0, 0, XATTR_NOFOLLOW)
        if length > 0 {
            guard let data = FinderDecoration.readDataXattr(xattrName, at: url), let found = decode(data) else {
                return .unknown(SyncError.message("The placeholder's metadata is damaged."))
            }
            return .placeholder(found.stub, path: found.path)
        }
        if length < 0, errno != ENOATTR, errno != ENOTSUP { return .unknown(POSIXError.current) }
        guard status.st_size > 0 else { return .notPlaceholder }
        do {
            guard let found = decode(try Data(contentsOf: url)) else { return .notPlaceholder }
            return .placeholder(found.stub, path: found.path)
        } catch {
            return .unknown(error)
        }
    }

    public static func read(from url: URL, expectedPath: String? = nil) -> PlaceholderStub? {
        guard case .placeholder(let stub, let path) = inspect(url), expectedPath == nil || path == expectedPath else {
            return nil
        }
        return stub
    }

    private static func decode(_ data: Data) -> (stub: PlaceholderStub, path: String)? {
        guard let stub = try? JSONDecoder().decode(PlaceholderStub.self, from: data),
              stub.version == currentVersion,
              stub.type == stubType,
              isValidSha256(stub.sha256),
              let path = try? TailDriveFFI.normalizeDrivePath(raw: stub.path) else {
            return nil
        }
        return (stub, path)
    }

    /// Returns true if an existing `.taildrive` placeholder still uses legacy non-zero-byte
    /// body storage or is missing the `"Online-only"` Finder tag.
    public static func needsFormatOrTagUpgrade(at url: URL) -> Bool {
        var status = stat()
        guard lstat(url.path, &status) == 0, (status.st_mode & S_IFMT) == S_IFREG else {
            return false
        }
        if status.st_size > 0 { return true }
        if !FinderDecoration.hasNonEmptyXattr(xattrName, at: url) { return true }
        return !FinderDecoration.hasOnlineOnlyTag(at: url)
    }

    public static func write(_ stub: PlaceholderStub, to url: URL) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        let data = try encoder.encode(stub)
        let files = FileManager.default
        let parent = url.deletingLastPathComponent()
        try files.createDirectory(at: parent, withIntermediateDirectories: true)
        let work = try files.url(
            for: .itemReplacementDirectory,
            in: .userDomainMask,
            appropriateFor: parent,
            create: true
        )
        defer { try? files.removeItem(at: work) }
        let staged = work.appendingPathComponent("stub.taildrive")
        // Write a 0-byte file so APFS allocates ZERO data blocks on disk,
        // and store the stub payload inside the extended attribute.
        try Data().write(to: staged, options: .atomic)
        try FinderDecoration.writeDataXattr(data, name: xattrName, at: staged)
        if let mode = stub.permissions.flatMap({ mode_t($0, radix: 8) }) {
            // The preview must not be readable by more people than the file. The app must be able to add it.
            _ = chmod(staged.path, mode & 0o666 | 0o600)
        }
        var rv = URLResourceValues()
        rv.hasHiddenExtension = true
        var mutableStaged = staged
        try? mutableStaged.setResourceValues(rv)
        FinderDecoration.setOnlineOnlyTag(true, at: staged)
        let sizeText = ByteCountFormatter.string(fromByteCount: Int64(stub.sizeBytes), countStyle: .file)
        FinderDecoration.setFinderComment(
            "Online-only in TailDrive (\(sizeText)) — double-click to view",
            at: staged
        )
        if files.fileExists(atPath: url.path) {
            FinderDecoration.preserveThumbnail(from: url, to: staged, expectedSha: stub.sha256)
        }

        if files.fileExists(atPath: url.path) {
            if rename(staged.path, url.path) != 0 {
                throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
            }
        } else {
            try files.moveItem(at: staged, to: url)
        }
        var mutableDest = url
        try? mutableDest.setResourceValues(rv)
    }

    private static func isValidSha256(_ value: String) -> Bool {
        value.count == 64 && value.unicodeScalars.allSatisfy { scalar in
            (scalar >= "0" && scalar <= "9")
                || (scalar >= "a" && scalar <= "f")
                || (scalar >= "A" && scalar <= "F")
        }
    }
}
