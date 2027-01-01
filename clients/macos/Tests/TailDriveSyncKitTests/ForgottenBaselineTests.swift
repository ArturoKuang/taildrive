import Foundation
import TailDriveFFI
@testable import TailDriveSyncKit
import XCTest

/// Fails uploads without sending them.
private final class RefusingClient: TailDriveFfiClient, @unchecked Sendable {
    var error: FfiError?
    var beforeSending: (() throws -> Void)?

    override func uploadWithProgress(
        remotePath: String, localFilePath: String, ifMatch: String?, observer: TransferObserver?
    ) throws -> UploadResult {
        if let error { throw error }
        try beforeSending?()
        return try super.uploadWithProgress(
            remotePath: remotePath, localFilePath: localFilePath, ifMatch: ifMatch, observer: observer
        )
    }
}

/// What the baseline must forget, so that a file missing on this Mac is not deleted from the server
/// unless the user removed that version here.
extension TailDriveSyncKitTests {
    private func stateFile(_ rig: Rig) throws -> URL {
        try XCTUnwrap(FileManager.default.contentsOfDirectory(
            at: rig.root.appendingPathComponent("state"), includingPropertiesForKeys: nil
        ).first)
    }

    private func checkpoint(_ rig: Rig) throws -> Checkpoint {
        try JSONDecoder().decode(Checkpoint.self, from: Data(contentsOf: stateFile(rig)))
    }

    private func editCheckpoint(_ rig: Rig, _ edit: (inout Checkpoint) -> Void) throws {
        var saved = try checkpoint(rig)
        edit(&saved)
        try JSONEncoder().encode(saved).write(to: stateFile(rig))
    }

    private func text(_ rig: Rig, _ path: String) -> String? {
        try? String(contentsOf: rig.folder.appendingPathComponent(path), encoding: .utf8)
    }

    // MARK: A folder that is set aside

    func testFolderSetAsideForgetsEverythingInIt() throws {
        try withRig { rig in
            try rig.seed("docs/child.txt", "v1")
            try rig.seed("docs/sub/deep.txt", "deep")
            try rig.seed("docs-other/keep.txt", "keep")
            try cycles(rig.worker())
            try editCheckpoint(rig) { saved in
                saved.hydratedPaths = ["docs/child.txt"]
                saved.hydratedAt = ["docs/child.txt": Date()]
                saved.recent = ["docs/child.txt"]
                saved.sentUploads = ["docs/sub/deep.txt": [.init(sha256: "00", at: Date())]]
            }
            let worker = try rig.worker()
            try Data("v2".utf8).write(to: rig.folder.appendingPathComponent("docs/child.txt"))
            _ = try rig.client.deletePath(path: "docs", recursive: true)
            try rig.put("docs", "a file now")

            try worker.sync { _ in }
            let saved = try checkpoint(rig)
            let known = Set(saved.files.keys).union(saved.folders).union(saved.hydratedPaths)
                .union(saved.hydratedAt.keys).union(saved.recent).union(saved.sentUploads.keys)
            XCTAssertEqual(known.filter { $0 == "docs" || $0.hasPrefix("docs/") }, [])
            XCTAssertNotNil(saved.files["docs-other/keep.txt"])

            _ = try rig.client.deletePath(path: "docs", recursive: false)
            try rig.seed("docs/child.txt", "v1")
            try rig.seed("docs/sub/deep.txt", "deep")
            try cycles(worker, 3)

            let texts = try rig.remoteTexts()
            XCTAssertEqual(texts["docs/child.txt"], "v1", "\(texts)")
            XCTAssertEqual(texts["docs/sub/deep.txt"], "deep", "\(texts)")
            XCTAssertEqual(text(rig, "docs/child.txt"), "v1")
            let copy = try XCTUnwrap(texts.keys.first { $0.hasPrefix("docs (conflict ") && $0.hasSuffix("/child.txt") })
            XCTAssertEqual(texts[copy], "v2")
            XCTAssertEqual(text(rig, copy), "v2")
        }
    }

    // MARK: Uploads whose outcome is known

