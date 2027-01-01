import CryptoKit
import Foundation

// Compiled into both the app and the sandboxed Finder extension (see scripts/package-macos.sh),
// so this file may use only Foundation and CryptoKit.

/// Settings the app shares with its Finder extension through a small preferences domain.
/// The extension can read this domain only because its entitlements name it. Other sandboxed
/// apps and web pages cannot read it.
public enum FinderBridge {
    public static let domain = "com.taildrive.macos.finder"
    public static let didChange = Notification.Name("com.taildrive.macos.finder.changed")
    private static let folderKey = "TailDriveSyncFolder"
    private static let secretKey = "TailDriveLinkSecret"

    /// Called by the app only. Keeps an existing secret, so a link that launches the app still verifies.
    public static func publish(folder: URL, domain: String = domain) {
        set(folder.standardizedFileURL.path, for: folderKey, domain: domain)
        if secret(domain: domain) == nil {
            set(SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }, for: secretKey, domain: domain)
        }
        CFPreferencesAppSynchronize(domain as CFString)
        // Carries no data. The extension rereads the preferences when it arrives.
        DistributedNotificationCenter.default().postNotificationName(
            didChange, object: nil, userInfo: nil, deliverImmediately: true
        )
    }

    /// The published sync folder, or nil if the value is missing or unusable. A folder that does
    /// not exist right now is still returned, because its volume may be mounted later.
    public static func folder(domain: String = domain) -> URL? {
        guard let path = value(folderKey, domain: domain) as? String, path.hasPrefix("/"), !path.contains("\0") else {
            return nil
        }
        let url = URL(fileURLWithPath: path, isDirectory: true).standardizedFileURL
        var isDirectory: ObjCBool = false
        let exists = FileManager.default.fileExists(atPath: url.path, isDirectory: &isDirectory)
        return url.path == "/" || (exists && !isDirectory.boolValue) ? nil : url
    }

    public static func secret(domain: String = domain) -> Data? {
        guard let data = value(secretKey, domain: domain) as? Data, data.count == 32 else { return nil }
        return data
    }

    private static func value(_ key: String, domain: String) -> Any? {
        CFPreferencesAppSynchronize(domain as CFString)
        return CFPreferencesCopyAppValue(key as CFString, domain as CFString)
    }

    private static func set(_ value: Any, for key: String, domain: String) {
        CFPreferencesSetAppValue(key as CFString, value as CFPropertyList, domain as CFString)
    }
}

public enum FinderLinkAction: Equatable {
    case setSyncMode([URL], onlineOnly: Bool)
    case copyShareLink(URL)
    case openWeb(URL)
}

/// A `taildrive://` link. Any app or web page can open one, so only links signed with the shared
/// secret count as coming from our Finder extension.
public enum FinderLink {
    static let maxAge: TimeInterval = 60
    private static let signatureName = "sig"

    public static func make(
        _ action: String, extra: [URLQueryItem], files: [URL], secret: Data?,
        now: Date = Date(), nonce: String = UUID().uuidString
    ) -> URL? {
        var components = URLComponents()
        components.scheme = "taildrive"
        components.host = action
        var items = extra + files.map { URLQueryItem(name: "local", value: $0.path) }
        if let secret {
            items.append(URLQueryItem(name: "time", value: String(Int(now.timeIntervalSince1970))))
            items.append(URLQueryItem(name: "nonce", value: nonce))
            guard let message = message(action, items) else { return nil }
            let code = HMAC<SHA256>.authenticationCode(for: message, using: SymmetricKey(data: secret))
            items.append(URLQueryItem(name: signatureName, value: Data(code).base64EncodedString()))
        }
        components.queryItems = items
        return components.url
    }

    static func action(of url: URL) -> FinderLinkAction? {
        guard url.scheme?.lowercased() == "taildrive",
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
        let items = components.queryItems ?? []
        let files = items.filter { $0.name == "local" }.compactMap(\.value)
        guard let first = files.first, files.allSatisfy({ $0.hasPrefix("/") }) else { return nil }
        switch components.host?.lowercased() {
        case "set-sync-mode":
            let urls = files.map { URL(fileURLWithPath: $0) }
            switch items.first(where: { $0.name == "mode" })?.value {
            case "online_only": return .setSyncMode(urls, onlineOnly: true)
            case "offline": return .setSyncMode(urls, onlineOnly: false)
            default: return nil
            }
        case "copy-link": return .copyShareLink(URL(fileURLWithPath: first))
        case "open-web": return .openWeb(URL(fileURLWithPath: first))
        default: return nil
        }
    }

    /// Returns the nonce if the link carries a valid, recent signature.
    static func verifiedNonce(of url: URL, secret: Data?, now: Date) -> String? {
        guard let secret, let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let action = components.host?.lowercased(),
              var items = components.queryItems, let last = items.popLast(), last.name == signatureName,
              let signature = last.value.flatMap({ Data(base64Encoded: $0) }),
              let message = message(action, items),
              HMAC<SHA256>.isValidAuthenticationCode(
                  signature, authenticating: message, using: SymmetricKey(data: secret)
              ),
              let time = items.first(where: { $0.name == "time" })?.value.flatMap(TimeInterval.init),
              (-5...maxAge).contains(now.timeIntervalSince1970 - time) else { return nil }
        return items.first { $0.name == "nonce" }?.value
    }

    private static func message(_ action: String, _ items: [URLQueryItem]) -> Data? {
        try? JSONEncoder().encode([action] + items.flatMap { [$0.name, $0.value ?? ""] })
    }
}

/// Decides whether a link may act. A link from our Finder extension runs once without a prompt.
/// Any other link that changes something runs only if the user agrees.
@MainActor
public final class FinderLinkGate {
    private let secret: () -> Data?
    private var usedNonces: [String: Date] = [:]
    private var isAsking = false

    public init(secret: @escaping () -> Data? = { FinderBridge.secret() }) {
        self.secret = secret
    }

    public func handle(
        _ url: URL, now: Date = Date(),
        confirm: (FinderLinkAction) -> Bool,
        run: (FinderLinkAction) -> Void
    ) {
        guard let action = FinderLink.action(of: url) else { return }
        if case .openWeb = action { return run(action) }  // Only opens the user's own server page.

        usedNonces = usedNonces.filter { now.timeIntervalSince($0.value) <= FinderLink.maxAge * 2 }
        if let nonce = FinderLink.verifiedNonce(of: url, secret: secret(), now: now), usedNonces[nonce] == nil {
            usedNonces[nonce] = now
            return run(action)
        }
        // A page can open many links. Drop the rest while one question is on screen.
        guard !isAsking else { return }
        isAsking = true
        defer { isAsking = false }
        if confirm(action) { run(action) }
    }
}
