#!/usr/bin/env swift
import AppKit
import Foundation

guard CommandLine.arguments.count == 2 else {
    fputs("Usage: generate-placeholder-icon.swift <output.icns>\n", stderr)
    exit(1)
}

let outputURL = URL(fileURLWithPath: CommandLine.arguments[1])
let fileManager = FileManager.default
let tempRoot = fileManager.temporaryDirectory.appendingPathComponent("taildrive-icon-" + UUID().uuidString)
let iconsetDir = tempRoot.appendingPathComponent("TailDrivePlaceholder.iconset", isDirectory: true)
try fileManager.createDirectory(at: iconsetDir, withIntermediateDirectories: true)
defer { try? fileManager.removeItem(at: tempRoot) }

func renderPlaceholderIcon(pixels: Int) -> Data {
    let size = CGFloat(pixels)
    let rep = NSBitmapImageRep(
        bitmapDataPlanes: nil,
        pixelsWide: pixels,
        pixelsHigh: pixels,
        bitsPerSample: 8,
        samplesPerPixel: 4,
        hasAlpha: true,
        isPlanar: false,
        colorSpaceName: .deviceRGB,
        bytesPerRow: 0,
        bitsPerPixel: 0
    )!
    rep.size = NSSize(width: size, height: size)

    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)

    // Translucent document sheet with folded top-right corner.
    let marginX = size * 0.14
    let marginY = size * 0.08
    let width = size - marginX * 2
    let height = size - marginY * 2
    let corner = size * 0.16
    let radius = size * 0.06

    let left = marginX
    let right = marginX + width
    let bottom = marginY
    let top = marginY + height

    let sheet = NSBezierPath()
    sheet.move(to: NSPoint(x: left + radius, y: bottom))
    sheet.line(to: NSPoint(x: right - radius, y: bottom))
    sheet.curve(to: NSPoint(x: right, y: bottom + radius),
                controlPoint1: NSPoint(x: right, y: bottom),
                controlPoint2: NSPoint(x: right, y: bottom))
    sheet.line(to: NSPoint(x: right, y: top - corner))
    sheet.line(to: NSPoint(x: right - corner, y: top))
    sheet.line(to: NSPoint(x: left + radius, y: top))
    sheet.curve(to: NSPoint(x: left, y: top - radius),
                controlPoint1: NSPoint(x: left, y: top),
                controlPoint2: NSPoint(x: left, y: top))
    sheet.line(to: NSPoint(x: left, y: bottom + radius))
    sheet.curve(to: NSPoint(x: left + radius, y: bottom),
                controlPoint1: NSPoint(x: left, y: bottom),
                controlPoint2: NSPoint(x: left, y: bottom))
    sheet.close()

    // Soft translucent sky-tinted sheet fill so placeholders visually read as "cloud-resident".
    let gradient = NSGradient(
        starting: NSColor(calibratedRed: 0.94, green: 0.98, blue: 1.0, alpha: 0.96),
        ending: NSColor(calibratedRed: 0.88, green: 0.95, blue: 0.99, alpha: 0.96)
    )!
    gradient.draw(in: sheet, angle: -90)

    NSColor(calibratedRed: 0.52, green: 0.78, blue: 0.93, alpha: 0.95).setStroke()
    sheet.lineWidth = max(1.0, size * 0.025)
    sheet.stroke()

    // Folded corner flap.
    let flap = NSBezierPath()
    flap.move(to: NSPoint(x: right - corner, y: top))
    flap.line(to: NSPoint(x: right - corner, y: top - corner))
    flap.line(to: NSPoint(x: right, y: top - corner))
    flap.close()
    NSColor(calibratedRed: 0.74, green: 0.89, blue: 0.98, alpha: 0.95).setFill()
    flap.fill()
    NSColor(calibratedRed: 0.52, green: 0.78, blue: 0.93, alpha: 0.95).setStroke()
    flap.lineWidth = max(0.75, size * 0.02)
    flap.stroke()

    // Centered sky-blue cloud download emblem.
    let badgeSize = size * 0.44
    let badgeRect = NSRect(
        x: (size - badgeSize) / 2,
        y: bottom + height * 0.22,
        width: badgeSize,
        height: badgeSize
    )
    NSColor(calibratedRed: 0.01, green: 0.41, blue: 0.63, alpha: 1.0).setFill()
    NSBezierPath(ovalIn: badgeRect).fill()

    if let symbol = NSImage(systemSymbolName: "icloud.and.arrow.down", accessibilityDescription: nil) {
        let config = NSImage.SymbolConfiguration(pointSize: badgeSize * 0.48, weight: .semibold)
        let styled = symbol.withSymbolConfiguration(config) ?? symbol
        let tinted = NSImage(size: styled.size)
        tinted.lockFocus()
        NSColor.white.set()
        let bounds = NSRect(origin: .zero, size: styled.size)
        styled.draw(in: bounds)
        bounds.fill(using: .sourceAtop)
        tinted.unlockFocus()
        let drawRect = NSRect(
            x: badgeRect.midX - styled.size.width / 2,
            y: badgeRect.midY - styled.size.height / 2,
            width: styled.size.width,
            height: styled.size.height
        )
        tinted.draw(in: drawRect)
    }

    NSGraphicsContext.restoreGraphicsState()
    return rep.representation(using: .png, properties: [:])!
}

let sizes: [(String, Int)] = [
    ("icon_16x16.png", 16),
    ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32),
    ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128),
    ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256),
    ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512),
    ("icon_512x512@2x.png", 1024),
]

for (filename, px) in sizes {
    try renderPlaceholderIcon(pixels: px).write(to: iconsetDir.appendingPathComponent(filename))
}

let iconutil = Process()
iconutil.executableURL = URL(fileURLWithPath: "/usr/bin/iconutil")
iconutil.arguments = ["-c", "icns", iconsetDir.path, "-o", outputURL.path]
try iconutil.run()
iconutil.waitUntilExit()
if iconutil.terminationStatus != 0 {
    fputs("iconutil failed with status \(iconutil.terminationStatus)\n", stderr)
    exit(iconutil.terminationStatus)
}
