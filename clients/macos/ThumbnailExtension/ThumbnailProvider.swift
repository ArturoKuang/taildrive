import AppKit
import CoreGraphics
import Foundation
import ImageIO
import QuickLookThumbnailing
import UniformTypeIdentifiers

private struct MinimalStub: Decodable {
    let name: String
    let mime: String?
}

/// Native macOS Quick Look Thumbnail Provider for 0-byte `.taildrive` online-only placeholders.
///
/// Runs sandboxed inside `com.apple.quicklook.ThumbnailsAgent` (no network access needed):
/// 1. Reads the compact JPEG thumbnail stored in `com.taildrive.thumbnail` xattr (written by
///    `TailDrive.app` during sync) and draws it with a crisp sky-blue cloud badge (plus a
///    translucent play badge for videos).
/// 2. Falls back to the native macOS file-type icon for the logical extension (e.g., `.pdf`,
///    `.mp3`, `.md`, `.zip`) with the same cloud badge when no media thumbnail is present.
@objc(TailDriveThumbnailProvider)
final class TailDriveThumbnailProvider: QLThumbnailProvider {
    private static let placeholderXattr = "com.taildrive.placeholder"
    private static let thumbnailXattr = "com.taildrive.thumbnail"

    private static let videoExtensions: Set<String> = [
        "mp4", "mov", "m4v", "webm", "mkv", "avi", "3gp", "mts",
    ]

    override func provideThumbnail(
        for request: QLFileThumbnailRequest,
        _ handler: @escaping (QLThumbnailReply?, Error?) -> Void
    ) {
        let url = request.fileURL
        let maxSize = request.maximumSize
        let minSize = request.minimumSize
        let requestScale = request.scale
        let stub = Self.readStub(at: url)
        let logicalName = stub?.name ?? Self.logicalName(from: url.lastPathComponent)
        let logicalExt = URL(fileURLWithPath: logicalName).pathExtension.lowercased()
        let isVideo = (stub?.mime?.lowercased().hasPrefix("video/") ?? false)
            || Self.videoExtensions.contains(logicalExt)

        if let thumbData = Self.readXattr(Self.thumbnailXattr, at: url),
           let source = CGImageSourceCreateWithData(thumbData as CFData, nil),
           let cgImage = CGImageSourceCreateImageAtIndex(source, 0, nil) {
            let fitted = Self.canvasSize(
                imageWidth: CGFloat(cgImage.width),
                imageHeight: CGFloat(cgImage.height),
                minimum: minSize,
                maximum: maxSize
            )
            // Use currentContextDrawing so QuickLookThumbnailing configures both the Retina CTM
            // (`scale * w`, `scale * h`) and an AppKit `NSGraphicsContext` on the main thread.
            let reply = QLThumbnailReply(contextSize: fitted) { () -> Bool in
                guard let ctx = NSGraphicsContext.current?.cgContext else { return false }
                Self.drawMediaThumbnail(
                    in: ctx,
                    size: fitted,
                    requestScale: requestScale,
                    image: cgImage,
                    isVideo: isVideo
                )
                return true
            }
            handler(reply, nil)
            return
        }

        // Non-media file or thumbnail not yet populated: draw native file-type icon + cloud badge.
        let side = min(maxSize.width, maxSize.height)
        let canvas = CGSize(
            width: max(1, max(side, min(minSize.width, maxSize.width)).rounded()),
            height: max(1, max(side, min(minSize.height, maxSize.height)).rounded())
        )
        let fileType = UTType(filenameExtension: logicalExt) ?? .data
        let icon = NSWorkspace.shared.icon(for: fileType)
        let reply = QLThumbnailReply(contextSize: canvas) { () -> Bool in
            guard let ctx = NSGraphicsContext.current?.cgContext else { return false }
            Self.drawFallbackIcon(
                in: ctx,
                size: canvas,
                requestScale: requestScale,
                icon: icon
            )
            return true
        }
        handler(reply, nil)
    }

