import Foundation
import TailDriveFFI
@testable import TailDriveSyncKit
import XCTest

/// Decides what an upload reports once the server has saved the file.
private final class LateClient: TailDriveFfiClient, @unchecked Sendable {
    var afterSaving: ((UploadResult) throws -> UploadResult)?
    var insteadOfSaving: (() throws -> Void)?

    override func uploadWithProgress(
        remotePath: String, localFilePath: String, ifMatch: String?, observer: TransferObserver?
    ) throws -> UploadResult {
        try insteadOfSaving?()
        // Like the new core, this ignores a stop once the server may be saving the file.
        let result = try super.uploadWithProgress(
            remotePath: remotePath, localFilePath: localFilePath, ifMatch: ifMatch,
            observer: afterSaving == nil ? observer : nil
        )
        return try afterSaving?(result) ?? result
    }
}

extension TailDriveSyncKitTests {
    /// `body` gets a synced file that was edited to "mine" and still has to be uploaded.
    private func withLateClient(
        _ body: (Rig, LateClient, SyncWorker, _ file: URL) throws -> Void
    ) throws {
        try withRig { rig in
            let client = try LateClient(baseUrl: rig.server.absoluteString, bearerToken: "phase4a-test-token")
            let own = Rig(client: client, server: rig.server, root: rig.root)
            try rig.seed("a.txt", "old")
            let worker = try own.worker()
            try cycles(worker)
            let file = rig.folder.appendingPathComponent("a.txt")
            try Data("mine".utf8).write(to: file)
            try body(own, client, worker, file)
        }
    }

    /// What the user does next must count as a change to the uploaded version.
    private func checkUploadIsKnown(_ rig: Rig, _ worker: SyncWorker, _ file: URL, deleting: Bool, _ name: String) throws {
        if deleting {
            try FileManager.default.removeItem(at: file)
            // An empty folder would be restored on purpose.
            try Data("other".utf8).write(to: rig.folder.appendingPathComponent("other.txt"))
        } else {
            try Data("mine, edited".utf8).write(to: file)
        }
        try cycles(worker, 3)
        XCTAssertEqual(
            try rig.remoteTexts(), deleting ? ["other.txt": "other"] : ["a.txt": "mine, edited"], name
        )
        XCTAssertEqual(FileManager.default.fileExists(atPath: file.path), !deleting, name)
    }

