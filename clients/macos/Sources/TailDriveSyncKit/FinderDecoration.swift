import AppKit
import Foundation
import UniformTypeIdentifiers

/// Native macOS Finder visual indicators for online-only files and folders.
///
/// All operations are idempotent (they check current xattrs before mutating) so
/// periodic sync cycles never churn inode `ctime` or trigger FSEvents rescan loops.
public enum FinderDecoration {
    private static let tagsXattr = "com.apple.metadata:_kMDItemUserTags"
    private static let commentXattr = "com.apple.metadata:kMDItemFinderComment"
    private static let iconMarkerXattr = "com.taildrive.folder_icon"
    public static let thumbnailXattr = "com.taildrive.thumbnail"
    public static let thumbnailShaXattr = "com.taildrive.thumb_sha"

    /// macOS Finder tag `"Online-only"` with Blue label color (color index 4).
    public static let onlineOnlyTagEntry = "Online-only\n4"
    public static let onlineOnlyTagName = "Online-only"
    private static let ownCommentPrefixes = ["Online-only in TailDrive", "Online-only folder in TailDrive"]
    private static let currentIconMarker = "cloud-v1"

    private static let thumbnailableExtensions: Set<String> = [
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "tif", "tiff",
        "heic", "heif", "avif", "dng", "cr2", "nef", "arw",
        "mp4", "mov", "m4v", "webm", "mkv", "avi", "3gp", "mts",
        "pdf",
    ]

    public static func isThumbnailableMedia(name: String, mime: String?) -> Bool {
        let lowerMime = (mime ?? "").lowercased()
        let ext: String
        if let dot = name.lastIndex(of: "."), dot != name.startIndex {
            ext = name[name.index(after: dot)...].lowercased()
        } else {
            ext = ""
        }
        if lowerMime == "image/svg+xml" || ext == "svg" {
            return false
        }
        if lowerMime.hasPrefix("image/") || lowerMime.hasPrefix("video/") || lowerMime == "application/pdf" {
            return true
        }
        return thumbnailableExtensions.contains(ext)
    }

    private static let thumbnailMarkerPrefix = "512:"

    public static func hasThumbnailState(forSha sha256: String, at url: URL) -> Bool {
        guard let marker = readStringXattr(thumbnailShaXattr, at: url) else { return false }
        let normalized = sha256.lowercased()
        if marker == "none:\(normalized)" { return true }
        return marker == "\(thumbnailMarkerPrefix)\(normalized)" && hasNonEmptyXattr(thumbnailXattr, at: url)
    }

    public static func readThumbnail(at url: URL) -> Data? {
        readDataXattr(thumbnailXattr, at: url)
    }

    public static func writeThumbnail(_ jpegData: Data, sha256: String, at url: URL) {
        let normalized = sha256.lowercased()
        guard !jpegData.isEmpty else { return }
        if (try? writeDataXattr(jpegData, name: thumbnailXattr, at: url)) != nil {
            writeStringXattr("\(thumbnailMarkerPrefix)\(normalized)", name: thumbnailShaXattr, at: url)
            // `setxattr` only updates ctime; macOS `com.apple.quicklook.ThumbnailsAgent` and Finder
            // key their caches by (inode, mtime, size), so bump mtime and notify Workspace to
            // invalidate any cached fallback/old thumbnail immediately.
            _ = utimensat(AT_FDCWD, url.path, nil, 0)
            NSWorkspace.shared.noteFileSystemChanged(url.path)
        }
    }

