import Foundation
import TailDriveFFI
@testable import TailDriveSyncKit
import XCTest

/// Regressions for local states that must never delete or hide cloud content.
extension TailDriveSyncKitTests {
    struct Rig {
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

        /// Another device's upload. A nil `replacing` creates the file.
        func put(_ path: String, _ text: String, replacing etag: String? = nil) throws {
            let staged = root.appendingPathComponent(UUID().uuidString)
            try Data(text.utf8).write(to: staged)
            _ = try client.uploadFile(remotePath: path, localFilePath: staged.path, ifMatch: etag)
        }

        func etag(_ path: String) throws -> String {
            let items = try client.listTree(cursor: nil, limit: 1000).items
            return try XCTUnwrap(items.first { $0.path == path }?.etag)
        }

        /// The text of every remote file by path.
        func remoteTexts() throws -> [String: String] {
            let files = try client.listTree(cursor: nil, limit: 1000).items.filter { $0.kind == .file }
            return try Dictionary(uniqueKeysWithValues: files.map { ($0.path, try remoteText($0.path)) })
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

    func withRig(_ body: (Rig) throws -> Void) throws {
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

    func testRenamingAPlaceholderMovesItsCloudContent() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))

            try worker.sync { _ in }
            try worker.sync { _ in }

            XCTAssertEqual(try rig.remotePaths(), ["cam", "cam/b.txt"])
            XCTAssertEqual(try? rig.remoteText("cam/b.txt"), "photo a")
            XCTAssertNotNil(PlaceholderStub.read(from: rig.stub("cam/b.txt"), expectedPath: "cam/b.txt"))
        }
    }

    func testRenamingAnOnlineOnlyFolderKeepsItsContentOnlineOnly() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            try rig.seed("cam/sub/b.txt", "photo b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.moveItem(
                at: rig.folder.appendingPathComponent("cam"), to: rig.folder.appendingPathComponent("trip")
            )

            try worker.sync { _ in }
            try worker.sync { _ in }

            XCTAssertEqual(try rig.remotePaths(), ["trip", "trip/a.txt", "trip/sub", "trip/sub/b.txt"])
            XCTAssertEqual(try? rig.remoteText("trip/a.txt"), "photo a")
            XCTAssertEqual(try? rig.remoteText("trip/sub/b.txt"), "photo b")
            XCTAssertNotNil(PlaceholderStub.read(from: rig.stub("trip/sub/b.txt"), expectedPath: "trip/sub/b.txt"))
        }
    }

    func testDuplicatedPlaceholderCopiesCloudContentInsteadOfUploadingTheStub() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.copyItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/copy.txt"))

            try worker.sync { _ in }
            try worker.sync { _ in }

            XCTAssertEqual(try rig.remotePaths(), ["cam", "cam/a.txt", "cam/copy.txt"])
            XCTAssertEqual(try? rig.remoteText("cam/copy.txt"), "photo a")
        }
    }

    func testPlaceholderStrippedOfAttributesIsRepairedNotDeletedRemotely() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            XCTAssertEqual(removexattr(rig.stub("cam/a.txt").path, PlaceholderStub.xattrName, 0), 0)

            try worker.sync { _ in }
            try worker.sync { _ in }

            XCTAssertEqual(try rig.remotePaths(), ["cam", "cam/a.txt"])
            XCTAssertNotNil(PlaceholderStub.read(from: rig.stub("cam/a.txt"), expectedPath: "cam/a.txt"))
        }
    }

    func testStalePlaceholderWithoutCheckpointIsRefreshedNotUploadedAsAConflict() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "v1", onlineOnly: "cam")
            try rig.worker().sync { _ in }
            try FileManager.default.removeItem(at: rig.root.appendingPathComponent("state"))
            let etag = try XCTUnwrap(rig.client.listFiles(path: "cam", cursor: nil, limit: nil).items.first?.etag)
            let staged = rig.root.appendingPathComponent("v2")
            try Data("v2".utf8).write(to: staged)
            let v2 = try rig.client.uploadFile(remotePath: "cam/a.txt", localFilePath: staged.path, ifMatch: etag)

            let worker = try rig.worker()
            for _ in 0..<2 { try worker.sync { _ in } }

            XCTAssertEqual(try rig.remotePaths(), ["cam", "cam/a.txt"])
            XCTAssertEqual(PlaceholderStub.read(from: rig.stub("cam/a.txt"))?.sha256, v2.item.sha256)
        }
    }

    func testSwappingTwoPlaceholdersSwapsTheirCloudContent() throws {
        try withRig { rig in
            let files = FileManager.default
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            try rig.seed("cam/b.txt", "photo b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try files.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/tmp"))
            try files.moveItem(at: rig.stub("cam/b.txt"), to: rig.stub("cam/a.txt"))
            try files.moveItem(at: rig.stub("cam/tmp"), to: rig.stub("cam/b.txt"))

            for _ in 0..<2 { try worker.sync { _ in } }

            XCTAssertEqual(try rig.remotePaths(), ["cam", "cam/a.txt", "cam/b.txt"])
            XCTAssertEqual(try rig.remoteText("cam/a.txt"), "photo b")
            XCTAssertEqual(try rig.remoteText("cam/b.txt"), "photo a")
            XCTAssertNotNil(PlaceholderStub.read(from: rig.stub("cam/a.txt"), expectedPath: "cam/a.txt"))
        }
    }

    func testMovedPlaceholderNeverReplacesNewerContentAtItsNewName() throws {
        try withRig { rig in
            let files = FileManager.default
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try rig.seed("cam/b.txt", "added elsewhere")
            try files.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))

            for _ in 0..<3 { try worker.sync { _ in } }

            let paths = try rig.remotePaths().filter { $0 != "cam" }
            XCTAssertEqual(Set(try paths.map(rig.remoteText)), ["photo a", "added elsewhere"])
            XCTAssertEqual(try rig.remoteText("cam/b.txt"), "added elsewhere")
            XCTAssertEqual(paths.count, 2)
        }
    }

    func testFailedPlaceholderMoveKeepsTheOriginalCloudFile() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))
            worker.control.block("cam/b.txt")
            for _ in 0..<2 { try worker.sync { _ in } }
            XCTAssertEqual(try rig.remotePaths(), ["cam", "cam/a.txt"])

            worker.control.unblock("cam/b.txt")
            try worker.sync { _ in }
            XCTAssertEqual(try rig.remotePaths(), ["cam", "cam/b.txt"])
            XCTAssertEqual(try rig.remoteText("cam/b.txt"), "photo a")
        }
    }

    func testPlaceholderMovedIntoAConflictingFolderKeepsItsCloudContent() throws {
        try withRig { rig in
            let files = FileManager.default
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try rig.seed("trip", "a file named trip")
            try files.createDirectory(at: rig.folder.appendingPathComponent("trip"), withIntermediateDirectories: false)
            try files.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("trip/a.txt"))

            try worker.sync { _ in }
            XCTAssertTrue(try rig.remotePaths().contains("cam/a.txt"))
            for _ in 0..<2 { try worker.sync { _ in } }

            let moved = try XCTUnwrap(rig.remotePaths().first { $0.hasSuffix("/a.txt") })
            XCTAssertTrue(moved.hasPrefix("trip (conflict "))
            XCTAssertEqual(try rig.remoteText(moved), "photo a")
            XCTAssertEqual(try rig.remoteText("trip"), "a file named trip")
        }
    }

    /// Runs one sync cycle and `change` as another device, once, when `moment` first matches.
    /// Returns whether the worker asked for another cycle.
    private func sync(
        _ worker: SyncWorker, racing change: @escaping () throws -> Void, when moment: @escaping (SyncUpdate) -> Bool
    ) throws -> Bool {
        let lock = NSLock()
        var raced = false
        var rescan = false
        try worker.sync { update in
            if case .rescan = update { lock.withLock { rescan = true } }
            guard moment(update), lock.withLock({ defer { raced = true }; return !raced }) else { return }
            self.race(change)
        }
        XCTAssertTrue(raced, "the competing change never ran")
        return rescan
    }

    private func uploading(_ path: String) -> (SyncUpdate) -> Bool {
        { if case .transfer(let transfer) = $0 { transfer.path == path && transfer.direction == .upload } else { false } }
    }

    private func finished(_ path: String) -> (SyncUpdate) -> Bool {
        { if case .finished(path) = $0 { true } else { false } }
    }

    func testMovedPlaceholderNeverOverwritesAFileCreatedDuringTheMove() throws {
        // One request, then a multipart upload that only learns of the race on completion.
        for mine in ["photo a", String(repeating: "a", count: 5 * 1024 * 1024)] {
            try withRig { rig in
                try rig.seed("cam/a.txt", mine, onlineOnly: "cam")
                let worker = try rig.worker()
                try worker.sync { _ in }
                try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))

                let rescan = try sync(worker, racing: { try rig.put("cam/b.txt", "theirs") }, when: uploading("cam/b.txt"))
                XCTAssertTrue(rescan)
                XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": mine, "cam/b.txt": "theirs"])

                for _ in 0..<3 { try worker.sync { _ in } }
                var texts = try rig.remoteTexts()
                XCTAssertEqual(texts.removeValue(forKey: "cam/b.txt"), "theirs")
                XCTAssertEqual(Array(texts.values), [mine])
                XCTAssertTrue(try XCTUnwrap(texts.keys.first).hasPrefix("cam/b (conflict "))
            }
        }
    }

    func testMovedPlaceholderNeverOverwritesAnEditMadeDuringTheMove() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            try rig.seed("cam/b.txt", "photo b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.removeItem(at: rig.stub("cam/b.txt"))
            try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))

            let etag = try rig.etag("cam/b.txt")
            let rescan = try sync(
                worker, racing: { try rig.put("cam/b.txt", "edited", replacing: etag) }, when: uploading("cam/b.txt")
            )
            XCTAssertTrue(rescan)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a", "cam/b.txt": "edited"])

            for _ in 0..<3 { try worker.sync { _ in } }
            let texts = try rig.remoteTexts()
            XCTAssertEqual(texts["cam/b.txt"], "edited")
            XCTAssertEqual(texts.values.sorted(), ["edited", "photo a"])
        }
    }

    func testPlaceholderMoveIsRetriedWhileAnotherUploadIsInProgress() throws {
        try withRig { rig in
            let content = String(repeating: "a", count: 9 * 1024 * 1024)
            try rig.seed("cam/a.txt", content, onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))

            func send(_ method: String, _ path: String, _ body: String? = nil) throws -> Data {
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
            let started = try send("POST", "v1/uploads", #"{"path":"cam/b.txt","size_bytes":10,"mime":null}"#)
            let session = try XCTUnwrap(JSONSerialization.jsonObject(with: started) as? [String: Any])
            let id = try XCTUnwrap(session["upload_id"] as? String)

            var errors: [Error] = []
            try worker.sync { if case .blocked("cam/b.txt", let error, _) = $0 { errors.append(error) } }
            guard case .Http(409, "ERR_CONFLICT", _, let retryable)? = errors.first as? FfiError else {
                return XCTFail("unexpected \(errors)")
            }
            XCTAssertTrue(retryable, "the app gives up on errors that are not retryable")
            XCTAssertEqual(try rig.remotePaths(), ["cam", "cam/a.txt"])

            _ = try send("DELETE", "v1/uploads/\(id)")
            try cycles(worker)
            XCTAssertEqual(try rig.remotePaths(), ["cam", "cam/b.txt"])
        }
    }

    func testSameContentCreatedDuringAPlaceholderMoveMakesNoCopy() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))

            _ = try sync(worker, racing: { try rig.put("cam/b.txt", "photo a") }, when: uploading("cam/b.txt"))
            for _ in 0..<2 { try worker.sync { _ in } }

            XCTAssertEqual(try rig.remoteTexts(), ["cam/b.txt": "photo a"])
            XCTAssertNotNil(PlaceholderStub.read(from: rig.stub("cam/b.txt"), expectedPath: "cam/b.txt"))
        }
    }

    func testPlaceholderMoveKeepsAVersionUploadedToItsOldPath() throws {
        // Another device edits the old path after its content was copied, or replaces the file there.
        for replace in [false, true] {
            try withRig { rig in
                try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
                let worker = try rig.worker()
                try worker.sync { _ in }
                try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))

                let etag = try rig.etag("cam/a.txt")
                let rescan = try sync(worker, racing: {
                    if replace { _ = try rig.client.deletePath(path: "cam/a.txt", recursive: false) }
                    try rig.put("cam/a.txt", "theirs", replacing: replace ? nil : etag)
                }, when: finished("cam/b.txt"))
                XCTAssertTrue(rescan)

                for _ in 0..<2 {
                    XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "theirs", "cam/b.txt": "photo a"])
                    try worker.sync { _ in }
                }
                XCTAssertNotNil(PlaceholderStub.read(from: rig.stub("cam/a.txt"), expectedPath: "cam/a.txt"))
            }
        }
    }

    func testRenamingAnOnlineOnlyFolderKeepsAFileAddedToItDuringTheMove() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.moveItem(
                at: rig.folder.appendingPathComponent("cam"), to: rig.folder.appendingPathComponent("trip")
            )

            _ = try sync(worker, racing: { try rig.put("cam/new.txt", "theirs") }, when: finished("trip/a.txt"))
            for _ in 0..<2 {
                XCTAssertEqual(try rig.remoteTexts(), ["cam/new.txt": "theirs", "trip/a.txt": "photo a"])
                try worker.sync { _ in }
            }
        }
    }

    func testSwappingPlaceholdersKeepsAnEditMadeDuringTheSwap() throws {
        try withRig { rig in
            let files = FileManager.default
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            try rig.seed("cam/b.txt", "photo b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try files.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/tmp"))
            try files.moveItem(at: rig.stub("cam/b.txt"), to: rig.stub("cam/a.txt"))
            try files.moveItem(at: rig.stub("cam/tmp"), to: rig.stub("cam/b.txt"))

            let etag = try rig.etag("cam/b.txt")
            _ = try sync(
                worker, racing: { try rig.put("cam/b.txt", "edited", replacing: etag) }, when: uploading("cam/b.txt")
            )
            for _ in 0..<3 { try worker.sync { _ in } }

            let texts = try rig.remoteTexts()
            XCTAssertEqual(texts["cam/a.txt"], "photo b")
            XCTAssertEqual(texts["cam/b.txt"], "edited")
            XCTAssertEqual(texts.values.sorted(), ["edited", "photo a", "photo b"])
        }
    }
}