    private static func drawMediaThumbnail(
        in ctx: CGContext,
        size: CGSize,
        requestScale: CGFloat,
        image: CGImage,
        isVideo: Bool
    ) {
        ctx.saveGState()
        defer { ctx.restoreGState() }
        normalizeScale(in: ctx, logicalSize: size, requestScale: requestScale)

        // Fill 100% edge-to-edge with no corner clipping so Finder's thumbnail framing never
        // exposes a white backing card behind transparent corners or borders.
        let rect = CGRect(origin: .zero, size: size)
        let drawRect = aspectFillRect(
            imageWidth: CGFloat(image.width),
            imageHeight: CGFloat(image.height),
            in: rect
        )
        ctx.saveGState()
        ctx.clip(to: rect)
        ctx.interpolationQuality = .high
        ctx.draw(image, in: drawRect)
        ctx.restoreGState()

        if isVideo {
            drawVideoPlayBadge(in: ctx, size: size)
        }
        drawCloudBadge(in: ctx, size: size)
    }

    private static func drawFallbackIcon(
        in ctx: CGContext,
        size: CGSize,
        requestScale: CGFloat,
        icon: NSImage
    ) {
        ctx.saveGState()
        defer { ctx.restoreGState() }
        normalizeScale(in: ctx, logicalSize: size, requestScale: requestScale)

        let rect = CGRect(origin: .zero, size: size)
        let graphics = NSGraphicsContext(cgContext: ctx, flipped: false)
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = graphics
        icon.draw(in: rect)
        NSGraphicsContext.restoreGraphicsState()

        drawCloudBadge(in: ctx, size: size)
    }

    /// Ensures logical coordinates `(0, 0, logicalSize.width, logicalSize.height)` always map
    /// 100% edge-to-edge across the backing context — whether backed by a `CGBitmapContext`
    /// (`ctx.width > 0`), an `IOSurface` context (`ctx.width == 0`, clip rect in pixel/user space),
    /// or an unscaled identity CTM on Retina displays.
    private static func normalizeScale(
        in ctx: CGContext,
        logicalSize: CGSize,
        requestScale: CGFloat
    ) {
        guard logicalSize.width > 0, logicalSize.height > 0 else { return }

        let scaleX: CGFloat
        let scaleY: CGFloat
        if ctx.width > 0, ctx.height > 0 {
            let userSize = ctx.convertToUserSpace(
                CGSize(width: CGFloat(ctx.width), height: CGFloat(ctx.height))
            )
            scaleX = abs(userSize.width) / logicalSize.width
            scaleY = abs(userSize.height) / logicalSize.height
        } else {
            let clip = ctx.boundingBoxOfClipPath
            if !clip.isNull, !clip.isInfinite, clip.width > 0, clip.height > 0 {
                scaleX = clip.width / logicalSize.width
                scaleY = clip.height / logicalSize.height
            } else if requestScale > 0 {
                let ctm = ctx.ctm
                let currentX = hypot(ctm.a, ctm.b)
                let currentY = hypot(ctm.c, ctm.d)
                scaleX = currentX > 0.01 ? requestScale / currentX : requestScale
                scaleY = currentY > 0.01 ? requestScale / currentY : requestScale
            } else {
                return
            }
        }

        guard scaleX.isFinite, scaleY.isFinite, scaleX > 0.01, scaleY > 0.01 else {
            return
        }
        if abs(scaleX - 1.0) > 0.001 || abs(scaleY - 1.0) > 0.001 {
            ctx.scaleBy(x: scaleX, y: scaleY)
        }
    }

    private static func drawVideoPlayBadge(in ctx: CGContext, size: CGSize) {
        let diameter = max(18, min(size.width, size.height) * 0.28)
        let circle = CGRect(
            x: (size.width - diameter) / 2,
            y: (size.height - diameter) / 2,
            width: diameter,
            height: diameter
        )
        ctx.saveGState()
        ctx.setFillColor(CGColor(red: 0.06, green: 0.09, blue: 0.14, alpha: 0.68))
        ctx.fillEllipse(in: circle)
        ctx.setStrokeColor(CGColor(red: 1, green: 1, blue: 1, alpha: 0.85))
        ctx.setLineWidth(max(1.0, diameter * 0.05))
        ctx.strokeEllipse(in: circle.insetBy(dx: 0.5, dy: 0.5))

        let tri = CGMutablePath()
        let cx = circle.midX
        let cy = circle.midY
        let r = diameter * 0.24
        tri.move(to: CGPoint(x: cx - r * 0.55, y: cy + r * 0.9))
        tri.addLine(to: CGPoint(x: cx + r * 1.05, y: cy))
        tri.addLine(to: CGPoint(x: cx - r * 0.55, y: cy - r * 0.9))
        tri.closeSubpath()
        ctx.addPath(tri)
        ctx.setFillColor(CGColor(red: 1, green: 1, blue: 1, alpha: 0.96))
        ctx.fillPath()
        ctx.restoreGState()
    }

