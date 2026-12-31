import Foundation
@testable import TailDriveSyncKit
import XCTest

@MainActor
final class FinderLinkTests: XCTestCase {
    private let secret = Data(repeating: 7, count: 32)
    private let file = URL(fileURLWithPath: "/Users/me/Drive/C++ & cafe\u{301}.txt")
    private let now = Date(timeIntervalSince1970: 1_800_000_000)

    private func link(_ action: String = "set-sync-mode", secret: Data?) throws -> URL {
        let extra = action == "set-sync-mode" ? [URLQueryItem(name: "mode", value: "online_only")] : []
        return try XCTUnwrap(FinderLink.make(action, extra: extra, files: [file], secret: secret, now: now))
    }

    /// Returns (asked, ran) for one link.
    private func open(
        _ url: URL, in gate: FinderLinkGate, agree: Bool = false, after delay: TimeInterval = 0
    ) -> (asked: Bool, ran: Bool) {
        var result = (asked: false, ran: false)
        gate.handle(url, now: now.addingTimeInterval(delay)) { _ in
            result.asked = true
            return agree
        } run: { _ in result.ran = true }
        return result
    }

    func testLinksFromElsewhereOnlyRunWhenTheUserAgrees() throws {
        let secret = self.secret
        for action in ["set-sync-mode", "copy-link"] {
            let gate = FinderLinkGate(secret: { secret })
            let plain = try link(action, secret: nil)
            XCTAssertTrue(open(plain, in: gate) == (true, false))
            XCTAssertTrue(open(plain, in: gate, agree: true) == (true, true))

            let forged = try link(action, secret: Data(repeating: 8, count: 32))
            XCTAssertTrue(open(forged, in: gate) == (true, false))
            XCTAssertTrue(open(try link(action, secret: secret), in: FinderLinkGate(secret: { nil })) == (true, false))
        }
    }

    func testFinderMenuLinksRunOnceWithoutAPrompt() throws {
        let secret = self.secret
        let gate = FinderLinkGate(secret: { secret })
        for action in ["set-sync-mode", "copy-link"] {
            let signed = try link(action, secret: secret)
            XCTAssertTrue(open(signed, in: gate) == (false, true))
            XCTAssertTrue(open(signed, in: gate) == (true, false), "a replayed link must ask")
        }
    }

    func testChangedOrExpiredSignedLinksAsk() throws {
        let secret = self.secret
        let gate = FinderLinkGate(secret: { secret })
        let signed = try link(secret: secret)
        XCTAssertTrue(open(signed, in: gate, after: 61) == (true, false))
        XCTAssertTrue(open(signed, in: gate, after: -6) == (true, false))
        let text = signed.absoluteString
        for changed in [
            text.replacingOccurrences(of: "online_only", with: "offline"),
            text.replacingOccurrences(of: "/Drive/", with: "/Other/"),
            text.replacingOccurrences(of: "mode=", with: "local=/tmp/x&mode="),
            text + "&local=/tmp/x",
        ] {
            XCTAssertNotEqual(changed, text)
            XCTAssertTrue(open(try XCTUnwrap(URL(string: changed)), in: gate) == (true, false), changed)
        }
        XCTAssertTrue(open(signed, in: gate) == (false, true))
    }

    func testMalformedLinksAreIgnoredAndOnlyOneQuestionIsShown() throws {
        let gate = FinderLinkGate(secret: { nil })
        for text in ["taildrive://set-sync-mode?local=/a", "taildrive://set-sync-mode?mode=x&local=/a",
                     "taildrive://copy-link", "taildrive://copy-link?local=a", "taildrive://other?local=/a"] {
            XCTAssertTrue(open(try XCTUnwrap(URL(string: text)), in: gate, agree: true) == (false, false), text)
        }
        let plain = try link(secret: nil)
        var nested = (asked: true, ran: true)
        gate.handle(plain, now: now) { _ in
            nested = open(plain, in: gate, agree: true)
            return false
        } run: { _ in XCTFail("declined") }
        XCTAssertTrue(nested == (false, false))
    }

    func testPublishedFolderCanChangeAndUnusableValuesAreRejected() throws {
        let domain = "com.taildrive.tests.finder.\(UUID().uuidString)"
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer {
            for key in ["TailDriveSyncFolder", "TailDriveLinkSecret"] {
                CFPreferencesSetAppValue(key as CFString, nil, domain as CFString)
            }
            CFPreferencesAppSynchronize(domain as CFString)
            try? FileManager.default.removeItem(at: root)
        }
        XCTAssertNil(FinderBridge.folder(domain: domain))
        XCTAssertNil(FinderBridge.secret(domain: domain))

        FinderBridge.publish(folder: root, domain: domain)
        XCTAssertEqual(FinderBridge.folder(domain: domain)?.path, root.standardizedFileURL.path)
        let secret = try XCTUnwrap(FinderBridge.secret(domain: domain))

        let unmounted = URL(fileURLWithPath: "/Volumes/\(UUID().uuidString)/Drive")
        FinderBridge.publish(folder: unmounted, domain: domain)
        XCTAssertEqual(FinderBridge.folder(domain: domain)?.path, unmounted.path)
        XCTAssertEqual(FinderBridge.secret(domain: domain), secret, "changing the folder keeps the secret")

        let file = root.appendingPathComponent("file")
        try Data().write(to: file)
        for value in ["", "relative", "/", file.path, 7] as [Any] {
            CFPreferencesSetAppValue(
                "TailDriveSyncFolder" as CFString, value as CFPropertyList, domain as CFString
            )
            XCTAssertNil(FinderBridge.folder(domain: domain), "\(value)")
        }
    }
}
