import Foundation
import TailDriveFFI
@testable import TailDriveSyncKit
import XCTest

/// Fails uploads as the Rust core does when the file changes while it is read.
private final class ChangingSourceClient: TailDriveFfiClient, @unchecked Sendable {
    var isChanging = true
    var duringUpload: () throws -> Void = {}

    override func uploadWithProgress(
        remotePath: String, localFilePath: String, ifMatch: String?, observer: TransferObserver?
    ) throws -> UploadResult {
        guard isChanging else {
            return try super.uploadWithProgress(
                remotePath: remotePath, localFilePath: localFilePath, ifMatch: ifMatch, observer: observer
            )
        }
        try duringUpload()
        throw FfiError.Http(
            status: 409, code: "ERR_SOURCE_CHANGED",
            message: "The file changed while it was being uploaded.", retryable: true
        )
    }
}

extension TailDriveSyncKitTests {
    private func withChangingFile(
        _ body: (Rig, ChangingSourceClient, SyncWorker, URL) throws -> Void
    ) throws {
        try withRig { rig in
            let client = try ChangingSourceClient(
                baseUrl: rig.server.absoluteString, bearerToken: "phase4a-test-token"
            )
            try rig.seed("log.txt", "version 1")
            let worker = try Rig(client: client, server: rig.server, root: rig.root).worker()
            try worker.sync { _ in }
            let file = rig.folder.appendingPathComponent("log.txt")
            try Data("version 2".utf8).write(to: file)
            try body(rig, client, worker, file)
        }
    }

    private func shownState(_ model: SyncModel) -> String? {
        MainActor.assumeIsolated { model.transfers.first.map { String(describing: $0.state) } }
    }

    func testAFileThatKeepsChangingSaysSoAndUploadsOnceItStops() throws {
        try withChangingFile { rig, client, worker, _ in
            try withModel(rig, worker) { model, sync in
                for _ in 1...5 {
                    try sync()
                    let state = try XCTUnwrap(shownState(model))
                    XCTAssertTrue(state.contains("stillChanging"), state)
                    worker.control.unblock("log.txt")
                }
                client.isChanging = false
                try sync()
                XCTAssertNil(shownState(model))
            }
            XCTAssertEqual(try rig.remoteTexts(), ["log.txt": "version 2"])
        }
    }

    func testAFileThatChangesBetweenScanAndUploadSaysSo() throws {
        try withChangingFile { rig, client, worker, file in
            client.isChanging = false
            try withModel(rig, worker) { model, sync in
                let lock = NSLock()
                var updates: [SyncUpdate] = []
                var changed = false
                try worker.sync { update in
                    lock.withLock {
                        updates.append(update)
                        // The folder summary is sent after the scan and before the uploads.
                        if case .folders = update, !changed {
                            changed = true
                            try? Data("version 3".utf8).write(to: file)
                        }
                    }
                }
                XCTAssertTrue(changed)
                MainActor.assumeIsolated { updates.forEach { model.receive($0, from: worker) } }
                let state = try XCTUnwrap(shownState(model))
                XCTAssertTrue(state.contains("stillChanging"), state)
                XCTAssertTrue(worker.control.permits("log.txt"), "the next scan may upload it at once")
                XCTAssertEqual(try rig.remoteTexts(), ["log.txt": "version 1"])

                try sync()
                XCTAssertNil(shownState(model))
            }
            XCTAssertEqual(try rig.remoteTexts(), ["log.txt": "version 3"])
        }
    }

    func testAChangingFileIsNotAConflictWithAnotherDevice() throws {
        try withChangingFile { rig, client, worker, file in
            // Even if the cloud copy changes too, this error alone must not make a conflict copy.
            client.duringUpload = { try rig.put("log.txt", "from another device", replacing: rig.etag("log.txt")) }
            var codes: [String] = []
            try worker.sync {
                if case .blocked("log.txt", FfiError.Http(_, let code, _, _), _) = $0 { codes.append(code) }
            }
            XCTAssertEqual(codes, ["ERR_SOURCE_CHANGED"])
            XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: rig.folder.path), ["log.txt"])
            XCTAssertEqual(try String(contentsOf: file, encoding: .utf8), "version 2")
            XCTAssertEqual(try rig.remoteTexts(), ["log.txt": "from another device"])
        }
    }

    func testARetryShowsItsReason() throws {
        try withChangingFile { rig, _, worker, _ in
            try withModel(rig, worker) { model, _ in
                let error = FfiError.Http(status: 503, code: "ERR_BUSY", message: "The server is busy.", retryable: true)
                MainActor.assumeIsolated { model.receive(.blocked("log.txt", error, .upload), from: worker) }
                XCTAssertEqual(shownState(model)?.contains("The server is busy."), true)
            }
        }
    }
}