    /// Touches every `.taildrive` placeholder under `root` (`utimensat`) and notifies each
    /// affected parent directory once so Finder's thumbnail cache and `ThumbnailsAgent`'s
    /// `(inode, mtime, size)` disk cache re-render existing placeholders after a thumbnail
    /// rendering format upgrade without flooding `distnoted` or Spotlight per file.
    @discardableResult
    public static func invalidatePlaceholderThumbnails(under root: URL) -> Int {
        let fm = FileManager.default
        guard fm.fileExists(atPath: root.path),
              let enumerator = fm.enumerator(
                  at: root,
                  includingPropertiesForKeys: nil,
                  options: [.skipsHiddenFiles]
              ) else {
            return 0
        }
        var touchedCount = 0
        var touchedParents: Set<String> = []
        while let next = autoreleasepool(invoking: { enumerator.nextObject() as? URL }) {
            guard next.pathExtension.lowercased() == PlaceholderStub.fileExtension else { continue }
            var status = stat()
            guard lstat(next.path, &status) == 0, (status.st_mode & S_IFMT) == S_IFREG else { continue }
            if utimensat(AT_FDCWD, next.path, nil, 0) == 0 {
                touchedCount += 1
                touchedParents.insert(next.deletingLastPathComponent().path)
            }
        }
        for parent in touchedParents {
            autoreleasepool {
                NSWorkspace.shared.noteFileSystemChanged(parent)
            }
        }
        return touchedCount
    }

    public static func markThumbnailUnavailable(sha256: String, at url: URL) {
        writeStringXattr("none:\(sha256.lowercased())", name: thumbnailShaXattr, at: url)
    }

    static func preserveThumbnail(from existingURL: URL, to stagedURL: URL, expectedSha: String) {
        let normalized = expectedSha.lowercased()
        let expectedMarker = "\(thumbnailMarkerPrefix)\(normalized)"
        guard let marker = readStringXattr(thumbnailShaXattr, at: existingURL),
              marker == expectedMarker || marker == "none:\(normalized)" else {
            return
        }
        if marker == expectedMarker, let data = readDataXattr(thumbnailXattr, at: existingURL), !data.isEmpty {
            try? writeDataXattr(data, name: thumbnailXattr, at: stagedURL)
        }
        writeStringXattr(marker, name: thumbnailShaXattr, at: stagedURL)
    }

    public static func hasOnlineOnlyTag(at url: URL) -> Bool {
        readRawTags(at: url).contains { tagName($0) == onlineOnlyTagName }
    }

    public static func setOnlineOnlyTag(_ enabled: Bool, at url: URL) {
        let existing = readRawTags(at: url)
        let hasExact = existing.contains(onlineOnlyTagEntry)
        let hasAny = existing.contains { tagName($0) == onlineOnlyTagName }

        if enabled {
            if hasExact { return }
            var next = existing.filter { tagName($0) != onlineOnlyTagName }
            next.append(onlineOnlyTagEntry)
            writeRawTags(next, at: url)
        } else {
            if !hasAny { return }
            let next = existing.filter { tagName($0) != onlineOnlyTagName }
            if next.isEmpty {
                removexattr(url.path, tagsXattr, 0)
            } else {
                writeRawTags(next, at: url)
            }
        }
    }

    /// Writes or clears TailDrive's own Get Info comment. A comment the user wrote is left alone.
    public static func setFinderComment(_ comment: String?, at url: URL) {
        let current = readFinderComment(at: url)
        if current == comment, current != nil || !hasNonEmptyXattr(commentXattr, at: url) { return }
        if hasNonEmptyXattr(commentXattr, at: url) {
            guard let current, ownCommentPrefixes.contains(where: current.hasPrefix) else { return }
        }
        guard let comment, !comment.isEmpty else {
            removexattr(url.path, commentXattr, 0)
            return
        }
        guard let data = try? PropertyListSerialization.data(
            fromPropertyList: comment, format: .binary, options: 0
        ) else { return }
        _ = data.withUnsafeBytes { ptr in
            setxattr(url.path, commentXattr, ptr.baseAddress, data.count, 0, 0)
        }
    }

    public static func setCloudFolderIcon(_ enabled: Bool, at url: URL) {
        let currentMarker = readStringXattr(iconMarkerXattr, at: url)
        if enabled {
            if currentMarker == currentIconMarker { return }
            let icon = makeCloudFolderIcon()
            if NSWorkspace.shared.setIcon(icon, forFile: url.path, options: []) {
                writeStringXattr(currentIconMarker, name: iconMarkerXattr, at: url)
            }
        } else {
            if currentMarker == nil { return }
            _ = NSWorkspace.shared.setIcon(nil, forFile: url.path, options: [])
            removexattr(url.path, iconMarkerXattr, 0)
        }
    }