    /// `body` gets a synced file that was edited to "mine", whose upload then failed with `error`.
    private func withFailedUpload(
        _ error: FfiError, _ body: (Rig, RefusingClient, SyncWorker, _ file: URL) throws -> Void
    ) throws {
        try withRig { rig in
            let client = try RefusingClient(baseUrl: rig.server.absoluteString, bearerToken: "phase4a-test-token")
            let own = Rig(client: client, server: rig.server, root: rig.root)
            try rig.seed("a.txt", "old")
            try rig.seed("other.txt", "other")
            let worker = try own.worker()
            try cycles(worker)
            let file = rig.folder.appendingPathComponent("a.txt")
            try Data("mine".utf8).write(to: file)
            client.error = error
            try? worker.sync { _ in }
            client.error = nil
            // `rig` stands for the other device from here on.
            try body(rig, client, worker, file)
        }
    }

    /// Another device stores the same content as the failed upload while this Mac deletes the file.
    private func checkOtherDevicesFileSurvives(_ rig: Rig, _ worker: SyncWorker, _ file: URL, _ name: String) throws {
        try rig.put("a.txt", "mine", replacing: rig.etag("a.txt"))
        try FileManager.default.removeItem(at: file)
        try cycles(worker, 3)
        XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "mine", "other.txt": "other"], name)
        XCTAssertEqual(text(rig, "a.txt"), "mine", name)
    }

    private func http(_ status: UInt16, _ code: String) -> FfiError {
        .Http(status: status, code: code, message: "\(status) \(code)", retryable: false)
    }

    func testARevertedEditIsNoLongerThisMacsUpload() throws {
        try withFailedUpload(.Transport(message: "offline", retryable: true)) { rig, _, worker, file in
            XCTAssertNotNil(try checkpoint(rig).sentUploads["a.txt"])
            try Data("old".utf8).write(to: file)
            try cycles(worker)
            XCTAssertEqual(try checkpoint(rig).sentUploads["a.txt"]?.map(\.reverted), [true])
            try checkOtherDevicesFileSurvives(rig, worker, file, "reverted")
        }
    }

    /// The server saves the cancelled "mine" after the user went back to "old", which has the ETag
    /// that the upload named.
    private func checkBothVersionsSurvive(_ rig: Rig, _ worker: SyncWorker, _ name: String) throws {
        try rig.put("a.txt", "mine", replacing: rig.etag("a.txt"))
        try cycles(worker, 3)
        let texts = try rig.remoteTexts().filter { $0.key != "other.txt" }
        XCTAssertEqual(texts["a.txt"], "mine", name)
        XCTAssertEqual(texts.values.sorted(), ["mine", "old"], name)
        XCTAssertTrue(texts.keys.contains { $0.hasPrefix("a (conflict ") }, name)
    }

    func testACancelledUploadSavedAfterARevertKeepsBothVersions() throws {
        for (name, inBetween, onlineOnly) in [
            ("reverted", nil, false), ("another upload in between", "third", false), ("online-only", nil, true),
        ] as [(String, String?, Bool)] {
            try withFailedUpload(.Cancelled) { rig, _, worker, file in
                if onlineOnly { _ = try rig.client.setSyncMode(path: "a.txt", syncMode: .onlineOnly) }
                for text in [inBetween, "old"].compactMap({ $0 }) {
                    try Data(text.utf8).write(to: file)
                    try cycles(worker)
                    XCTAssertEqual(try rig.remoteTexts()["a.txt"], text, name)
                }
                try checkBothVersionsSurvive(rig, worker, name)
            }
        }
    }

    /// The user reverts the edit and then makes it again. The first upload wins the race.
    func testAnEditMadeAgainAfterARevertMakesNoCopy() throws {
        for duringUpload in [false, true] {
            try withFailedUpload(.Cancelled) { rig, client, worker, file in
                try Data("old".utf8).write(to: file)
                try cycles(worker)
                try Data("mine".utf8).write(to: file)
                let etag = try rig.etag("a.txt")
                if duringUpload {
                    client.beforeSending = {
                        client.beforeSending = nil
                        try rig.put("a.txt", "mine", replacing: etag)
                    }
                } else {
                    try rig.put("a.txt", "mine", replacing: etag)
                }
                try cycles(worker, 3)
                XCTAssertNil(client.beforeSending)
                XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "mine", "other.txt": "other"])

                try FileManager.default.removeItem(at: file)
                try cycles(worker, 3)
                XCTAssertEqual(try rig.remoteTexts(), ["other.txt": "other"])
            }
        }
    }

    func testAnUploadGoneOnBothSidesIsForgotten() throws {
        try withFailedUpload(.Transport(message: "offline", retryable: true)) { rig, _, worker, file in
            _ = try rig.client.deletePath(path: "a.txt", recursive: false)
            try FileManager.default.removeItem(at: file)
            try cycles(worker)
            try rig.put("a.txt", "mine")
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "mine", "other.txt": "other"])
        }
    }

    func testARefusedUploadIsNeverThisMacsVersion() throws {
        let refusals: [FfiError] = [
            http(401, "ERR_UNAUTHORIZED"), http(403, "ERR_FORBIDDEN"), http(404, "ERR_NOT_FOUND"),
            http(409, "ERR_CONFLICT"), http(409, "ERR_SOURCE_CHANGED"), http(413, ""),
            http(507, "ERR_QUOTA_EXCEEDED"), .Io(message: "unreadable"), .Integrity(message: "part size"),
        ]
        for refusal in refusals {
            try withFailedUpload(refusal) { rig, _, worker, file in
                XCTAssertEqual(try checkpoint(rig).sentUploads, [:], "\(refusal)")
                try checkOtherDevicesFileSurvives(rig, worker, file, "\(refusal)")
            }
        }
    }

    func testAnUploadWithoutAnAnswerIsRemembered() throws {
        let unknown: [FfiError] = [
            .Cancelled, .Transport(message: "reset", retryable: true), http(408, ""),
            http(500, "ERR_INTERNAL"), http(502, ""), http(504, ""),
        ]
        for error in unknown {
            try withFailedUpload(error) { rig, _, _, _ in
                XCTAssertEqual(try checkpoint(rig).sentUploads["a.txt"]?.count, 1, "\(error)")
            }
        }
    }

    /// The refusal answers only the second attempt. The first one may still have been saved.
    func testARefusalDoesNotSettleAnEarlierUploadOfTheSameContent() throws {
        try withFailedUpload(.Cancelled) { rig, client, worker, file in
            let first = try XCTUnwrap(checkpoint(rig).sentUploads["a.txt"])
            client.error = http(403, "ERR_FORBIDDEN")
            try worker.sync { _ in }
            client.error = nil
            XCTAssertEqual(try checkpoint(rig).sentUploads["a.txt"], first, "the first attempt keeps its time")

            // The server finishes the first upload.
            try rig.put("a.txt", "mine", replacing: rig.etag("a.txt"))
            try FileManager.default.removeItem(at: file)
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["other.txt": "other"])
        }
    }

    func testAnUploadIsRecognizedForFifteenMinutesAtMost() throws {
        let minute: TimeInterval = 60
        for (age, matches) in [(10 * minute, true), (16 * minute, false), (2 * 24 * 60 * minute, false), (-5 * minute, false)] {
            try withFailedUpload(.Cancelled) { rig, client, _, file in
                try editCheckpoint(rig) { saved in
                    saved.sentUploads = saved.sentUploads.mapValues { uploads in
                        uploads.map { .init(sha256: $0.sha256, at: Date(timeIntervalSinceNow: -age)) }
                    }
                }
                let relaunched = try Rig(client: client, server: rig.server, root: rig.root).worker()
                if matches {
                    try rig.put("a.txt", "mine", replacing: rig.etag("a.txt"))
                    try FileManager.default.removeItem(at: file)
                    try cycles(relaunched, 3)
                    XCTAssertEqual(try rig.remoteTexts(), ["other.txt": "other"], "age \(age)")
                } else {
                    try checkOtherDevicesFileSurvives(rig, relaunched, file, "age \(age)")
                }
            }
        }
    }
}
