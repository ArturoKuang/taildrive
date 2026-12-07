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
    }

    public init?(item: FileItem, server: URL) {
        guard item.kind == .file, let sha256 = item.sha256, Self.isValidSha256(sha256) else {
            return nil
        }
        var components = URLComponents(url: server, resolvingAgainstBaseURL: false)
        components?.path = "/v1/files/content"
        components?.queryItems = [URLQueryItem(name: "path", value: item.path)]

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

    public static func read(from url: URL, expectedPath: String? = nil) -> PlaceholderStub? {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let fileType = attrs[.type] as? FileAttributeType,
              fileType == .typeRegular,
              let size = (attrs[.size] as? NSNumber)?.int64Value,
              size >= 0, size <= maxStubBytes else {
            return nil
        }

        // Prefer 0-byte APFS xattr storage; fall back to v1 file-body JSON for seamless upgrades.
        let data: Data
        if let xattrData = FinderDecoration.readDataXattr(xattrName, at: url), !xattrData.isEmpty {
            data = xattrData
        } else if size > 0, let bodyData = try? Data(contentsOf: url) {
            data = bodyData
        } else {
            return nil
        }

        guard let stub = try? JSONDecoder().decode(PlaceholderStub.self, from: data),
              stub.version == currentVersion,
              stub.type == stubType,
              isValidSha256(stub.sha256),
              let normalized = try? TailDriveFFI.normalizeDrivePath(raw: stub.path) else {
            return nil
        }
        if let expectedPath, normalized != expectedPath {
            return nil
        }
        return stub
    }

    /// Returns true if an existing `.taildrive` placeholder still uses legacy non-zero-byte
    /// body storage or is missing the `"Online-only"` Finder tag.
    public static func needsFormatOrTagUpgrade(at url: URL) -> Bool {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = (attrs[.size] as? NSNumber)?.int64Value else {
            return false
        }
        if size > 0 { return true }
        if FinderDecoration.readDataXattr(xattrName, at: url) == nil { return true }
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
