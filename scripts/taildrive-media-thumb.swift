import AVFoundation
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

// Headless macOS media thumbnail generator for videos (MP4/MOV/M4V/etc.), PDFs, and
// Apple-native images (HEIC/HEIF/RAW). Uses only CoreGraphics, ImageIO, and AVFoundation
// — no WindowServer or QuickLook GUI dependency, so it works reliably under LaunchAgents/SSH.
//
// Usage: taildrive-media-thumb <input-path> <output-jpg-path> <max-dimension-px>

guard CommandLine.arguments.count == 4,
      let maxPx = Int(CommandLine.arguments[3]), maxPx > 0 else {
    fputs("Usage: taildrive-media-thumb <input> <output.jpg> <max-px>\n", stderr)
    exit(2)
}

let inputURL = URL(fileURLWithPath: CommandLine.arguments[1])
let outputURL = URL(fileURLWithPath: CommandLine.arguments[2])
let ext = inputURL.pathExtension.lowercased()

func writeJPEG(_ cgImage: CGImage, to url: URL) -> Bool {
    guard let dest = CGImageDestinationCreateWithURL(
        url as CFURL,
        UTType.jpeg.identifier as CFString,
        1,
        nil
    ) else {
        return false
    }
    let options: [CFString: Any] = [
        kCGImageDestinationLossyCompressionQuality: 0.78,
    ]
    CGImageDestinationAddImage(dest, cgImage, options as CFDictionary)
    return CGImageDestinationFinalize(dest)
}

func renderVideoThumbnail(url: URL, maxPx: Int) -> CGImage? {
    let asset = AVURLAsset(url: url)
    let generator = AVAssetImageGenerator(asset: asset)
    generator.appliesPreferredTrackTransform = true
    generator.maximumSize = CGSize(width: maxPx, height: maxPx)
    let candidates = [
        CMTime(seconds: 0.5, preferredTimescale: 600),
        CMTime.zero,
    ]
    for time in candidates {
        if let cg = try? generator.copyCGImage(at: time, actualTime: nil) {
            return cg
        }
    }
    return nil
}

func renderPDFThumbnail(url: URL, maxPx: Int) -> CGImage? {
    guard let doc = CGPDFDocument(url as CFURL),
          let page = doc.page(at: 1) else {
        return nil
    }
    let box = page.getBoxRect(.mediaBox)
    guard box.width > 0, box.height > 0 else { return nil }
    let scale = min(CGFloat(maxPx) / box.width, CGFloat(maxPx) / box.height, 2.0)
    let width = max(1, Int((box.width * scale).rounded()))
    let height = max(1, Int((box.height * scale).rounded()))
    guard let ctx = CGContext(
        data: nil,
        width: width,
        height: height,
        bitsPerComponent: 8,
        bytesPerRow: 0,
        space: CGColorSpaceCreateDeviceRGB(),
        bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue
    ) else {
        return nil
    }
    ctx.setFillColor(red: 1, green: 1, blue: 1, alpha: 1)
    ctx.fill(CGRect(x: 0, y: 0, width: width, height: height))
    ctx.scaleBy(x: scale, y: scale)
    ctx.translateBy(x: -box.origin.x, y: -box.origin.y)
    ctx.drawPDFPage(page)
    return ctx.makeImage()
}

func renderImageIOThumbnail(url: URL, maxPx: Int) -> CGImage? {
    guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else {
        return nil
    }
    let options: [CFString: Any] = [
        kCGImageSourceCreateThumbnailFromImageAlways: true,
        kCGImageSourceCreateThumbnailWithTransform: true,
        kCGImageSourceThumbnailMaxPixelSize: maxPx,
    ]
    return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary)
}

let videoExts: Set<String> = ["mp4", "mov", "m4v", "webm", "mkv", "avi", "3gp", "mts"]
let image: CGImage?
if ext == "pdf" {
    image = renderPDFThumbnail(url: inputURL, maxPx: maxPx)
} else if videoExts.contains(ext) {
    image = renderVideoThumbnail(url: inputURL, maxPx: maxPx)
} else {
    image = renderImageIOThumbnail(url: inputURL, maxPx: maxPx)
}

guard let cgImage = image, writeJPEG(cgImage, to: outputURL) else {
    exit(1)
}