    private static func makeCloudFolderIcon() -> NSImage {
        let size = NSSize(width: 256, height: 256)
        let base = NSWorkspace.shared.icon(for: .folder)
        let image = NSImage(size: size)
        image.lockFocus()
        defer { image.unlockFocus() }

        base.draw(in: NSRect(origin: .zero, size: size))

        // Crisp circular sky-blue cloud badge in the lower-right quadrant.
        let badgeDiameter: CGFloat = 104
        let badgeRect = NSRect(
            x: size.width - badgeDiameter - 14,
            y: 22,
            width: badgeDiameter,
            height: badgeDiameter
        )
        NSColor.white.withAlphaComponent(0.95).setFill()
        NSBezierPath(ovalIn: badgeRect).fill()

        let innerRect = badgeRect.insetBy(dx: 6, dy: 6)
        NSColor(calibratedRed: 0.01, green: 0.41, blue: 0.63, alpha: 1.0).setFill()
        NSBezierPath(ovalIn: innerRect).fill()

        if let symbol = NSImage(
            systemSymbolName: "icloud.and.arrow.down",
            accessibilityDescription: "Online-only folder"
        ) {
            let config = NSImage.SymbolConfiguration(pointSize: 44, weight: .semibold)
            let styled = symbol.withSymbolConfiguration(config) ?? symbol
            let tinted = NSImage(size: styled.size)
            tinted.lockFocus()
            NSColor.white.set()
            let symbolBounds = NSRect(origin: .zero, size: styled.size)
            styled.draw(in: symbolBounds)
            symbolBounds.fill(using: .sourceAtop)
            tinted.unlockFocus()

            let drawRect = NSRect(
                x: innerRect.midX - styled.size.width / 2,
                y: innerRect.midY - styled.size.height / 2,
                width: styled.size.width,
                height: styled.size.height
            )
            tinted.draw(in: drawRect)
        }
        return image
    }

    private static func tagName(_ raw: String) -> String {
        raw.split(separator: "\n", maxSplits: 1).first.map(String.init) ?? raw
    }

    private static func readRawTags(at url: URL) -> [String] {
        guard let data = readDataXattr(tagsXattr, at: url),
              let plist = try? PropertyListSerialization.propertyList(from: data, format: nil),
              let tags = plist as? [String] else {
            return []
        }
        return tags
    }

    private static func writeRawTags(_ tags: [String], at url: URL) {
        guard let data = try? PropertyListSerialization.data(
            fromPropertyList: tags, format: .binary, options: 0
        ) else { return }
        _ = data.withUnsafeBytes { ptr in
            setxattr(url.path, tagsXattr, ptr.baseAddress, data.count, 0, 0)
        }
    }

    private static func readFinderComment(at url: URL) -> String? {
        guard let data = readDataXattr(commentXattr, at: url),
              let plist = try? PropertyListSerialization.propertyList(from: data, format: nil),
              let text = plist as? String else {
            return nil
        }
        return text
    }

    static func hasNonEmptyXattr(_ name: String, at url: URL) -> Bool {
        getxattr(url.path, name, nil, 0, 0, 0) > 0
    }

    static func readDataXattr(_ name: String, at url: URL) -> Data? {
        let size = getxattr(url.path, name, nil, 0, 0, 0)
        guard size > 0 else { return nil }
        var buffer = Data(count: size)
        let read = buffer.withUnsafeMutableBytes { ptr in
            getxattr(url.path, name, ptr.baseAddress, size, 0, 0)
        }
        guard read == size else { return nil }
        return buffer
    }

    static func writeDataXattr(_ data: Data, name: String, at url: URL) throws {
        let rc = data.withUnsafeBytes { ptr in
            setxattr(url.path, name, ptr.baseAddress, data.count, 0, 0)
        }
        if rc != 0 {
            throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
        }
    }

    private static func readStringXattr(_ name: String, at url: URL) -> String? {
        guard let data = readDataXattr(name, at: url) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    private static func writeStringXattr(_ value: String, name: String, at url: URL) {
        try? writeDataXattr(Data(value.utf8), name: name, at: url)
    }
}
