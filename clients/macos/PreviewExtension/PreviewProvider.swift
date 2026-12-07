import AppKit
import CoreGraphics
import Foundation
import ImageIO
import QuickLookUI
import UniformTypeIdentifiers

private struct PreviewStubMetadata: Decodable {
    let name: String
    let path: String
    let sizeBytes: UInt64
    let mime: String?
    let updatedAt: String?

    enum CodingKeys: String, CodingKey {
        case name
        case path
        case sizeBytes = "size_bytes"
        case mime
        case updatedAt = "updated_at"
    }
}

/// Native macOS Quick Look Preview Extension (Spacebar in Finder) for 0-byte `.taildrive`
/// online-only placeholders.
///
/// Runs sandboxed with zero network access:
/// - Images with an embedded thumbnail xattr render natively via `QLPreviewReply(dataOfContentType: .jpeg)`.
/// - Videos, PDFs, and non-media files render an adaptive light/dark Quick Look HTML preview showing
///   the high-res video frame / PDF first page / native file icon, real cloud size, and open hint.
@objc(TailDrivePreviewProvider)
final class TailDrivePreviewProvider: QLPreviewProvider, QLPreviewingController {
    private static let placeholderXattr = "com.taildrive.placeholder"
    private static let thumbnailXattr = "com.taildrive.thumbnail"

    private static let imageExtensions: Set<String> = [
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "tif", "tiff",
        "heic", "heif", "avif", "dng", "cr2", "nef", "arw",
    ]
    private static let videoExtensions: Set<String> = [
        "mp4", "mov", "m4v", "webm", "mkv", "avi", "3gp", "mts",
    ]

    func providePreview(for request: QLFilePreviewRequest) async throws -> QLPreviewReply {
        let url = request.fileURL
        let stub = Self.readStub(at: url)
        let logicalName = stub?.name ?? Self.logicalName(from: url.lastPathComponent)
        let ext = URL(fileURLWithPath: logicalName).pathExtension.lowercased()
        let lowerMime = (stub?.mime ?? "").lowercased()
        let isImage = (lowerMime.hasPrefix("image/") && lowerMime != "image/svg+xml")
            || Self.imageExtensions.contains(ext)
        let isVideo = lowerMime.hasPrefix("video/") || Self.videoExtensions.contains(ext)
        let isPdf = lowerMime == "application/pdf" || ext == "pdf"
        let thumbData = Self.readXattr(Self.thumbnailXattr, at: url)

        // Native Quick Look image presentation for photos (instant Retina rendering + arrow-key browsing).
        if isImage, let thumbData, !thumbData.isEmpty {
            let contentSize = Self.imageDimensions(from: thumbData) ?? CGSize(width: 960, height: 720)
            let reply = QLPreviewReply(dataOfContentType: .jpeg, contentSize: contentSize) { _ in
                thumbData
            }
            reply.title = logicalName
            return reply
        }

        let sizeText: String
        if let bytes = stub?.sizeBytes {
            sizeText = ByteCountFormatter.string(fromByteCount: Int64(bytes), countStyle: .file)
        } else {
            sizeText = "Online-only"
        }

        let modifiedText = Self.formatDate(stub?.updatedAt)
        let html: String
        let preferredSize: CGSize
        if (isVideo || isPdf), let thumbData, !thumbData.isEmpty {
            let b64 = thumbData.base64EncodedString()
            let badgeLabel = isVideo ? "Online-only video" : "Online-only PDF"
            let actionHint = isVideo
                ? "Double-click in Finder to download and play in QuickTime"
                : "Double-click in Finder to download and open in Preview"
            html = Self.renderMediaCardHTML(
                name: logicalName,
                sizeText: sizeText,
                modifiedText: modifiedText,
                badgeLabel: badgeLabel,
                actionHint: actionHint,
                jpegBase64: b64,
                isVideo: isVideo
            )
            preferredSize = CGSize(width: 820, height: 620)
        } else {
            let iconBase64 = Self.fileIconPNGBase64(forExtension: ext)
            html = Self.renderFileCardHTML(
                name: logicalName,
                path: stub?.path ?? logicalName,
                sizeText: sizeText,
                mimeText: stub?.mime ?? (ext.isEmpty ? "File" : ext.uppercased()),
                modifiedText: modifiedText,
                iconBase64: iconBase64
            )
            preferredSize = CGSize(width: 620, height: 420)
        }

        let reply = QLPreviewReply(dataOfContentType: .html, contentSize: preferredSize) { _ in
            Data(html.utf8)
        }
        reply.stringEncoding = .utf8
        reply.title = logicalName
        return reply
    }