    func testSuccessAfterACancelOrPauseIsRecorded() throws {
        for (pausing, deleting) in [(false, false), (false, true), (true, false), (true, true)] {
            try withLateClient { rig, client, worker, file in
                try withModel(rig, worker) { model, sync in
                    client.afterSaving = { result in
                        MainActor.assumeIsolated {
                            if pausing { worker.control.setRunning(false) } else { model.cancel("a.txt") }
                        }
                        return result
                    }
                    // The model may only be used on the main thread, where the upload does not run.
                    let after = client.afterSaving
                    client.afterSaving = { result in
                        try DispatchQueue.main.sync { try after?(result) ?? result }
                    }
                    let done = expectation(description: "cycle")
                    DispatchQueue.global().async {
                        try? worker.sync { update in
                            DispatchQueue.main.async { model.receive(update, from: worker) }
                        }
                        DispatchQueue.main.async { done.fulfill() }
                    }
                    wait(for: [done], timeout: 20)
                    client.afterSaving = nil
                    if !pausing {
                        MainActor.assumeIsolated { XCTAssertTrue(model.transfers.isEmpty, "it was uploaded after all") }
                    }
                    worker.control.setRunning(true)
                }
                XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "mine"])
                worker.control.setRunning(true)
                try checkUploadIsKnown(rig, worker, file, deleting: deleting, "pausing: \(pausing)")
            }
        }
    }

    func testUploadSavedDespiteCancelledIsRecognized() throws {
        for (relaunching, deleting) in [(false, false), (false, true), (true, false), (true, true)] {
            try withLateClient { rig, client, worker, file in
                client.afterSaving = { _ in throw FfiError.Cancelled }
                try worker.sync { _ in }
                client.afterSaving = nil
                XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "mine"])
                try checkUploadIsKnown(
                    rig, relaunching ? rig.worker() : worker, file, deleting: deleting, "relaunching: \(relaunching)"
                )
            }
        }
    }

    func testQuittingWaitsForTheResultOfAnUpload() throws {
        try withLateClient { rig, client, worker, file in
            try withModel(rig, worker) { model, _ in
                let saved = expectation(description: "the server saved the file")
                client.afterSaving = { result in
                    saved.fulfill()
                    Thread.sleep(forTimeInterval: 1)
                    return result
                }
                DispatchQueue.global().async { try? worker.sync { _ in } }
                wait(for: [saved], timeout: 20)
                let quit = expectation(description: "the app may exit")
                MainActor.assumeIsolated { model.finishForShutdown { quit.fulfill() } }
                wait(for: [quit], timeout: 20)
            }
            // What the next launch finds on disk at this moment.
            let states = try FileManager.default.contentsOfDirectory(
                at: rig.root.appendingPathComponent("state"), includingPropertiesForKeys: nil
            )
            let checkpoint = try JSONDecoder().decode(Checkpoint.self, from: Data(contentsOf: XCTUnwrap(states.first)))
            XCTAssertEqual(checkpoint.files["a.txt"]?.sha256, try hashFileSha256(localPath: file.path))
            XCTAssertEqual(checkpoint.files["a.txt"]?.etag, try rig.etag("a.txt"))
            XCTAssertTrue(checkpoint.sentUploads.isEmpty)
        }
    }

    /// The server never lets go, so the app exits anyway and the next launch sorts it out.
    func testQuittingDuringAStuckUploadStillRecognizesItLater() throws {
        try withLateClient { rig, client, worker, file in
            let release = DispatchSemaphore(value: 0)
            let ended = expectation(description: "cycle")
            try withModel(rig, worker) { model, _ in
                let saved = expectation(description: "the server saved the file")
                client.afterSaving = { _ in
                    saved.fulfill()
                    release.wait()
                    throw FfiError.Cancelled
                }
                DispatchQueue.global().async {
                    try? worker.sync { _ in }
                    ended.fulfill()
                }
                wait(for: [saved], timeout: 20)
                let quit = expectation(description: "the app may exit")
                MainActor.assumeIsolated { model.finishForShutdown(timeout: 0.5) { quit.fulfill() } }
                wait(for: [quit], timeout: 5)
            }
            client.afterSaving = nil
            try checkUploadIsKnown(rig, rig.worker(), file, deleting: true, "relaunched")
            release.signal()
            wait(for: [ended], timeout: 20)
        }
    }

    /// The server saves the cancelled upload only after the next cycle has read the remote files.
    func testCancelledUploadSavedDuringTheNextOneIsNoConflict() throws {
        try withLateClient { rig, client, worker, file in
            let etag = try rig.etag("a.txt")
            client.insteadOfSaving = { throw FfiError.Cancelled }
            try worker.sync { _ in }
            try Data("mine, edited".utf8).write(to: file)
            client.insteadOfSaving = {
                client.insteadOfSaving = nil
                try rig.put("a.txt", "mine", replacing: etag)
            }
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "mine, edited"])
        }
    }

    func testAnotherDevicesVersionAfterACancelIsStillAConflict() throws {
        try withLateClient { rig, client, worker, file in
            client.insteadOfSaving = { throw FfiError.Cancelled }
            try worker.sync { _ in }
            client.insteadOfSaving = nil
            try rig.put("a.txt", "theirs", replacing: rig.etag("a.txt"))
            try Data("mine, edited".utf8).write(to: file)
            try cycles(worker, 3)
            let texts = try rig.remoteTexts()
            XCTAssertEqual(texts["a.txt"], "theirs")
            XCTAssertEqual(Set(texts.values), ["theirs", "mine, edited"])
        }
    }
}
