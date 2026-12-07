import Foundation
import TailDriveFFI

/// Compact on-disk placeholder representing an online-only TailDrive file.
///
/// Stored at `<filename>.taildrive` with `hasHiddenExtension = true` so Finder
/// displays the original filename while scripts/CLI tools never mistake a tiny
/// JSON stub for a corrupted media file. Double-clicking opens it via TailDrive.app,
/// which downloads the real file, verifies SHA-256, removes the stub, and opens the
/// hydrated file in its default application.
public struct PlaceholderStub: Codable, Equatable, Sendable {
    public static let currentVersion = 1
    public static let stubType = "taildrive_placeholder"
    public static let fileExtension = "taildrive"
    public static let suffix = "." + fileExtension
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
              size > 0, size <= maxStubBytes,
              let data = try? Data(contentsOf: url),
              let stub = try? JSONDecoder().decode(PlaceholderStub.self, from: data),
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

    public static func write(_ stub: PlaceholderStub, to url: URL) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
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
        try data.write(to: staged, options: .atomic)
        var rv = URLResourceValues()
        rv.hasHiddenExtension = true
        var mutableStaged = staged
        try? mutableStaged.setResourceValues(rv)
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