    private static func renderMediaCardHTML(
        name: String,
        sizeText: String,
        modifiedText: String?,
        badgeLabel: String,
        actionHint: String,
        jpegBase64: String,
        isVideo: Bool
    ) -> String {
        let escapedName = escapeHTML(name)
        let meta = [sizeText, modifiedText].compactMap { $0 }.joined(separator: " · ")
        let playOverlay = isVideo
            ? """
              <div class="play-badge" aria-hidden="true">
                <svg viewBox="0 0 24 24" width="28" height="28" fill="white"><polygon points="8,5 19,12 8,19"/></svg>
              </div>
              """
            : ""
        return """
        <!doctype html>
        <html>
        <head>
        <meta charset="utf-8" />
        <style>
          :root { color-scheme: light dark; }
          * { box-sizing: border-box; }
          html, body {
            margin: 0; padding: 0; width: 100%; height: 100%;
            font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", sans-serif;
            background: #f5f5f7; color: #111214;
            display: flex; flex-direction: column;
          }
          @media (prefers-color-scheme: dark) {
            html, body { background: #16181d; color: #f4f4f6; }
            .footer { background: #1e2128; border-top-color: rgba(255,255,255,0.1); }
            .meta, .hint { color: #9ca3af; }
          }
          .stage {
            position: relative; flex: 1; min-height: 0;
            display: flex; align-items: center; justify-content: center;
            padding: 20px; overflow: hidden;
          }
          .stage img {
            max-width: 100%; max-height: 100%; object-fit: contain;
            border-radius: 8px; box-shadow: 0 10px 30px rgba(0,0,0,0.22);
          }
          .play-badge {
            position: absolute; width: 64px; height: 64px; border-radius: 999px;
            background: rgba(15, 23, 42, 0.72); border: 2px solid rgba(255,255,255,0.86);
            display: flex; align-items: center; justify-content: center; padding-left: 3px;
          }
          .footer {
            padding: 12px 18px; border-top: 1px solid rgba(0,0,0,0.08);
            background: #ffffff; display: flex; align-items: center; justify-content: space-between; gap: 12px;
          }
          .title { font-size: 13px; font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
          .meta { font-size: 11px; color: #52525b; margin-top: 2px; }
          .pill {
            display: inline-block; font-size: 11px; font-weight: 600;
            padding: 3px 9px; border-radius: 999px;
            background: rgba(3, 105, 161, 0.14); color: #0369a1; white-space: nowrap;
          }
          @media (prefers-color-scheme: dark) {
            .pill { background: rgba(56, 189, 248, 0.16); color: #7dd3fc; }
          }
          .hint { font-size: 11px; color: #52525b; text-align: right; }
        </style>
        </head>
        <body>
          <div class="stage">
            <img src="data:image/jpeg;base64,\(jpegBase64)" alt="\(escapedName)" />
            \(playOverlay)
          </div>
          <div class="footer">
            <div style="min-width:0;">
              <div class="title">\(escapedName)</div>
              <div class="meta">\(escapeHTML(meta))</div>
            </div>
            <div style="display:flex;flex-direction:column;align-items:flex-end;gap:3px;">
              <span class="pill">\(escapeHTML(badgeLabel))</span>
              <span class="hint">\(escapeHTML(actionHint))</span>
            </div>
          </div>
        </body>
        </html>
        """
    }

