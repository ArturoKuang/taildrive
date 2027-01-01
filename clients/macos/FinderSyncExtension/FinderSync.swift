import AppKit
import FinderSync
import Foundation

/// Dropbox-style macOS Finder Sync Extension for the sync folder chosen in the app, or
/// `~/TailDrive` when the app has not published a usable one.
///
/// Provides:
/// - Native sync status badges directly on files & folders in Finder:
///   - Green checkmark badge for locally synced ("Available offline") files and folders
///   - Cloud badge for 0-byte `.taildrive` placeholders and online-only folders
/// - Top-level Finder right-click context menu actions:
///   - "Make online-only" / "Make available offline"
///   - "Copy TailDrive link"
///   - "View on TailDrive Web"
///
/// Dispatches actions to the host `TailDrive.app` via the `taildrive://` custom URL scheme
/// so it works cleanly inside the App Sandbox even with ad-hoc signing.
@objc(TailDriveFinderSync)
final class TailDriveFinderSync: FIFinderSync {
    private static let onlineOnlyBadge = "online-only"
    private static let offlineBadge = "offline"
    private static let folderIconXattr = "com.taildrive.folder_icon"
    private static let tagsXattr = "com.apple.metadata:_kMDItemUserTags"

    private var folderObserver: NSObjectProtocol?

    override init() {
        super.init()
        let controller = FIFinderSyncController.default()
        watchSyncFolder()
        // The app posts this when the user picks another folder.
        folderObserver = DistributedNotificationCenter.default().addObserver(
            forName: FinderBridge.didChange, object: nil, queue: .main
        ) { [weak self] _ in self?.watchSyncFolder() }
        controller.setBadgeImage(
            Self.makeOfflineBadgeImage(),
            label: "Available offline",
            forBadgeIdentifier: Self.offlineBadge
        )
        controller.setBadgeImage(
            Self.makeOnlineOnlyBadgeImage(),
            label: "Online-only",
            forBadgeIdentifier: Self.onlineOnlyBadge
        )
    }

    private func watchSyncFolder() {
        guard let root = FinderBridge.folder() ?? Self.tailDriveRootURL() else { return }
        // Finder reports resolved paths, so a folder reached through a symlink needs both.
        let roots: Set<URL> = [root, root.resolvingSymlinksInPath()]
        let controller = FIFinderSyncController.default()
        if controller.directoryURLs != roots { controller.directoryURLs = roots }
    }

    override func requestBadgeIdentifier(for url: URL) {
        let badge = Self.isOnlineOnly(url: url) ? Self.onlineOnlyBadge : Self.offlineBadge
        FIFinderSyncController.default().setBadgeIdentifier(badge, for: url)
    }

    override func menu(for menuKind: FIMenuKind) -> NSMenu? {
        guard menuKind == .contextualMenuForItems || menuKind == .contextualMenuForContainer else {
            return nil
        }
        let targets = selectedTargets(for: menuKind)
        guard !targets.isEmpty else { return nil }

        let hasLocal = targets.contains { !Self.isOnlineOnly(url: $0) }
        let hasOnlineOnly = targets.contains { Self.isOnlineOnly(url: $0) }

        let menu = NSMenu(title: "TailDrive")

        if hasLocal {
            let item = NSMenuItem(
                title: "Make online-only",
                action: #selector(makeOnlineOnly(_:)),
                keyEquivalent: ""
            )
            item.image = NSImage(systemSymbolName: "icloud", accessibilityDescription: nil)
            menu.addItem(item)
        }

        if hasOnlineOnly {
            let item = NSMenuItem(
                title: "Make available offline",
                action: #selector(makeAvailableOffline(_:)),
                keyEquivalent: ""
            )
            item.image = NSImage(systemSymbolName: "checkmark.circle", accessibilityDescription: nil)
            menu.addItem(item)
        }

        if targets.count == 1, let single = targets.first {
            menu.addItem(.separator())
            if !Self.isDirectory(url: single) {
                let copyLink = NSMenuItem(
                    title: "Copy TailDrive link",
                    action: #selector(copyShareLink(_:)),
                    keyEquivalent: ""
                )
                copyLink.image = NSImage(systemSymbolName: "link", accessibilityDescription: nil)
                menu.addItem(copyLink)
            }
            let viewWeb = NSMenuItem(
                title: "View on TailDrive Web",
                action: #selector(viewOnWeb(_:)),
                keyEquivalent: ""
            )
            viewWeb.image = NSImage(systemSymbolName: "globe", accessibilityDescription: nil)
            menu.addItem(viewWeb)
        }

        return menu
    }

    @objc private func makeOnlineOnly(_ sender: Any?) {
        let targets = selectedTargets(for: .contextualMenuForItems)
        dispatchAction("set-sync-mode", extra: [URLQueryItem(name: "mode", value: "online_only")], urls: targets)
    }

    @objc private func makeAvailableOffline(_ sender: Any?) {
        let targets = selectedTargets(for: .contextualMenuForItems)
        dispatchAction("set-sync-mode", extra: [URLQueryItem(name: "mode", value: "offline")], urls: targets)
    }

    @objc private func copyShareLink(_ sender: Any?) {
        let targets = selectedTargets(for: .contextualMenuForItems)
        dispatchAction("copy-link", extra: [], urls: targets)
    }

