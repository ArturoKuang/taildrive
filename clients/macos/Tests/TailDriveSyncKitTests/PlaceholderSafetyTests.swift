import Foundation
import TailDriveFFI
@testable import TailDriveSyncKit
import XCTest

/// Regressions for local states that must never delete or hide cloud content.
extension TailDriveSyncKitTests {
    private struct Rig {
        let client: TailDriveFfiClient
        let server: URL
        let root: URL
        var folder: URL { root.appendingPathComponent("mirror", isDirectory: true) }

        func worker() throws -> SyncWorker {
            let worker = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folder), client: client,
                stateDirectory: root.appendingPathComponent("state")
            )
            worker.control.setRunning(true)
            return worker
        }

        func seed(_ path: String, _ text: String, onlineOnly folderPath: String? = nil) throws {
            var parents = path.split(separator: "/").map(String.init)
            parents.removeLast()
            var current = ""
            for part in parents {
                current = current.isEmpty ? part : current + "/" + part
                _ = try? client.createFolder(path: current)
            }
            let staged = root.appendingPathComponent(UUID().uuidString)
            try Data(text.utf8).write(to: staged)
            _ = try client.uploadFile(remotePath: path, localFilePath: staged.path, ifMatch: nil)
            if let folderPath { _ = try client.setSyncMode(path: folderPath, syncMode: .onlineOnly) }
        }

        func remotePaths() throws -> [String] {
            try client.listTree(cursor: nil, limit: 1000).items.map(\.path).sorted()
        }

        func remoteText(_ path: String) throws -> String {
            let staged = root.appendingPathComponent(UUID().uuidString)
            try client.downloadFile(remotePath: path, destLocalPath: staged.path)
            return try String(contentsOf: staged, encoding: .utf8)
        }

        func stub(_ path: String) -> URL {
            PlaceholderStub.placeholderURL(for: folder.appendingPathComponent(path))
        }
    }

    private func withRig(_ body: (Rig) throws -> Void) throws {
        try withTestServer { server, root in
            try body(Rig(client: try makeClient(server), server: server, root: root))
        }
    }

    func testMissingMirrorFolderAtLaunchNeverDeletesTheCloud() throws {
        try withRig { rig in
            try rig.seed("docs/note.txt", "keep me")
            try rig.worker().sync { _ in }
            try FileManager.default.removeItem(at: rig.folder)

            try rig.worker().sync { _ in }

            XCTAssertEqual(try rig.remotePaths(), ["docs", "docs/note.txt"])
            XCTAssertEqual(
                try String(contentsOf: rig.folder.appendingPathComponent("docs/note.txt"), encoding: .utf8), "keep me"
            )
        }
    }

    func testMirrorFolderRecreatedEmptyWhileRunningNeverDeletesTheCloud() throws {
        try withRig { rig in
            try rig.seed("note.txt", "keep me")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.removeItem(at: rig.folder)
            XCTAssertThrowsError(try worker.sync { _ in })
            try FileManager.default.createDirectory(at: rig.folder, withIntermediateDirectories: false)
            try worker.sync { _ in }
            XCTAssertEqual(try rig.remotePaths(), ["note.txt"])
        }
    }

    func testOnlineOnlyNamesDifferingOnlyByCaseBothSurvive() throws {
        try withRig { rig in
            try rig.seed("cam/A.txt", "upper", onlineOnly: "cam")
            try rig.seed("cam/a.txt", "lower")
            let worker = try rig.worker()
            for _ in 0..<3 { try worker.sync { _ in } }

            XCTAssertEqual(try rig.remotePaths(), ["cam", "cam/A.txt", "cam/a.txt"])
        }
    }

    func testCaseOnlyRenamesDoNotLeaveTheOldNameInTheCloud() throws {
        try withRig { rig in
            let files = FileManager.default
            try rig.seed("Docs/Note.txt", "text")
            try rig.seed("Todo.txt", "todo")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try files.moveItem(at: rig.folder.appendingPathComponent("Docs"), to: rig.folder.appendingPathComponent("docs"))
            try files.moveItem(
                at: rig.folder.appendingPathComponent("Todo.txt"), to: rig.folder.appendingPathComponent("todo.txt")
            )
            for _ in 0..<3 { try worker.sync { _ in } }

            XCTAssertEqual(try rig.remotePaths(), ["docs", "docs/Note.txt", "todo.txt"])
            XCTAssertEqual(try? rig.remoteText("docs/Note.txt"), "text")
        }
    }

    func testUserFinderCommentOnAFolderIsKept() throws {
        try withRig { rig in
            try rig.seed("docs/note.txt", "text")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let docs = rig.folder.appendingPathComponent("docs")
            FinderDecoration.setFinderComment("tax papers 2026", at: docs)
            try worker.sync { _ in }
            XCTAssertNotNil(FinderDecoration.readDataXattr("com.apple.metadata:kMDItemFinderComment", at: docs))
        }
    }

    func testFailedHydrationClearsItsActiveTransfer() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            var active = false
            XCTAssertThrowsError(try worker.hydrate(path: "cam/a.txt") { update in
                switch update {
                case .transfer(let transfer) where transfer.path == "cam/a.txt":
                    active = true
                    worker.control.block("cam/a.txt")
                case .finished("cam/a.txt"):
                    active = false
                default:
                    break
                }
            })
            XCTAssertFalse(active)
        }
    }

    func testPreviewCacheKeepsAFileLargerThanItsTrimTarget() throws {
        try withTemporaryDirectory { root in
            let cache = PreviewCache(root: root.appendingPathComponent("cache"), maxBytes: 100)
            let staged = root.appendingPathComponent("big.bin")
            try Data(repeating: 1, count: 150).write(to: staged)
            let installed = try cache.install(from: staged, sha256: String(repeating: "a", count: 64), filename: "big.bin")
            XCTAssertTrue(FileManager.default.fileExists(atPath: installed.path))
        }
    }

    func testPreviewOfAChangedFileIsCachedUnderItsOwnHash() throws {
        try withRig { rig in
            try rig.seed("a.txt", "v1 \(UUID())")
            let v1 = try XCTUnwrap(rig.client.listFiles(path: "", cursor: nil, limit: nil).items.first)
            let staged = rig.root.appendingPathComponent("v2")
            try Data("v2 \(UUID())".utf8).write(to: staged)
            _ = try rig.client.uploadFile(remotePath: "a.txt", localFilePath: staged.path, ifMatch: v1.etag)

            let stub = try XCTUnwrap(PlaceholderStub(item: v1, server: rig.server))
            let preview = try rig.worker().fetchPreviewFile(stub: stub) { _ in }
            defer { try? FileManager.default.removeItem(at: preview.deletingLastPathComponent()) }
            XCTAssertEqual(
                preview.deletingLastPathComponent().lastPathComponent, try hashFileSha256(localPath: preview.path)
            )
        }
    }

    func testDownloadURLEscapesPlusSigns() throws {
        try withRig { rig in
            try rig.seed("C++ notes.txt", "x")
            let item = try XCTUnwrap(rig.client.listFiles(path: "", cursor: nil, limit: nil).items.first)
            let stub = try XCTUnwrap(PlaceholderStub(item: item, server: rig.server))
            var request = URLRequest(url: try XCTUnwrap(URL(string: stub.downloadURL)))
            request.setValue("Bearer phase4a-test-token", forHTTPHeaderField: "Authorization")
            let done = expectation(description: "response")
            var status = 0
            URLSession.shared.dataTask(with: request) { _, response, _ in
                status = (response as? HTTPURLResponse)?.statusCode ?? 0
                done.fulfill()
            }.resume()
            wait(for: [done], timeout: 5)
            XCTAssertEqual(status, 200)
        }
    }

    func testOneUnsyncableNameDoesNotStopEverythingElse() throws {
        try withRig { rig in
            let worker = try rig.worker()
            try Data("bad".utf8).write(to: rig.folder.appendingPathComponent("a\\b.txt"))
            try Data("good".utf8).write(to: rig.folder.appendingPathComponent("good.txt"))
            var blocked: [String] = []
            try worker.sync { if case .blocked(let path, _, _) = $0 { blocked.append(path) } }
            XCTAssertEqual(try rig.remotePaths(), ["good.txt"])
            XCTAssertEqual(blocked, ["a\\b.txt"])
        }
    }

    func testUnreadableItemsAreSkippedAndTheirCloudCopiesKept() throws {
        try withRig { rig in
            let files = FileManager.default
            try rig.seed("locked/inner.txt", "inner")
            try rig.seed("secret.txt", "secret")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let locked = rig.folder.appendingPathComponent("locked")
            let secret = rig.folder.appendingPathComponent("secret.txt")
            try files.setAttributes([.posixPermissions: 0o000], ofItemAtPath: locked.path)
            try files.setAttributes([.posixPermissions: 0o000], ofItemAtPath: secret.path)
            defer { try? files.setAttributes([.posixPermissions: 0o755], ofItemAtPath: locked.path) }
            try Data("good".utf8).write(to: rig.folder.appendingPathComponent("good.txt"))

            try worker.sync { _ in }
            XCTAssertEqual(try rig.remotePaths(), ["good.txt", "locked", "locked/inner.txt", "secret.txt"])

            try files.setAttributes([.posixPermissions: 0o644], ofItemAtPath: secret.path)
            try Data("edited".utf8).write(to: secret)
            try worker.sync { _ in }
            XCTAssertEqual(try rig.remoteText("secret.txt"), "edited")
        }
    }
}