    private static func renderFileCardHTML(
        name: String,
        path: String,
        sizeText: String,
        mimeText: String,
        modifiedText: String?,
        iconBase64: String?
    ) -> String {
        let iconTag = iconBase64.map {
            "<img class=\"icon\" src=\"data:image/png;base64,\($0)\" alt=\"\" />"
        } ?? ""
        let meta = [sizeText, mimeText, modifiedText].compactMap { $0 }.joined(separator: " · ")
        return """
        <!doctype html>
        <html>
        <head>
        <meta charset="utf-8" />
        <style>
          :root { color-scheme: light dark; }
          html, body {
            margin: 0; padding: 0; width: 100%; height: 100%;
            font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", sans-serif;
            background: #f5f5f7; color: #111214;
            display: flex; align-items: center; justify-content: center;
          }
          @media (prefers-color-scheme: dark) {
            html, body { background: #16181d; color: #f4f4f6; }
            .meta, .path, .hint { color: #9ca3af; }
            .pill { background: rgba(56, 189, 248, 0.16); color: #7dd3fc; }
          }
          .card {
            display: flex; flex-direction: column; align-items: center;
            text-align: center; padding: 28px; max-width: 480px; gap: 10px;
          }
          .icon { width: 96px; height: 96px; object-fit: contain; }
          .name { font-size: 16px; font-weight: 600; word-break: break-word; }
          .meta { font-size: 12px; color: #52525b; }
          .path { font-size: 11px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; color: #71717a; word-break: break-all; }
          .pill {
            font-size: 11px; font-weight: 600; padding: 4px 10px; border-radius: 999px;
            background: rgba(3, 105, 161, 0.12); color: #0369a1;
          }
          .hint { font-size: 12px; color: #52525b; margin-top: 4px; }
        </style>
        </head>
        <body>
          <div class="card">
            \(iconTag)
            <div class="name">\(escapeHTML(name))</div>
            <div class="meta">\(escapeHTML(meta))</div>
            <div class="path">\(escapeHTML(path))</div>
            <span class="pill">Online-only in TailDrive</span>
            <div class="hint">Double-click in Finder to download and open in its default app.</div>
          </div>
        </body>
        </html>
        """
    }

    private static func imageDimensions(from data: Data) -> CGSize? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let w = props[kCGImagePropertyPixelWidth] as? CGFloat,
              let h = props[kCGImagePropertyPixelHeight] as? CGFloat,
              w > 0, h > 0 else {
            return nil
        }
        return CGSize(width: w, height: h)
    }

    private static func fileIconPNGBase64(forExtension ext: String) -> String? {
        let type = UTType(filenameExtension: ext) ?? .data
        let icon = NSWorkspace.shared.icon(for: type)
        let size = NSSize(width: 128, height: 128)
        let rep = NSBitmapImageRep(
            bitmapDataPlanes: nil,
            pixelsWide: 128,
            pixelsHigh: 128,
            bitsPerSample: 8,
            samplesPerPixel: 4,
            hasAlpha: true,
            isPlanar: false,
            colorSpaceName: .deviceRGB,
            bytesPerRow: 0,
            bitsPerPixel: 0
        )
        guard let rep else { return nil }
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
        icon.draw(in: NSRect(origin: .zero, size: size))
        NSGraphicsContext.restoreGraphicsState()
        return rep.representation(using: .png, properties: [:])?.base64EncodedString()
    }

    private static func formatDate(_ iso: String?) -> String? {
        guard let iso, !iso.isEmpty else { return nil }
        let parser = ISO8601DateFormatter()
        parser.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        let date = parser.date(from: iso) ?? ISO8601DateFormatter().date(from: iso)
        guard let date else { return nil }
        let formatter = DateFormatter()
        formatter.dateStyle = .medium
        formatter.timeStyle = .short
        return formatter.string(from: date)
    }

    private static func escapeHTML(_ raw: String) -> String {
        raw.replacingOccurrences(of: "&", with: "&amp;")
            .replacingOccurrences(of: "<", with: "&lt;")
            .replacingOccurrences(of: ">", with: "&gt;")
            .replacingOccurrences(of: "\"", with: "&quot;")
    }

    private static func logicalName(from placeholderName: String) -> String {
        let suffix = ".taildrive"
        if placeholderName.hasSuffix(suffix), placeholderName.count > suffix.count {
            return String(placeholderName.dropLast(suffix.count))
        }
        return placeholderName
    }

    private static func readStub(at url: URL) -> PreviewStubMetadata? {
        guard let data = readXattr(placeholderXattr, at: url) else { return nil }
        return try? JSONDecoder().decode(PreviewStubMetadata.self, from: data)
    }

    private static func readXattr(_ name: String, at url: URL) -> Data? {
        let size = getxattr(url.path, name, nil, 0, 0, 0)
        guard size > 0 else { return nil }
        var buffer = Data(count: size)
        let read = buffer.withUnsafeMutableBytes { ptr in
            getxattr(url.path, name, ptr.baseAddress, size, 0, 0)
        }
        guard read == size else { return nil }
        return buffer
    }
}
