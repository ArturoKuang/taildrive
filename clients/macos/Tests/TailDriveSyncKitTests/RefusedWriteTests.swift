import Foundation
import TailDriveFFI
@testable import TailDriveSyncKit
import XCTest

/// Writes the server refuses, as the app handles them.
extension TailDriveSyncKitTests {
    private func send(_ rig: Rig, _ method: String, _ path: String, _ body: String? = nil) throws -> Data {
        var request = URLRequest(url: rig.server.appendingPathComponent(path))
        request.httpMethod = method
        request.setValue("Bearer phase4a-test-token", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = body.map { Data($0.utf8) }
        let done = DispatchSemaphore(value: 0)
        var result: Result<Data, Error> = .success(Data())
        URLSession.shared.dataTask(with: request) { data, _, error in
            result = error.map { .failure($0) } ?? .success(data ?? Data())
            done.signal()
        }.resume()
        done.wait()
        return try result.get()
    }

    /// The model's own timer runs the sync cycles here. Nothing presses Retry or Sync Now.
    func testUploadHeldByAnotherDevicesUploadRetriesByItself() throws {
        for replacing in [false, true] {
            try withRig { rig in
                let file = rig.folder.appendingPathComponent("big.bin")
                let worker = try rig.worker()
                if replacing { try rig.seed("big.bin", "old") }
                try worker.sync { _ in }
                let started = try send(rig, "POST", "v1/uploads", #"{"path":"big.bin","size_bytes":10,"mime":null}"#)
                let session = try XCTUnwrap(JSONSerialization.jsonObject(with: started) as? [String: Any])
                let id = try XCTUnwrap(session["upload_id"] as? String)
                let content = Data(repeating: 7, count: 9 * 1024 * 1024)
                try content.write(to: file)

                try MainActor.assumeIsolated {
                    let model = SyncModel()
                    model.install(worker, configuration: DriveConfiguration(server: rig.server, folder: rig.folder))
                    defer { model.prepareForShutdown() }
                    var seen: [String] = []
                    @MainActor func run(until done: @MainActor () throws -> Bool) rethrows -> Bool {
                        let deadline = Date(timeIntervalSinceNow: 20)
                        while Date() < deadline {
                            RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.05))
                            if let state = model.transfers.first(where: { $0.path == "big.bin" })?.state,
                               seen.last != String(describing: state) {
                                seen.append(String(describing: state))
                            }
                            if try done() { return true }
                        }
                        return false
                    }
                    let retriedTwice = run {
                        if case .retrying(2, let reason)? = model.transfers.first?.state {
                            return reason.contains("another resumable upload")
                        }
                        return false
                    }
                    XCTAssertTrue(retriedTwice, "replacing: \(replacing), saw \(seen)")
                    XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: rig.folder.path), ["big.bin"])

                    _ = try send(rig, "DELETE", "v1/uploads/\(id)")
                    let hash = try hashFileSha256(localPath: file.path)
                    let uploaded = try run {
                        try rig.client.listTree(cursor: nil, limit: 1000).items.map(\.sha256) == [hash]
                            && model.transfers.isEmpty
                    }
                    XCTAssertTrue(uploaded, "replacing: \(replacing), saw \(seen)")
                }
            }
        }
    }

    /// A placeholder moved over a synced file goes to a conflict name if the cloud file changed.
    /// The empty path must not look like a deletion by the user afterwards.
    func testSettingAPlaceholderAsideIsNotADelete() throws {
        for interrupted in [false, true] {
            try withRig { rig in
                try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
                try rig.seed("cam/x.txt", "x1")
                let worker = try rig.worker()
                try cycles(worker)
                try FileManager.default.removeItem(at: rig.stub("cam/x.txt"))
                try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/x.txt"))
                try rig.put("cam/x.txt", "x2", replacing: rig.etag("cam/x.txt"))

                if interrupted {
                    // The new baseline cannot be saved, so nothing may move yet.
                    let state = rig.root.appendingPathComponent("state")
                    try chmod(0o500, state)
                    try? worker.sync { _ in }
                    try chmod(0o700, state)
                    XCTAssertTrue(FileManager.default.fileExists(atPath: rig.stub("cam/x.txt").path))
                    return
                }
                try worker.sync { _ in }
                // The other device goes back to the version this Mac last knew.
                try rig.put("cam/x.txt", "x1", replacing: rig.etag("cam/x.txt"))
                try cycles(worker, 3)

                let texts = try rig.remoteTexts()
                XCTAssertEqual(texts["cam/x.txt"], "x1", "\(texts)")
                XCTAssertEqual(texts.filter { $0.value == "photo a" }.count, 1, "\(texts)")
            }
        }
    }

    func testPlaceholderMovedOntoTheSameContentMakesNoCopy() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "a1", onlineOnly: "cam")
            let worker = try rig.worker()
            try cycles(worker)
            try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))
            // Another device edits the file and stores the same new version under the new name.
            try rig.put("cam/a.txt", "a2", replacing: rig.etag("cam/a.txt"))
            try rig.put("cam/b.txt", "a2")
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "a2", "cam/b.txt": "a2"])
            XCTAssertEqual(
                try FileManager.default.contentsOfDirectory(atPath: rig.folder.appendingPathComponent("cam").path)
                    .filter { $0.hasSuffix(PlaceholderStub.suffix) }.sorted(),
                ["a.txt.taildrive", "b.txt.taildrive"]
            )
        }
    }
}