    private static func drawCloudBadge(in ctx: CGContext, size: CGSize) {
        let minSide = min(size.width, size.height)
        guard minSide >= 24 else { return }
        let diameter = max(14, min(minSide * 0.28, 56))
        let margin = max(3, minSide * 0.045)
        let badgeRect = CGRect(
            x: size.width - diameter - margin,
            y: margin,
            width: diameter,
            height: diameter
        )

        ctx.saveGState()
        // Outer white ring for legibility against dark or busy photo corners.
        ctx.setFillColor(CGColor(red: 1, green: 1, blue: 1, alpha: 0.95))
        ctx.fillEllipse(in: badgeRect)

        let inset = max(1.5, diameter * 0.08)
        let inner = badgeRect.insetBy(dx: inset, dy: inset)
        ctx.setFillColor(CGColor(red: 0.01, green: 0.41, blue: 0.63, alpha: 1.0))
        ctx.fillEllipse(in: inner)

        // Draw white SF Symbol cloud-download glyph inside the circle at full Retina crispness.
        let graphics = NSGraphicsContext(cgContext: ctx, flipped: false)
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = graphics
        if let symbol = NSImage(
            systemSymbolName: "icloud.and.arrow.down",
            accessibilityDescription: "Online-only"
        ) {
            let pointSize = max(8, inner.width * 0.48)
            let config = NSImage.SymbolConfiguration(pointSize: pointSize, weight: .semibold)
                .applying(NSImage.SymbolConfiguration(paletteColors: [.white]))
            let styled = symbol.withSymbolConfiguration(config) ?? symbol
            let drawRect = NSRect(
                x: inner.midX - styled.size.width / 2,
                y: inner.midY - styled.size.height / 2,
                width: styled.size.width,
                height: styled.size.height
            )
            styled.draw(in: drawRect)
        }
        NSGraphicsContext.restoreGraphicsState()
        ctx.restoreGState()
    }

    private static func canvasSize(
        imageWidth: CGFloat,
        imageHeight: CGFloat,
        minimum: CGSize,
        maximum: CGSize
    ) -> CGSize {
        guard imageWidth > 0, imageHeight > 0, maximum.width > 0, maximum.height > 0 else {
            return maximum
        }
        let scale = min(maximum.width / imageWidth, maximum.height / imageHeight)
        let fitW = max(1, (imageWidth * scale).rounded())
        let fitH = max(1, (imageHeight * scale).rounded())
        let minW = min(max(0, minimum.width), maximum.width)
        let minH = min(max(0, minimum.height), maximum.height)
        return CGSize(
            width: max(fitW, minW.rounded(.up)),
            height: max(fitH, minH.rounded(.up))
        )
    }

    private static func aspectFillRect(
        imageWidth: CGFloat,
        imageHeight: CGFloat,
        in target: CGRect
    ) -> CGRect {
        guard imageWidth > 0, imageHeight > 0, target.width > 0, target.height > 0 else {
            return target
        }
        let scale = max(target.width / imageWidth, target.height / imageHeight)
        let width = imageWidth * scale
        let height = imageHeight * scale
        return CGRect(
            x: target.midX - width / 2,
            y: target.midY - height / 2,
            width: width,
            height: height
        )
    }

    private static func logicalName(from placeholderName: String) -> String {
        let suffix = ".taildrive"
        if placeholderName.hasSuffix(suffix), placeholderName.count > suffix.count {
            return String(placeholderName.dropLast(suffix.count))
        }
        return placeholderName
    }

    private static func readStub(at url: URL) -> MinimalStub? {
        guard let data = readXattr(placeholderXattr, at: url) else { return nil }
        return try? JSONDecoder().decode(MinimalStub.self, from: data)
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