    @objc private func viewOnWeb(_ sender: Any?) {
        let targets = selectedTargets(for: .contextualMenuForItems)
        dispatchAction("open-web", extra: [], urls: targets)
    }

    private func selectedTargets(for menuKind: FIMenuKind) -> [URL] {
        let controller = FIFinderSyncController.default()
        if let selected = controller.selectedItemURLs(), !selected.isEmpty {
            return selected
        }
        if let targeted = controller.targetedURL() {
            return [targeted]
        }
        return []
    }

    private func dispatchAction(_ action: String, extra: [URLQueryItem], urls: [URL]) {
        guard !urls.isEmpty else { return }
        // Signed so the app can tell this menu from any other app or page opening a link.
        guard let actionURL = FinderLink.make(
            action, extra: extra, files: urls, secret: FinderBridge.secret()
        ) else { return }
        NSWorkspace.shared.open(actionURL)
    }

    private static func tailDriveRootURL() -> URL? {
        if let pw = getpwuid(getuid()), let dir = pw.pointee.pw_dir {
            let home = String(cString: dir)
            return URL(fileURLWithPath: home, isDirectory: true)
                .appendingPathComponent("TailDrive", isDirectory: true)
        }
        return nil
    }

    private static func isDirectory(url: URL) -> Bool {
        var isDir: ObjCBool = false
        return FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir) && isDir.boolValue
    }

    private static func isOnlineOnly(url: URL) -> Bool {
        if url.pathExtension.lowercased() == "taildrive" {
            return true
        }
        if hasXattr(folderIconXattr, at: url) {
            return true
        }
        if let tagsData = readXattr(tagsXattr, at: url),
           let plist = try? PropertyListSerialization.propertyList(from: tagsData, format: nil),
           let tags = plist as? [String] {
            return tags.contains { $0.hasPrefix("Online-only") }
        }
        return false
    }

    private static func hasXattr(_ name: String, at url: URL) -> Bool {
        getxattr(url.path, name, nil, 0, 0, 0) > 0
    }

    private static func readXattr(_ name: String, at url: URL) -> Data? {
        let size = getxattr(url.path, name, nil, 0, 0, 0)
        guard size > 0 else { return nil }
        var data = Data(count: size)
        let read = data.withUnsafeMutableBytes { ptr in
            getxattr(url.path, name, ptr.baseAddress, size, 0, 0)
        }
        return read == size ? data : nil
    }

    private static func makeOfflineBadgeImage() -> NSImage {
        let size = NSSize(width: 64, height: 64)
        let image = NSImage(size: size)
        image.lockFocus()
        defer { image.unlockFocus() }

        let outer = NSRect(x: 4, y: 4, width: 56, height: 56)
        NSColor.white.setFill()
        NSBezierPath(ovalIn: outer).fill()

        let inner = outer.insetBy(dx: 4, dy: 4)
        NSColor(calibratedRed: 0.09, green: 0.64, blue: 0.29, alpha: 1.0).setFill()
        NSBezierPath(ovalIn: inner).fill()

        if let sym = NSImage(systemSymbolName: "checkmark", accessibilityDescription: "Available offline") {
            let cfg = NSImage.SymbolConfiguration(pointSize: 24, weight: .bold)
            let styled = sym.withSymbolConfiguration(cfg) ?? sym
            let tinted = tint(styled, color: .white)
            let drawRect = NSRect(
                x: inner.midX - styled.size.width / 2,
                y: inner.midY - styled.size.height / 2,
                width: styled.size.width,
                height: styled.size.height
            )
            tinted.draw(in: drawRect)
        }
        return image
    }

    private static func makeOnlineOnlyBadgeImage() -> NSImage {
        let size = NSSize(width: 64, height: 64)
        let image = NSImage(size: size)
        image.lockFocus()
        defer { image.unlockFocus() }

        let outer = NSRect(x: 4, y: 4, width: 56, height: 56)
        NSColor.white.setFill()
        NSBezierPath(ovalIn: outer).fill()

        let inner = outer.insetBy(dx: 4, dy: 4)
        NSColor(calibratedRed: 0.42, green: 0.47, blue: 0.54, alpha: 1.0).setFill()
        NSBezierPath(ovalIn: inner).fill()

        if let sym = NSImage(systemSymbolName: "icloud.fill", accessibilityDescription: "Online-only") {
            let cfg = NSImage.SymbolConfiguration(pointSize: 22, weight: .semibold)
            let styled = sym.withSymbolConfiguration(cfg) ?? sym
            let tinted = tint(styled, color: .white)
            let drawRect = NSRect(
                x: inner.midX - styled.size.width / 2,
                y: inner.midY - styled.size.height / 2,
                width: styled.size.width,
                height: styled.size.height
            )
            tinted.draw(in: drawRect)
        }
        return image
    }

    private static func tint(_ image: NSImage, color: NSColor) -> NSImage {
        let out = NSImage(size: image.size)
        out.lockFocus()
        color.set()
        let rect = NSRect(origin: .zero, size: image.size)
        image.draw(in: rect)
        rect.fill(using: .sourceAtop)
        out.unlockFocus()
        return out
    }
}
