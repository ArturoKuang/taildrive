import Foundation
import TailDriveFFI
@testable import TailDriveSyncKit
import XCTest

final class TailDriveSyncKitTests: XCTestCase {
    func testRustPathNormalizationAndConflictNames() throws {
        XCTAssertEqual(SyncRetryPolicy.delay(forAttempt: 0), 1)
        XCTAssertEqual(SyncRetryPolicy.delay(forAttempt: 1), 2)
        XCTAssertEqual(SyncRetryPolicy.delay(forAttempt: 2), 4)
        XCTAssertEqual(SyncRetryPolicy.delay(forAttempt: 3), 15)
        XCTAssertEqual(SyncRetryPolicy.delay(forAttempt: 4), 60)
        XCTAssertEqual(SyncRetryPolicy.delay(forAttempt: 5), 300)
        XCTAssertEqual(SyncRetryPolicy.delay(forAttempt: 99), 300)
        let normalized = try normalizeDrivePath(raw: "documents/cafe\u{301}.txt")
        XCTAssertEqual(Array(normalized.utf8), Array("documents/café.txt".utf8))
        XCTAssertThrowsError(try normalizeDrivePath(raw: "documents/../secret"))
        XCTAssertThrowsError(try normalizeDrivePath(raw: "/absolute.txt"))
        XCTAssertEqual(
            try formatConflictPath(path: "documents/report.pdf", host: "macmini-ci", ts: "20261122T190000Z"),
            "documents/report (conflict macmini-ci-20261122T190000Z).pdf"
        )
        XCTAssertEqual(
            try formatConflictPath(path: ".env", host: "mac/mini", ts: "20261122T190000Z"),
            ".env (conflict macmini-20261122T190000Z)"
        )
    }

    func testRustStreamingSHA256() throws {
        try withTemporaryDirectory { root in
            let file = root.appendingPathComponent("abc.txt")
            try Data("abc".utf8).write(to: file)
            XCTAssertEqual(
                try hashFileSha256(localPath: file.path),
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            )
            XCTAssertThrowsError(try hashFileSha256(localPath: root.appendingPathComponent("missing").path))
        }
    }

    func testRustSyncPlanComparesBothSidesToTheLastSyncedHash() throws {
        func entry(_ path: String, _ hash: String) -> SyncEntry {
            SyncEntry(path: path, kind: .file, sha256: hash)
        }
        let a = String(repeating: "a", count: 64)
        let b = String(repeating: "b", count: 64)
        let c = String(repeating: "c", count: 64)
        let local = [
            entry("conflict", a), entry("same", a),
            entry("folder/new", a), entry("local-change", a),
            entry("remote-change", b),
            SyncEntry(path: "folder", kind: .folder, sha256: nil),
        ]
        let remote = [
            entry("remote-change", a), entry("same", a), entry("conflict", b),
            entry("local-change", b), entry("remote-only", a),
        ]
        let baseline = [
            entry("conflict", c), entry("local-change", b), entry("remote-change", b),
        ]
        XCTAssertEqual(try planFolderSync(localEntries: local, remoteEntries: remote, baselineEntries: baseline), [
            .conflict(path: "conflict"), .createRemoteFolder(path: "folder"),
            .upload(path: "folder/new"), .upload(path: "local-change"),
            .download(path: "remote-change"), .download(path: "remote-only"),
        ])
        XCTAssertEqual(
            try planFolderSync(localEntries: local, remoteEntries: remote + [entry("folder", b)], baselineEntries: baseline).filter {
                if case .upload(path: "folder/new") = $0 { return true }
                return false
            },
            []
        )
        XCTAssertThrowsError(try planFolderSync(
            localEntries: [entry("café", a), entry("cafe\u{301}", b)], remoteEntries: [], baselineEntries: []
        ))
    }

    func testLiveRustClientRoundTripForSingleAndMultipartFiles() throws {
        try withTestServer { server, root in
            let unauthenticated = try TailDriveFfiClient(baseUrl: server.absoluteString, bearerToken: nil)
            XCTAssertThrowsError(try unauthenticated.health()) { error in
                guard case FfiError.Http(401, "ERR_UNAUTHORIZED", _, _) = error else {
                    return XCTFail("Expected HTTP 401, got \(error)")
                }
            }
            let client = try makeClient(server)
            let initial = try client.health()
            XCTAssertEqual(initial.status, "ok")
            XCTAssertEqual(initial.node, "macmini-ci")
            XCTAssertEqual(initial.storageDriver, "local-fs")
            XCTAssertEqual(initial.quota.usedBytes, 0)
            XCTAssertEqual(initial.quota.limitBytes, 5 * 1024 * 1024 * 1024)
            XCTAssertEqual(try client.createFolder(path: "fixtures").kind, .folder)

            var total: UInt64 = 0
            for (name, data) in [
                ("empty.txt", Data()), ("small.txt", Data("TailDrive".utf8)),
                ("large.bin", Data(repeating: 0xa5, count: 8 * 1024 * 1024 + 123)),
            ] {
                let remote = "fixtures/\(name)"
                let upload = root.appendingPathComponent("upload")
                let download = root.appendingPathComponent("download")
                try data.write(to: upload)
                let result = try client.uploadFile(remotePath: remote, localFilePath: upload.path, ifMatch: nil)
                total += UInt64(data.count)
                XCTAssertEqual(result.item.sizeBytes, UInt64(data.count))
                XCTAssertEqual(result.item.sha256, try hashFileSha256(localPath: upload.path))
                XCTAssertEqual(result.quota.usedBytes, total)
                try client.downloadFile(remotePath: remote, destLocalPath: download.path)
                XCTAssertEqual(try Data(contentsOf: download), data)
                // Other content, because the version already stored may be uploaded again.
                try (data + Data("!".utf8)).write(to: upload)
                XCTAssertThrowsError(try client.uploadFile(
                    remotePath: remote, localFilePath: upload.path, ifMatch: "\"stale\""
                )) { error in
                    guard case FfiError.Http(409, "ERR_CONFLICT", _, _) = error else {
                        return XCTFail("Expected HTTP 409, got \(error)")
                    }
                }
            }

            let firstPage = try client.listFiles(path: "fixtures", cursor: nil, limit: 1)
            let cursor = try XCTUnwrap(firstPage.nextCursor)
            XCTAssertEqual(try client.listFiles(path: "fixtures", cursor: cursor, limit: nil).items.count, 2)
            let share = try client.createShare(path: "fixtures/small.txt", expiresInSeconds: 60)
            XCTAssertEqual(try client.listShares().map(\.id), [share.id])
            try client.revokeShare(id: share.id)
            XCTAssertEqual(try client.listShares(), [])
            XCTAssertEqual(try client.deletePath(path: "fixtures", recursive: true).quota.usedBytes, 0)
        }
    }

    func testMirrorPreservesLocalEditsWhenTheServerReturns409() throws {
        try withTestServer { server, root in
            let client = try makeClient(server)
            let competingClient = try makeClient(server)
            let folder = root.appendingPathComponent("mirror")
            let file = folder.appendingPathComponent("report.txt")
            let competingFile = root.appendingPathComponent("competing.txt")
            let worker = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folder), client: client,
                stateDirectory: root.appendingPathComponent("state")
            )
            worker.control.setRunning(true)
            try Data("baseline".utf8).write(to: file)
            try worker.sync { _ in }
            let baseline = try XCTUnwrap(client.listFiles(path: "", cursor: nil, limit: nil).items.first)
            try Data("local edit".utf8).write(to: file)
            try Data("server edit".utf8).write(to: competingFile)
            var raced = false
            try worker.sync { update in
                guard case .transfer(let transfer) = update, transfer.path == "report.txt", !raced else { return }
                raced = true
                let overwritten = DispatchSemaphore(value: 0)
                DispatchQueue.global().async {
                    defer { overwritten.signal() }
                    do {
                        _ = try competingClient.uploadFile(
                            remotePath: "report.txt", localFilePath: competingFile.path, ifMatch: baseline.etag
                        )
                    } catch {
                        XCTFail("Could not make concurrent server edit: \(error)")
                    }
                }
                XCTAssertEqual(overwritten.wait(timeout: .now() + 5), .success)
            }
            XCTAssertTrue(raced)
            let sibling = try XCTUnwrap(FileManager.default.contentsOfDirectory(atPath: folder.path).first {
                $0.hasPrefix("report (conflict ") && $0.hasSuffix(").txt")
            })
            XCTAssertEqual(try Data(contentsOf: folder.appendingPathComponent(sibling)), Data("local edit".utf8))

            try worker.sync { _ in }
            XCTAssertEqual(try Data(contentsOf: file), Data("server edit".utf8))
            let remote = try client.listFiles(path: "", cursor: nil, limit: nil).items
            XCTAssertEqual(Set(remote.map(\.path)), ["report.txt", sibling])
            XCTAssertEqual(
                remote.first { $0.path == sibling }?.sha256,
                try hashFileSha256(localPath: folder.appendingPathComponent(sibling).path)
            )
        }
    }

    /// Completes another device's change from inside a sync callback.
    func race(_ change: @escaping () throws -> Void) {
        let done = DispatchSemaphore(value: 0)
        DispatchQueue.global().async {
            defer { done.signal() }
            do { try change() } catch { XCTFail("Competing change failed: \(error)") }
        }
        XCTAssertEqual(done.wait(timeout: .now() + 10), .success)
    }

    private func makeWorker(_ server: URL, folder: URL, root: URL) throws -> SyncWorker {
        let worker = try SyncWorker(
            configuration: DriveConfiguration(server: server, folder: folder), client: makeClient(server),
            stateDirectory: root.appendingPathComponent("state")
        )
        worker.control.setRunning(true)
        return worker
    }

    func testRemoteDeleteKeepsAVersionUploadedDuringTheSync() throws {
        try withTestServer { server, root in
            let other = try makeClient(server)
            let folder = root.appendingPathComponent("mirror")
            let worker = try makeWorker(server, folder: folder, root: root)
            let notes = folder.appendingPathComponent("Notes")
            try FileManager.default.createDirectory(at: notes, withIntermediateDirectories: true)
            // An emptied sync folder would be restored instead.
            try Data("kept".utf8).write(to: folder.appendingPathComponent("kept.txt"))
            let file = notes.appendingPathComponent("report.txt")
            try Data("baseline".utf8).write(to: file)
            try worker.sync { _ in }

            try FileManager.default.removeItem(at: notes)
            let edit = root.appendingPathComponent("edit.txt")
            try Data("edited on another device".utf8).write(to: edit)
            let baseline = try other.listFiles(path: "Notes", cursor: nil, limit: nil).items.first?.etag
            var raced = false
            var rescan = false
            try worker.sync { update in
                if case .rescan = update { rescan = true }
                // Folder summaries arrive after planning and before the delete wave.
                guard case .folders = update, !raced else { return }
                raced = true
                self.race {
                    _ = try other.uploadFile(
                        remotePath: "Notes/report.txt", localFilePath: edit.path, ifMatch: baseline
                    )
                }
            }
            XCTAssertTrue(raced)
            XCTAssertEqual(
                try other.listFiles(path: "Notes", cursor: nil, limit: nil).items.map(\.sha256),
                [try hashFileSha256(localPath: edit.path)]
            )
            XCTAssertTrue(rescan)

            try worker.sync { _ in }
            XCTAssertEqual(try Data(contentsOf: file), try Data(contentsOf: edit))
        }
    }

    func testRemoteFolderDeleteKeepsAFileThatReplacedTheFolder() throws {
        try withTestServer { server, root in
            let other = try makeClient(server)
            let folder = root.appendingPathComponent("mirror")
            let worker = try makeWorker(server, folder: folder, root: root)
            let notes = folder.appendingPathComponent("Notes")
            try FileManager.default.createDirectory(at: notes, withIntermediateDirectories: true)
            // An emptied sync folder would be restored instead.
            try Data("kept".utf8).write(to: folder.appendingPathComponent("kept.txt"))
            try worker.sync { _ in }

            try FileManager.default.removeItem(at: notes)
            let replacement = root.appendingPathComponent("replacement.txt")
            try Data("now a file".utf8).write(to: replacement)
            var raced = false
            try worker.sync { update in
                guard case .folders = update, !raced else { return }
                raced = true
                self.race {
                    _ = try other.deletePath(path: "Notes", recursive: true)
                    _ = try other.uploadFile(remotePath: "Notes", localFilePath: replacement.path, ifMatch: nil)
                }
            }
            XCTAssertTrue(raced)
            XCTAssertEqual(try other.listFiles(path: "", cursor: nil, limit: nil).items.map(\.path), ["Notes", "kept.txt"])

            try worker.sync { _ in }
            XCTAssertEqual(try Data(contentsOf: notes), Data("now a file".utf8))
        }
    }

    func testNewFileUploadNeverOverwritesAFileCreatedDuringTheSync() throws {
        // One request, then a multipart upload that only learns of the race on completion.
        for size in [16, 5 * 1024 * 1024] {
            try withTestServer { server, root in
                let other = try makeClient(server)
                let folder = root.appendingPathComponent("mirror")
                let worker = try makeWorker(server, folder: folder, root: root)
                let file = folder.appendingPathComponent("new.txt")
                let mine = Data(repeating: 1, count: size)
                let theirs = Data("created on another device".utf8)
                try mine.write(to: file)
                let competing = root.appendingPathComponent("competing.txt")
                try theirs.write(to: competing)
                let raceLock = NSLock()
                var raced = false
                try worker.sync { update in
                    guard case .transfer(let transfer) = update, transfer.path == "new.txt",
                          raceLock.withLock({ defer { raced = true }; return !raced }) else { return }
                    self.race {
                        _ = try other.uploadFile(remotePath: "new.txt", localFilePath: competing.path, ifMatch: nil)
                    }
                }
                XCTAssertTrue(raced)
                XCTAssertEqual(
                    try other.listFiles(path: "", cursor: nil, limit: nil).items.first { $0.path == "new.txt" }?.sha256,
                    try hashFileSha256(localPath: competing.path)
                )

                try worker.sync { _ in }
                XCTAssertEqual(try Data(contentsOf: file), theirs)
                let copies = try FileManager.default.contentsOfDirectory(atPath: folder.path)
                    .filter { $0.hasPrefix("new (conflict ") }
                XCTAssertEqual(copies.count, 1)
                let copy = try XCTUnwrap(copies.first)
                XCTAssertEqual(try Data(contentsOf: folder.appendingPathComponent(copy)), mine)
                XCTAssertEqual(
                    Set(try other.listFiles(path: "", cursor: nil, limit: nil).items.map(\.path)), ["new.txt", copy]
                )
            }
        }
    }

    func testTwoDevicesCreatingTheSameContentMakeNoConflictCopy() throws {
        try withTestServer { server, root in
            let other = try makeClient(server)
            let folder = root.appendingPathComponent("mirror")
            let worker = try makeWorker(server, folder: folder, root: root)
            let file = folder.appendingPathComponent("same.txt")
            try Data("same bytes".utf8).write(to: file)
            let competing = root.appendingPathComponent("competing.txt")
            try Data("same bytes".utf8).write(to: competing)
            var raced = false
            try worker.sync { update in
                guard case .transfer(let transfer) = update, transfer.path == "same.txt", !raced else { return }
                raced = true
                self.race {
                    _ = try other.uploadFile(remotePath: "same.txt", localFilePath: competing.path, ifMatch: nil)
                }
            }
            XCTAssertTrue(raced)
            try worker.sync { _ in }
            XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: folder.path), ["same.txt"])
            XCTAssertEqual(try other.listFiles(path: "", cursor: nil, limit: nil).items.map(\.version), [1])
        }
    }

    /// The server refuses the upload of an edited file, but there are no two versions to keep.
    private func checkRefusedEdit(
        _ edit: Data, race: @escaping (TailDriveFfiClient, URL, FileItem, URL) throws -> Void,
        settle: @escaping () throws -> Void = {}, line: UInt = #line
    ) throws {
        try withTestServer { server, root in
            let other = try makeClient(server)
            let folder = root.appendingPathComponent("mirror")
            let worker = try makeWorker(server, folder: folder, root: root)
            let file = folder.appendingPathComponent("report.txt")
            try Data("baseline".utf8).write(to: file)
            try worker.sync { _ in }
            let baseline = try XCTUnwrap(other.listFiles(path: "", cursor: nil, limit: nil).items.first)

            try edit.write(to: file)
            let raceLock = NSLock()
            var raced = false
            try worker.sync { update in
                guard case .folders = update, raceLock.withLock({ defer { raced = true }; return !raced }) else { return }
                self.race { try race(other, server, baseline, root) }
            }
            XCTAssertTrue(raced, line: line)
            XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: folder.path), ["report.txt"], line: line)
            XCTAssertEqual(try Data(contentsOf: file), edit, line: line)

            try settle()
            try worker.sync { _ in }
            XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: folder.path), ["report.txt"], line: line)
            XCTAssertEqual(
                try other.listFiles(path: "", cursor: nil, limit: nil).items.map(\.sha256),
                [try hashFileSha256(localPath: file.path)], line: line
            )
        }
    }

    func testRefusedEditRecreatesAFileDeletedDuringTheSync() throws {
        try checkRefusedEdit(Data("my edit".utf8), race: { other, _, _, _ in
            _ = try other.deletePath(path: "report.txt", recursive: false)
        })
    }

    func testRefusedEditMatchingTheOtherDevicesEditMakesNoConflictCopy() throws {
        try checkRefusedEdit(Data("the same edit".utf8), race: { other, _, baseline, root in
            let same = root.appendingPathComponent("same.txt")
            try Data("the same edit".utf8).write(to: same)
            _ = try other.uploadFile(remotePath: "report.txt", localFilePath: same.path, ifMatch: baseline.etag)
        })
    }

    func testRefusedEditWaitsWhileAnotherUploadIsInProgress() throws {
        var request: URLRequest?
        func send(_ request: URLRequest) throws -> Data {
            let done = DispatchSemaphore(value: 0)
            var result: Result<Data, Error> = .success(Data())
            URLSession.shared.dataTask(with: request) { data, _, error in
                result = error.map { .failure($0) } ?? .success(data ?? Data())
                done.signal()
            }.resume()
            done.wait()
            return try result.get()
        }
        try checkRefusedEdit(Data(repeating: 7, count: 9 * 1024 * 1024), race: { _, server, _, _ in
            var start = URLRequest(url: server.appendingPathComponent("v1/uploads"))
            start.httpMethod = "POST"
            start.setValue("Bearer phase4a-test-token", forHTTPHeaderField: "Authorization")
            start.setValue("application/json", forHTTPHeaderField: "Content-Type")
            start.httpBody = Data(#"{"path":"report.txt","size_bytes":10,"mime":null}"#.utf8)
            let session = try XCTUnwrap(JSONSerialization.jsonObject(with: send(start)) as? [String: Any])
            let id = try XCTUnwrap(session["upload_id"] as? String)
            start.url = server.appendingPathComponent("v1/uploads/\(id)")
            start.httpMethod = "DELETE"
            start.httpBody = nil
            request = start
        }, settle: { _ = try send(XCTUnwrap(request)) })
    }

    func testSyncStoppedDuringAConflictMoveNeverDeletesTheServerVersion() throws {
        try withTestServer { server, root in
            let other = try makeClient(server)
            let folder = root.appendingPathComponent("mirror")
            let item = folder.appendingPathComponent("item")
            let worker = try makeWorker(server, folder: folder, root: root)
            try Data("on the server".utf8).write(to: item)
            try worker.sync { _ in }
            let stored = try other.listFiles(path: "", cursor: nil, limit: nil).items.first?.sha256

            // The user puts a folder where the file was. The app stops before it can save its checkpoint again.
            try FileManager.default.removeItem(at: item)
            try FileManager.default.createDirectory(at: item, withIntermediateDirectories: false)
            try Data("inside".utf8).write(to: item.appendingPathComponent("child.txt"))
            let state = root.appendingPathComponent("state").path
            try FileManager.default.setAttributes([.posixPermissions: 0o500], ofItemAtPath: state)
            try? worker.sync { _ in }
            try FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: state)

            let restarted = try makeWorker(server, folder: folder, root: root)
            try restarted.sync { _ in }
            try restarted.sync { _ in }
            let items = try other.listFiles(path: "", cursor: nil, limit: nil).items
            XCTAssertEqual(items.first { $0.path == "item" }?.sha256, stored)
            XCTAssertEqual(try? Data(contentsOf: item), Data("on the server".utf8))
            let copy = try XCTUnwrap(items.first { $0.path.hasPrefix("item (conflict ") })
            XCTAssertEqual(
                try other.listFiles(path: copy.path, cursor: nil, limit: nil).items.map(\.name), ["child.txt"]
            )
        }
    }

    func testCancellingMultipartUploadReleasesTheSession() throws {
        try withTestServer { server, root in
            let client = try makeClient(server)
            let file = root.appendingPathComponent("upload.bin")
            let remote = "upload.bin"
            try Data(repeating: 1, count: 9 * 1024 * 1024).write(to: file)
            XCTAssertThrowsError(try client.uploadWithProgress(
                remotePath: remote, localFilePath: file.path, ifMatch: nil, observer: CancelAfterFirstChunk()
            )) { error in
                guard case FfiError.Cancelled = error else {
                    return XCTFail("Expected a cancelled transfer, got \(error)")
                }
            }
            XCTAssertEqual(try client.listFiles(path: "", cursor: nil, limit: nil).items, [])
            let newSize = 10 * 1024 * 1024
            try Data(repeating: 2, count: newSize).write(to: file)
            let retry = try client.uploadFile(remotePath: remote, localFilePath: file.path, ifMatch: nil)
            XCTAssertEqual(retry.item.sizeBytes, UInt64(newSize))
        }
    }


    func testLocalNonEmptyFolderDeletePropagatesAndDoesNotResurrect() throws {
        try withTestServer { server, root in
            let files = FileManager.default
            let folderA = root.appendingPathComponent("client-a", isDirectory: true)
            let stateA = root.appendingPathComponent("state-a", isDirectory: true)
            let folderB = root.appendingPathComponent("client-b", isDirectory: true)
            let stateB = root.appendingPathComponent("state-b", isDirectory: true)

            let clientA = try makeClient(server)
            let workerA = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folderA),
                client: clientA, stateDirectory: stateA
            )
            workerA.control.setRunning(true)

            let clientB = try makeClient(server)
            let workerB = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folderB),
                client: clientB, stateDirectory: stateB
            )
            workerB.control.setRunning(true)

            // Seed non-empty folder, nested folder, empty folder, and root file on Client A.
            let aiNotesA = folderA.appendingPathComponent("AI Notes", isDirectory: true)
            let subA = aiNotesA.appendingPathComponent("sub", isDirectory: true)
            let emptyA = folderA.appendingPathComponent("EmptyFolder", isDirectory: true)
            try files.createDirectory(at: subA, withIntermediateDirectories: true)
            try files.createDirectory(at: emptyA, withIntermediateDirectories: true)
            try Data("note 1".utf8).write(to: aiNotesA.appendingPathComponent("note1.md"))
            try Data("note 2".utf8).write(to: subA.appendingPathComponent("note2.md"))
            try Data("root note".utf8).write(to: folderA.appendingPathComponent("root.md"))
            try Data("kept".utf8).write(to: folderA.appendingPathComponent("kept.md"))

            // Sync A -> server -> B.
            try workerA.sync { _ in }
            try workerB.sync { _ in }

            let aiNotesB = folderB.appendingPathComponent("AI Notes", isDirectory: true)
            let emptyB = folderB.appendingPathComponent("EmptyFolder", isDirectory: true)
            let rootB = folderB.appendingPathComponent("root.md")
            XCTAssertTrue(files.fileExists(atPath: aiNotesB.appendingPathComponent("sub/note2.md").path))
            XCTAssertTrue(files.fileExists(atPath: emptyB.path))
            XCTAssertTrue(files.fileExists(atPath: rootB.path))

            // Add a .DS_Store inside Client B's AI Notes folder to ensure ignored metadata does not block folder deletion.
            try Data("finder-meta".utf8).write(to: aiNotesB.appendingPathComponent(".DS_Store"))

            // Delete non-empty folder, empty folder, and root file on Client A (simulate Trash move / delete).
            try files.removeItem(at: aiNotesA)
            try files.removeItem(at: emptyA)
            try files.removeItem(at: folderA.appendingPathComponent("root.md"))

            // Sync A twice to verify deletes propagate and NEVER resurrect.
            try workerA.sync { _ in }
            try workerA.sync { _ in }

            XCTAssertFalse(files.fileExists(atPath: aiNotesA.path))
            XCTAssertFalse(files.fileExists(atPath: emptyA.path))
            XCTAssertFalse(files.fileExists(atPath: folderA.appendingPathComponent("root.md").path))
            XCTAssertEqual(try clientA.listFiles(path: "", cursor: nil, limit: nil).items.map(\.path), ["kept.md"])

            // Sync B twice to verify remote deletes propagate locally and do not re-upload.
            try workerB.sync { _ in }
            try workerB.sync { _ in }

            XCTAssertFalse(files.fileExists(atPath: aiNotesB.path))
            XCTAssertFalse(files.fileExists(atPath: emptyB.path))
            XCTAssertFalse(files.fileExists(atPath: rootB.path))
            XCTAssertEqual(try clientA.listFiles(path: "", cursor: nil, limit: nil).items.map(\.path), ["kept.md"])

            // Recreating a previously deleted folder + file syncs cleanly again.
            try files.createDirectory(at: aiNotesA, withIntermediateDirectories: true)
            try Data("fresh".utf8).write(to: aiNotesA.appendingPathComponent("fresh.md"))
            try workerA.sync { _ in }
            try workerB.sync { _ in }
            XCTAssertEqual(
                try Data(contentsOf: aiNotesB.appendingPathComponent("fresh.md")),
                Data("fresh".utf8)
            )
        }
    }

    func testDeleteVsConcurrentRemoteModifyAndAddPreservesRemoteChanges() throws {
        try withTestServer { server, root in
            let files = FileManager.default
            let folderA = root.appendingPathComponent("client-a", isDirectory: true)
            let stateA = root.appendingPathComponent("state-a", isDirectory: true)
            let folderB = root.appendingPathComponent("client-b", isDirectory: true)
            let stateB = root.appendingPathComponent("state-b", isDirectory: true)

            let workerA = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folderA),
                client: try makeClient(server), stateDirectory: stateA
            )
            workerA.control.setRunning(true)

            let workerB = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folderB),
                client: try makeClient(server), stateDirectory: stateB
            )
            workerB.control.setRunning(true)

            let dirA = folderA.appendingPathComponent("AI Notes", isDirectory: true)
            try files.createDirectory(at: dirA, withIntermediateDirectories: true)
            try Data("v1".utf8).write(to: dirA.appendingPathComponent("edited.md"))
            try Data("untouched".utf8).write(to: dirA.appendingPathComponent("old.md"))
            try Data("kept".utf8).write(to: folderA.appendingPathComponent("kept.md"))

            try workerA.sync { _ in }
            try workerB.sync { _ in }

            // Client B edits edited.md and adds new.md, then syncs to server.
            let dirB = folderB.appendingPathComponent("AI Notes", isDirectory: true)
            try Data("v2 from B".utf8).write(to: dirB.appendingPathComponent("edited.md"))
            try Data("added on B".utf8).write(to: dirB.appendingPathComponent("new.md"))
            try workerB.sync { _ in }

            // Client A deletes the entire AI Notes folder locally before seeing B's changes.
            try files.removeItem(at: dirA)
            try workerA.sync { _ in }
            try workerB.sync { _ in }

            // Remote edit and addition are preserved on both clients; untouched old.md is deleted everywhere.
            XCTAssertEqual(try Data(contentsOf: dirA.appendingPathComponent("edited.md")), Data("v2 from B".utf8))
            XCTAssertEqual(try Data(contentsOf: dirA.appendingPathComponent("new.md")), Data("added on B".utf8))
            XCTAssertFalse(files.fileExists(atPath: dirA.appendingPathComponent("old.md").path))
            XCTAssertFalse(files.fileExists(atPath: dirB.appendingPathComponent("old.md").path))
        }
    }

    func testLegacyCheckpointUpgradeInfersFoldersAndAvoidsSpuriousDeletes() throws {
        try withTestServer { server, root in
            let files = FileManager.default
            let folder = root.appendingPathComponent("client", isDirectory: true)
            let state = root.appendingPathComponent("state", isDirectory: true)
            let client = try makeClient(server)

            // Upload two folders on remote: SyncedDir/a.md and UntrackedDir/b.md.
            _ = try client.createFolder(path: "SyncedDir")
            let tmpA = root.appendingPathComponent("a.md")
            try Data("hello".utf8).write(to: tmpA)
            let uploadedA = try client.uploadFile(remotePath: "SyncedDir/a.md", localFilePath: tmpA.path, ifMatch: nil)

            _ = try client.createFolder(path: "UntrackedDir")
            let tmpB = root.appendingPathComponent("b.md")
            try Data("world".utf8).write(to: tmpB)
            _ = try client.uploadFile(remotePath: "UntrackedDir/b.md", localFilePath: tmpB.path, ifMatch: nil)

            // Create local folder and write a legacy Checkpoint JSON (no "folders" field) that only knew about SyncedDir/a.md.
            try files.createDirectory(at: folder, withIntermediateDirectories: true)
            try files.createDirectory(at: state, withIntermediateDirectories: true)
            let legacyPayload: [String: Any] = [
                "files": [
                    "SyncedDir/a.md": [
                        "sha256": uploadedA.item.sha256!,
                        "etag": uploadedA.item.etag!,
                        "version": uploadedA.item.version,
                    ]
                ],
                "recent": [],
            ]
            let legacyData = try JSONSerialization.data(withJSONObject: legacyPayload)
            let decoded = try JSONDecoder().decode(Checkpoint.self, from: legacyData)
            XCTAssertEqual(decoded.folders, ["SyncedDir"])

            let syncedDir = folder.appendingPathComponent("SyncedDir", isDirectory: true)
            try files.createDirectory(at: syncedDir, withIntermediateDirectories: true)
            try Data("hello".utf8).write(to: syncedDir.appendingPathComponent("a.md"))

            let workerInit = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folder),
                client: client, stateDirectory: state
            )
            workerInit.control.setRunning(true)
            try workerInit.sync { _ in }

            // Rewrite checkpoint to legacy format (no "folders" key, only SyncedDir/a.md) and drop UntrackedDir locally.
            try files.removeItem(at: folder.appendingPathComponent("UntrackedDir"))
            let checkpointURL = try XCTUnwrap(
                try files.contentsOfDirectory(at: state, includingPropertiesForKeys: nil).first { $0.pathExtension == "json" }
            )
            try legacyData.write(to: checkpointURL)

            // SyncedDir is gone from disk when the upgraded app starts. The old baseline cannot tell
            // whether this is still the same folder.
            try files.removeItem(at: syncedDir)

            let upgradedWorker = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folder),
                client: client, stateDirectory: state
            )
            upgradedWorker.control.setRunning(true)
            try upgradedWorker.sync { _ in }

            // Both folders are restored, NOT deleted!
            XCTAssertEqual(try Data(contentsOf: syncedDir.appendingPathComponent("a.md")), Data("hello".utf8))
            XCTAssertEqual(
                try Data(contentsOf: folder.appendingPathComponent("UntrackedDir/b.md")),
                Data("world".utf8)
            )
            let remoteRoot = { try client.listFiles(path: "", cursor: nil, limit: nil).items.map(\.path) }
            XCTAssertEqual(try remoteRoot(), ["SyncedDir", "UntrackedDir"])

            // From then on a delete is a delete.
            try files.removeItem(at: syncedDir)
            try upgradedWorker.sync { _ in }
            XCTAssertEqual(try remoteRoot(), ["UntrackedDir"])
        }
    }

    func testOnlineOnlyFolderCreatesPlaceholdersEvictsOfflineCopiesAndHydratesOnOpen() throws {
        try withTestServer { server, root in
            let files = FileManager.default
            let folderA = root.appendingPathComponent("client-a", isDirectory: true)
            let stateA = root.appendingPathComponent("state-a", isDirectory: true)
            let folderB = root.appendingPathComponent("client-b", isDirectory: true)
            let stateB = root.appendingPathComponent("state-b", isDirectory: true)

            let clientA = try makeClient(server)
            let workerA = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folderA),
                client: clientA, stateDirectory: stateA
            )
            workerA.control.setRunning(true)

            let clientB = try makeClient(server)
            let workerB = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folderB),
                client: clientB, stateDirectory: stateB
            )
            workerB.control.setRunning(true)

            // Seed three folders: Camera Uploads, s23, and SecondBrain.
            let photoData = Data(repeating: 0x41, count: 64 * 1024)
            let videoData = Data(repeating: 0x42, count: 128 * 1024)
            let noteData = Data("# SecondBrain note\n".utf8)

            try files.createDirectory(at: folderA.appendingPathComponent("Camera Uploads"), withIntermediateDirectories: true)
            try files.createDirectory(at: folderA.appendingPathComponent("s23/DCIM"), withIntermediateDirectories: true)
            try files.createDirectory(at: folderA.appendingPathComponent("SecondBrain"), withIntermediateDirectories: true)
            try photoData.write(to: folderA.appendingPathComponent("Camera Uploads/photo1.jpg"))
            try videoData.write(to: folderA.appendingPathComponent("s23/DCIM/vid1.mp4"))
            try noteData.write(to: folderA.appendingPathComponent("SecondBrain/note.md"))

            // Initial default offline sync A -> server -> B.
            try workerA.sync { _ in }
            try workerB.sync { _ in }

            let photoB = folderB.appendingPathComponent("Camera Uploads/photo1.jpg")
            let vid1B = folderB.appendingPathComponent("s23/DCIM/vid1.mp4")
            let noteB = folderB.appendingPathComponent("SecondBrain/note.md")
            XCTAssertEqual(try Data(contentsOf: photoB), photoData)
            XCTAssertEqual(try Data(contentsOf: vid1B), videoData)
            XCTAssertEqual(try Data(contentsOf: noteB), noteData)

            // Mark Camera Uploads and s23 as online-only on the server.
            _ = try workerA.setSyncMode(path: "Camera Uploads", mode: .onlineOnly)
            _ = try workerA.setSyncMode(path: "s23", mode: .onlineOnly)

            // Sync both clients: verified offline files are safely evicted to tiny .taildrive placeholders!
            try workerA.sync { _ in }
            var lastSummaries: [FolderSyncSummary] = []
            try workerB.sync { update in
                if case .folders(let summaries, _, _) = update { lastSummaries = summaries }
            }

            let photoBStub = PlaceholderStub.placeholderURL(for: photoB)
            let vid1BStub = PlaceholderStub.placeholderURL(for: vid1B)
            XCTAssertFalse(files.fileExists(atPath: photoB.path))
            XCTAssertFalse(files.fileExists(atPath: vid1B.path))
            XCTAssertTrue(files.fileExists(atPath: photoBStub.path))
            XCTAssertTrue(files.fileExists(atPath: vid1BStub.path))
            XCTAssertTrue(files.fileExists(atPath: noteB.path)) // SecondBrain remains available offline!

            let stubInfo = try XCTUnwrap(PlaceholderStub.read(from: vid1BStub, expectedPath: "s23/DCIM/vid1.mp4"))
            XCTAssertEqual(stubInfo.sizeBytes, UInt64(videoData.count))
            let stubDiskSize = try XCTUnwrap(
                (files.attributesOfItem(atPath: vid1BStub.path)[.size] as? NSNumber)?.intValue
            )
            XCTAssertEqual(stubDiskSize, 0)
            XCTAssertTrue(FinderDecoration.hasOnlineOnlyTag(at: vid1BStub))
            XCTAssertTrue(FinderDecoration.hasOnlineOnlyTag(at: folderB.appendingPathComponent("s23")))
            XCTAssertTrue(FinderDecoration.hasOnlineOnlyTag(at: folderB.appendingPathComponent("s23/DCIM")))
            XCTAssertFalse(FinderDecoration.hasOnlineOnlyTag(at: folderB.appendingPathComponent("SecondBrain")))

            let s23Summary = try XCTUnwrap(lastSummaries.first { $0.path == "s23" })
            XCTAssertEqual(s23Summary.syncMode, .onlineOnly)
            XCTAssertEqual(s23Summary.localBytes, 0)
            XCTAssertEqual(s23Summary.placeholderCount, 1)

            // New file added on server under s23 arrives on Client B directly as a placeholder.
            let vid2Data = Data(repeating: 0x43, count: 96 * 1024)
            let tmpVid2 = root.appendingPathComponent("vid2.mp4")
            try vid2Data.write(to: tmpVid2)
            _ = try clientA.uploadFile(remotePath: "s23/DCIM/vid2.mp4", localFilePath: tmpVid2.path, ifMatch: nil)

            try workerB.sync { _ in }
            let vid2B = folderB.appendingPathComponent("s23/DCIM/vid2.mp4")
            let vid2BStub = PlaceholderStub.placeholderURL(for: vid2B)
            XCTAssertFalse(files.fileExists(atPath: vid2B.path))
            XCTAssertNotNil(PlaceholderStub.read(from: vid2BStub, expectedPath: "s23/DCIM/vid2.mp4"))

            // Double-clicking / opening vid1.mp4.taildrive hydrates it locally on Client B only.
            let hydratedURL = try workerB.hydrate(path: "s23/DCIM/vid1.mp4") { _ in }
            XCTAssertEqual(hydratedURL.standardizedFileURL, vid1B.standardizedFileURL)
            XCTAssertEqual(try Data(contentsOf: vid1B), videoData)
            XCTAssertFalse(files.fileExists(atPath: vid1BStub.path))

            // Subsequent sync keeps vid1.mp4 hydrated on Client B while vid2.mp4 remains a placeholder.
            try workerB.sync { update in
                if case .folders(let summaries, _, _) = update { lastSummaries = summaries }
            }
            XCTAssertEqual(try Data(contentsOf: vid1B), videoData)
            XCTAssertFalse(files.fileExists(atPath: vid2B.path))
            let s23AfterHydrate = try XCTUnwrap(lastSummaries.first { $0.path == "s23" })
            XCTAssertEqual(s23AfterHydrate.hydratedFileCount, 1)
            XCTAssertEqual(s23AfterHydrate.localBytes, UInt64(videoData.count))

            // Freeing local copies re-evicts vid1.mp4 back to a placeholder.
            try workerB.freeLocalCopies(under: "s23")
            try workerB.sync { _ in }
            XCTAssertFalse(files.fileExists(atPath: vid1B.path))
            XCTAssertTrue(files.fileExists(atPath: vid1BStub.path))

            // Switching Camera Uploads back to Available offline re-downloads the real file on Client B
            // and clears the Finder Online-only tag on both folder and file.
            _ = try workerB.setSyncMode(path: "Camera Uploads", mode: .offline)
            try workerB.sync { _ in }
            XCTAssertEqual(try Data(contentsOf: photoB), photoData)
            XCTAssertFalse(files.fileExists(atPath: photoBStub.path))
            XCTAssertFalse(FinderDecoration.hasOnlineOnlyTag(at: folderB.appendingPathComponent("Camera Uploads")))
            XCTAssertFalse(FinderDecoration.hasOnlineOnlyTag(at: photoB))
        }
    }

    func testLegacyBodyJsonPlaceholderUpgradesToZeroByteXattrAndTag() throws {
        try withTestServer { server, root in
            let files = FileManager.default
            let folder = root.appendingPathComponent("client", isDirectory: true)
            let state = root.appendingPathComponent("state", isDirectory: true)
            let client = try makeClient(server)
            let worker = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folder),
                client: client, stateDirectory: state
            )
            worker.control.setRunning(true)

            let camDir = folder.appendingPathComponent("Camera Uploads", isDirectory: true)
            try files.createDirectory(at: camDir, withIntermediateDirectories: true)
            let photo = camDir.appendingPathComponent("legacy.jpg")
            try Data("photo-data".utf8).write(to: photo)
            try worker.sync { _ in }
            _ = try client.setSyncMode(path: "Camera Uploads", syncMode: .onlineOnly)
            try worker.sync { _ in }

            let stubURL = PlaceholderStub.placeholderURL(for: photo)
            let stub = try XCTUnwrap(PlaceholderStub.read(from: stubURL, expectedPath: "Camera Uploads/legacy.jpg"))

            // Overwrite with a v1 body-JSON placeholder (non-zero size, no xattr, no Finder tag).
            try files.removeItem(at: stubURL)
            let legacyBody = try JSONEncoder().encode(stub)
            try legacyBody.write(to: stubURL)
            XCTAssertGreaterThan(
                try XCTUnwrap((files.attributesOfItem(atPath: stubURL.path)[.size] as? NSNumber)?.intValue),
                0
            )
            XCTAssertFalse(FinderDecoration.hasOnlineOnlyTag(at: stubURL))

            // Next sync transparently upgrades it to a 0-byte xattr placeholder with the Online-only Finder tag.
            try worker.sync { _ in }
            XCTAssertEqual(
                try XCTUnwrap((files.attributesOfItem(atPath: stubURL.path)[.size] as? NSNumber)?.intValue),
                0
            )
            XCTAssertTrue(FinderDecoration.hasOnlineOnlyTag(at: stubURL))
            XCTAssertEqual(
                PlaceholderStub.read(from: stubURL, expectedPath: "Camera Uploads/legacy.jpg")?.sha256,
                stub.sha256
            )
        }
    }

    func testOnlineOnlyUploadsLocalEditsFirstAndPropagatesPlaceholderDelete() throws {
        try withTestServer { server, root in
            let files = FileManager.default
            let folderA = root.appendingPathComponent("client-a", isDirectory: true)
            let stateA = root.appendingPathComponent("state-a", isDirectory: true)
            let clientA = try makeClient(server)
            let workerA = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folderA),
                client: clientA, stateDirectory: stateA
            )
            workerA.control.setRunning(true)

            let s23Dir = folderA.appendingPathComponent("s23", isDirectory: true)
            try files.createDirectory(at: s23Dir, withIntermediateDirectories: true)
            let doc = s23Dir.appendingPathComponent("journal.txt")
            try Data("v1".utf8).write(to: doc)
            try workerA.sync { _ in }

            // Mark s23 online-only on the server, then edit local file BEFORE syncing.
            _ = try clientA.setSyncMode(path: "s23", syncMode: .onlineOnly)
            try Data("v2-unsaved-local-edit".utf8).write(to: doc)

            // Sync MUST upload v2 first and only then evict to placeholder with v2's hash!
            try workerA.sync { _ in }
            let serverItems = try clientA.listFiles(path: "s23", cursor: nil, limit: nil).items
            let serverDoc = try XCTUnwrap(serverItems.first { $0.path == "s23/journal.txt" })
            let downloaded = root.appendingPathComponent("verify-v2.txt")
            try clientA.downloadFile(remotePath: "s23/journal.txt", destLocalPath: downloaded.path)
            XCTAssertEqual(try Data(contentsOf: downloaded), Data("v2-unsaved-local-edit".utf8))

            let stubURL = PlaceholderStub.placeholderURL(for: doc)
            XCTAssertFalse(files.fileExists(atPath: doc.path))
            let stub = try XCTUnwrap(PlaceholderStub.read(from: stubURL, expectedPath: "s23/journal.txt"))
            XCTAssertEqual(stub.sha256, serverDoc.sha256)

            // Deleting the .taildrive placeholder locally deletes the remote file cleanly.
            try files.removeItem(at: stubURL)
            try workerA.sync { _ in }
            try workerA.sync { _ in }
            XCTAssertTrue(try clientA.listFiles(path: "s23", cursor: nil, limit: nil).items.isEmpty)
        }
    }

    func makeClient(_ server: URL) throws -> TailDriveFfiClient {
        try TailDriveFfiClient(baseUrl: server.absoluteString, bearerToken: "phase4a-test-token")
    }

    func withTemporaryDirectory(_ body: (URL) throws -> Void) throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: root) }
        try body(root)
    }

    func withTestServer(_ run: (URL, URL) throws -> Void) throws {
        try withTemporaryDirectory { root in
            let repository = URL(fileURLWithPath: #filePath)
                .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
                .deletingLastPathComponent().deletingLastPathComponent()
            let targetDir: URL
            if let configured = ProcessInfo.processInfo.environment["CARGO_TARGET_DIR"], !configured.isEmpty {
                targetDir = configured.hasPrefix("/")
                    ? URL(fileURLWithPath: configured, isDirectory: true)
                    : repository.appendingPathComponent(configured, isDirectory: true)
            } else {
                targetDir = repository.appendingPathComponent("target", isDirectory: true)
            }
            let candidate = targetDir.appendingPathComponent("debug/taildrive-server")
            let executable = try XCTUnwrap(
                FileManager.default.isExecutableFile(atPath: candidate.path) ? candidate : nil,
                "Build the loopback test server with cargo test --workspace or cargo build -p taildrive-server."
            )

            let log = root.appendingPathComponent("server.log")
            try Data().write(to: log)
            let handle = try FileHandle(forWritingTo: log)
            defer { try? handle.close() }
            let server = Process()
            server.executableURL = executable
            server.currentDirectoryURL = root
            server.environment = [
                "TAILDRIVE_BIND": "127.0.0.1:0", "TAILDRIVE_DATA_DIR": root.appendingPathComponent("data").path,
                "TAILDRIVE_API_TOKENS": "phase4a-test-token", "TAILDRIVE_FREE_FLOOR_BYTES": "0",
                "TAILDRIVE_STORAGE_DRIVER": "local-fs", "RUST_LOG": "info", "NO_COLOR": "1",
            ]
            server.standardOutput = handle
            server.standardError = handle
            try server.run()
            defer {
                if server.isRunning { server.terminate() }
                server.waitUntilExit()
            }
            let deadline = ProcessInfo.processInfo.systemUptime + 5
            while server.isRunning && ProcessInfo.processInfo.systemUptime < deadline {
                let contents = try String(contentsOf: log, encoding: .utf8)
                if let address = contents.range(of: #"127\.0\.0\.1:[0-9]+"#, options: .regularExpression),
                   let baseURL = URL(string: "http://" + contents[address]) {
                    try run(baseURL, root)
                    return
                }
                Thread.sleep(forTimeInterval: 0.025)
            }
            XCTFail("Loopback TailDrive server failed to start: \(try String(contentsOf: log, encoding: .utf8))")
        }
    }

    func testPreviewCacheStoresReadOnlyAndPrunesLRU() throws {
        try withTemporaryDirectory { root in
            let cache = PreviewCache(root: root.appendingPathComponent("cache"), maxBytes: 150)
            let tmp1 = root.appendingPathComponent("a.jpg")
            let tmp2 = root.appendingPathComponent("b.jpg")
            try Data(repeating: 0x41, count: 100).write(to: tmp1)
            try Data(repeating: 0x42, count: 100).write(to: tmp2)

            let sha1 = String(repeating: "a", count: 64)
            let sha2 = String(repeating: "b", count: 64)

            let cached1 = try cache.install(from: tmp1, sha256: sha1, filename: "a.jpg")
            XCTAssertEqual(cache.cachedFile(sha256: sha1, filename: "a.jpg")?.path, cached1.path)
            let perms = try FileManager.default.attributesOfItem(atPath: cached1.path)[.posixPermissions] as? NSNumber
            XCTAssertEqual(perms?.intValue, 0o444)

            // Ensure strictly newer mtime before installing second entry over the 150B budget.
            try FileManager.default.setAttributes([.modificationDate: Date(timeIntervalSinceNow: -60)], ofItemAtPath: cached1.path)
            try FileManager.default.setAttributes([.modificationDate: Date(timeIntervalSinceNow: -60)], ofItemAtPath: cached1.deletingLastPathComponent().path)
            let cached2 = try cache.install(from: tmp2, sha256: sha2, filename: "b.jpg")
            XCTAssertNotNil(cache.cachedFile(sha256: sha2, filename: "b.jpg"))
            XCTAssertEqual(cached2.lastPathComponent, "b.jpg")
            XCTAssertNil(cache.cachedFile(sha256: sha1, filename: "a.jpg"))
        }
    }

    func testThumbnailXattrPersistsAcrossStubRewrite() throws {
        try withTemporaryDirectory { root in
            let sha = String(repeating: "c", count: 64)
            let stubURL = root.appendingPathComponent("photo.jpg.taildrive")
            let item = FileItem(
                id: "f_thumb",
                name: "photo.jpg",
                path: "s23/photo.jpg",
                kind: .file,
                sizeBytes: 4096,
                mime: "image/jpeg",
                sha256: sha,
                version: 1,
                etag: "\"v1\"",
                updatedAt: "2026-12-07T00:00:00Z",
                syncMode: .onlineOnly,
                syncModeInherited: true,
                folderBytes: nil,
                folderFileCount: nil
            )
            let stub = try XCTUnwrap(PlaceholderStub(item: item, server: URL(string: "https://example.ts.net")!))
            try PlaceholderStub.write(stub, to: stubURL)
            XCTAssertFalse(FinderDecoration.hasThumbnailState(forSha: sha, at: stubURL))

            let fakeJpeg = Data([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10])
            // Backdate mtime to verify writeThumbnail bumps mtime so QuickLook ThumbnailsAgent
            // invalidates any cached fallback icon or stale thumbnail.
            let past = Date(timeIntervalSinceNow: -120)
            try FileManager.default.setAttributes([.modificationDate: past], ofItemAtPath: stubURL.path)
            FinderDecoration.writeThumbnail(fakeJpeg, sha256: sha, at: stubURL)
            XCTAssertTrue(FinderDecoration.hasThumbnailState(forSha: sha, at: stubURL))
            XCTAssertEqual(FinderDecoration.readThumbnail(at: stubURL), fakeJpeg)
            let updatedMtime = try XCTUnwrap(
                FileManager.default.attributesOfItem(atPath: stubURL.path)[.modificationDate] as? Date
            )
            XCTAssertGreaterThan(updatedMtime.timeIntervalSince(past), 60)

            // Rewriting the stub with the same sha must preserve the thumbnail xattr.
            try PlaceholderStub.write(stub, to: stubURL)
            XCTAssertEqual(FinderDecoration.readThumbnail(at: stubURL), fakeJpeg)
            XCTAssertEqual((try FileManager.default.attributesOfItem(atPath: stubURL.path)[.size] as? NSNumber)?.int64Value, 0)
        }
    }

    func testInvalidatePlaceholderThumbnailsTouchesOnlyPlaceholders() throws {
        try withTemporaryDirectory { root in
            let sub = root.appendingPathComponent("s23/DCIM", isDirectory: true)
            try FileManager.default.createDirectory(at: sub, withIntermediateDirectories: true)
            let stubA = sub.appendingPathComponent("DSC08451.jpg.taildrive")
            let regular = sub.appendingPathComponent("notes.md")
            try Data().write(to: stubA)
            try Data("hello".utf8).write(to: regular)

            let past = Date(timeIntervalSinceNow: -180)
            try FileManager.default.setAttributes([.modificationDate: past], ofItemAtPath: stubA.path)
            try FileManager.default.setAttributes([.modificationDate: past], ofItemAtPath: regular.path)

            let count = FinderDecoration.invalidatePlaceholderThumbnails(under: root)
            XCTAssertEqual(count, 1)

            let stubMtime = try XCTUnwrap(
                FileManager.default.attributesOfItem(atPath: stubA.path)[.modificationDate] as? Date
            )
            let regularMtime = try XCTUnwrap(
                FileManager.default.attributesOfItem(atPath: regular.path)[.modificationDate] as? Date
            )
            XCTAssertGreaterThan(stubMtime.timeIntervalSince(past), 120)
            XCTAssertLessThan(abs(regularMtime.timeIntervalSince(past)), 2)
        }
    }

    func testAutoEvictsOldestIdleHydratedCopiesOverBudgetWithoutLosingEdits() throws {
        try withTestServer { server, root in
            let files = FileManager.default
            let folder = root.appendingPathComponent("client", isDirectory: true)
            let state = root.appendingPathComponent("state", isDirectory: true)
            let client = try makeClient(server)

            // Upload two 100 KB files into an online-only folder.
            let dir = folder.appendingPathComponent("Camera Uploads", isDirectory: true)
            try files.createDirectory(at: dir, withIntermediateDirectories: true)
            let dataA = Data(repeating: 0x31, count: 100 * 1024)
            let dataB = Data(repeating: 0x32, count: 100 * 1024)
            let fileA = dir.appendingPathComponent("a.jpg")
            let fileB = dir.appendingPathComponent("b.jpg")
            try dataA.write(to: fileA)
            try dataB.write(to: fileB)

            // Configure a tight 150 KB auto-evict cache limit with 0s grace period for testing.
            let worker = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folder),
                client: client,
                stateDirectory: state,
                autoEvictMaxBytes: 150 * 1024,
                autoEvictMaxIdleAge: 7 * 24 * 60 * 60,
                autoEvictMinGraceAge: 0
            )
            worker.control.setRunning(true)
            try worker.sync { _ in }
            _ = try worker.setSyncMode(path: "Camera Uploads", mode: .onlineOnly)
            try worker.sync { _ in }

            // Hydrate a.jpg first, then b.jpg so total hydrated (200 KB) exceeds 150 KB budget.
            _ = try worker.hydrate(path: "Camera Uploads/a.jpg") { _ in }
            try files.setAttributes([.modificationDate: Date(timeIntervalSinceNow: -120)], ofItemAtPath: fileA.path)
            Thread.sleep(forTimeInterval: 0.05)
            _ = try worker.hydrate(path: "Camera Uploads/b.jpg") { _ in }

            // Sync triggers automatic LRU space reclamation: oldest (a.jpg) reverts to 0 B placeholder,
            // while newest (b.jpg) stays hydrated under the 75% target!
            try worker.sync { _ in }
            XCTAssertFalse(files.fileExists(atPath: fileA.path))
            XCTAssertTrue(files.fileExists(atPath: PlaceholderStub.placeholderURL(for: fileA).path))
            XCTAssertTrue(files.fileExists(atPath: fileB.path))
        }
    }

    func testParallelFullDuplexSyncAndConcurrentHydration() throws {
        try withTestServer { server, root in
            let files = FileManager.default
            let folderA = root.appendingPathComponent("client-a", isDirectory: true)
            let stateA = root.appendingPathComponent("state-a", isDirectory: true)
            let folderB = root.appendingPathComponent("client-b", isDirectory: true)
            let stateB = root.appendingPathComponent("state-b", isDirectory: true)

            let workerA = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folderA),
                client: try makeClient(server),
                stateDirectory: stateA
            )
            workerA.control.setRunning(true)

            let workerB = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folderB),
                client: try makeClient(server),
                stateDirectory: stateB
            )
            workerB.control.setRunning(true)

            // 1. Parallel multi-file upload from Client A (nested folders + mix of small & >4 MiB multipart files).
            try files.createDirectory(at: folderA.appendingPathComponent("batch/sub1"), withIntermediateDirectories: true)
            try files.createDirectory(at: folderA.appendingPathComponent("batch/sub2"), withIntermediateDirectories: true)
            let seedPayloads: [String: Data] = [
                "batch/sub1/a1.bin": Data(repeating: 0x11, count: 128 * 1024),
                "batch/sub1/a2.bin": Data(repeating: 0x12, count: 5 * 1024 * 1024 + 31),
                "batch/sub2/a3.bin": Data(repeating: 0x13, count: 256 * 1024),
                "batch/sub2/a4.bin": Data(repeating: 0x14, count: 5 * 1024 * 1024 + 97),
            ]
            for (rel, data) in seedPayloads {
                try data.write(to: folderA.appendingPathComponent(rel))
            }

            var seenDirections: [String: Transfer.Direction] = [:]
            try workerA.sync { update in
                if case .transfer(let transfer) = update {
                    seenDirections[transfer.path] = transfer.direction
                }
            }
            for rel in seedPayloads.keys {
                XCTAssertEqual(seenDirections[rel], .upload)
            }

            // 2. Full-duplex sync on Client B: local files to upload AT THE SAME TIME as remote files to download!
            try files.createDirectory(at: folderB.appendingPathComponent("local-out"), withIntermediateDirectories: true)
            let localPayloads: [String: Data] = [
                "local-out/b1.bin": Data(repeating: 0x21, count: 192 * 1024),
                "local-out/b2.bin": Data(repeating: 0x22, count: 5 * 1024 * 1024 + 13),
                "local-out/b3.bin": Data(repeating: 0x23, count: 320 * 1024),
                "local-out/b4.bin": Data(repeating: 0x24, count: 5 * 1024 * 1024 + 41),
            ]
            for (rel, data) in localPayloads {
                try data.write(to: folderB.appendingPathComponent(rel))
            }

            var duplexDirections: [String: Transfer.Direction] = [:]
            var activePaths: Set<String> = []
            var maxConcurrentTransfers = 0
            try workerB.sync { update in
                switch update {
                case .transfer(let transfer):
                    duplexDirections[transfer.path] = transfer.direction
                    activePaths.insert(transfer.path)
                    maxConcurrentTransfers = max(maxConcurrentTransfers, activePaths.count)
                case .finished(let path):
                    activePaths.remove(path)
                default:
                    break
                }
            }
            XCTAssertGreaterThanOrEqual(maxConcurrentTransfers, 2, "expected multiple overlapping parallel transfers")
            for (rel, expected) in seedPayloads {
                XCTAssertEqual(duplexDirections[rel], .download)
                XCTAssertEqual(try Data(contentsOf: folderB.appendingPathComponent(rel)), expected)
            }
            for rel in localPayloads.keys {
                XCTAssertEqual(duplexDirections[rel], .upload)
            }

            // Client A downloads all of Client B's parallel uploads cleanly.
            try workerA.sync { _ in }
            for (rel, expected) in localPayloads {
                XCTAssertEqual(try Data(contentsOf: folderA.appendingPathComponent(rel)), expected)
            }

            // 3. Switch `batch` to online-only, then test concurrent on-demand hydrate(path:) calls
            //    on multiple distinct placeholders + duplicate same-path coalescing!
            _ = try workerB.setSyncMode(path: "batch", mode: .onlineOnly)
            try workerB.sync { _ in }
            for rel in seedPayloads.keys {
                XCTAssertFalse(files.fileExists(atPath: folderB.appendingPathComponent(rel).path))
                XCTAssertTrue(files.fileExists(atPath: PlaceholderStub.placeholderURL(for: folderB.appendingPathComponent(rel)).path))
            }

            let hydrateTargets = [
                "batch/sub1/a1.bin",
                "batch/sub1/a2.bin",
                "batch/sub1/a2.bin", // duplicate same-path request must coalesce cleanly
                "batch/sub2/a3.bin",
            ]
            let hydrateGroup = DispatchGroup()
            let hydrateLock = NSLock()
            var hydrateErrors: [Error] = []
            for target in hydrateTargets {
                hydrateGroup.enter()
                DispatchQueue.global(qos: .userInitiated).async {
                    defer { hydrateGroup.leave() }
                    do {
                        _ = try workerB.hydrate(path: target) { _ in }
                    } catch {
                        hydrateLock.withLock { hydrateErrors.append(error) }
                    }
                }
            }
            hydrateGroup.wait()
            XCTAssertTrue(hydrateErrors.isEmpty, "unexpected concurrent hydration errors: \(hydrateErrors)")
            for target in Set(hydrateTargets) {
                XCTAssertEqual(try Data(contentsOf: folderB.appendingPathComponent(target)), seedPayloads[target])
            }

            // 4. Switch `batch` back to available offline to exercise parallel materialization hydration wave.
            _ = try workerB.setSyncMode(path: "batch", mode: .offline)
            try workerB.sync { _ in }
            for (rel, expected) in seedPayloads {
                XCTAssertEqual(try Data(contentsOf: folderB.appendingPathComponent(rel)), expected)
            }
        }
    }

    func testFastAsciiPathNormalizationMatchesRustExactly() throws {
        let cases: [(parent: String, name: String)] = [
            ("", "notes.md"),
            ("SecondBrain/books", "README (2026).txt"),
            ("s23/DCIM", "IMG_0001.JPG"),
            ("docs", "cafe\u{301}.txt"),
            ("", "🎉"),
            ("a", "b\\c"),
            ("a", "bad\tname"),
            ("a", ".."),
            ("a", "."),
            ("", ""),
            (String(repeating: "a", count: 1020), "12345"),
        ]
        for (parent, name) in cases {
            let combined = parent.isEmpty ? name : "\(parent)/\(name)"
            let fastResult = Result { try LocalMirror.normalizeChildPath(parent: parent, name: name) }
            let rustResult = Result { try TailDriveFFI.normalizeDrivePath(raw: combined) }
            switch (fastResult, rustResult) {
            case (.success(let a), .success(let b)):
                XCTAssertEqual(Array(a.utf8), Array(b.utf8), "mismatch for \(combined)")
            case (.failure, .failure):
                break
            default:
                XCTFail("Result mismatch for \(combined): fast=\(fastResult) rust=\(rustResult)")
            }
        }
    }

    func testIdleSyncShortCircuitsWithoutRewritingCheckpointOrEmittingPerFileFinishedStorm() throws {
        try withTestServer { server, root in
            let files = FileManager.default
            let folderA = root.appendingPathComponent("client-a", isDirectory: true)
            let stateA = root.appendingPathComponent("state-a", isDirectory: true)
            let clientA = try makeClient(server)
            let clientB = try makeClient(server)
            let workerA = try SyncWorker(
                configuration: DriveConfiguration(server: server, folder: folderA),
                client: clientA, stateDirectory: stateA
            )
            workerA.control.setRunning(true)

            try files.createDirectory(at: folderA.appendingPathComponent("docs"), withIntermediateDirectories: true)
            for idx in 0..<10 {
                try Data("file-\(idx)".utf8).write(to: folderA.appendingPathComponent("docs/f\(idx).txt"))
            }

            // First sync uploads everything; second sync converges at the post-upload change_seq.
            try workerA.sync { _ in }
            try workerA.sync { _ in }
            XCTAssertTrue(workerA.supportsRemoteChangeSeq)

            let stateFiles = try files.contentsOfDirectory(at: stateA, includingPropertiesForKeys: nil)
            let checkpointURL = try XCTUnwrap(stateFiles.first { $0.pathExtension == "json" })
            var stBefore = stat()
            XCTAssertEqual(lstat(checkpointURL.path, &stBefore), 0)

            // Idle cycle with assumeLocalClean=true short-circuits immediately (zero folders/reconcile/finished, zero checkpoint rewrite).
            var idleCleanUpdates: [String] = []
            try workerA.sync(assumeLocalClean: true) { update in
                switch update {
                case .finished(let p): idleCleanUpdates.append("finished:\(p)")
                case .reconcileFinished: idleCleanUpdates.append("reconcile")
                case .folders: idleCleanUpdates.append("folders")
                default: break
                }
            }
            XCTAssertTrue(idleCleanUpdates.isEmpty, "expected idle short-circuit, got \(idleCleanUpdates)")

            // Idle cycle with assumeLocalClean=false scans locally, emits 0 per-file .finished events, and does NOT rewrite checkpoint.json.
            var idleScanFinishedCount = 0
            var sawBatchedReconcile = false
            try workerA.sync(assumeLocalClean: false) { update in
                switch update {
                case .finished: idleScanFinishedCount += 1
                case .reconcileFinished(let keeping):
                    sawBatchedReconcile = keeping.isEmpty
                default: break
                }
            }
            XCTAssertEqual(idleScanFinishedCount, 0)
            XCTAssertTrue(sawBatchedReconcile)

            var stAfter = stat()
            XCTAssertEqual(lstat(checkpointURL.path, &stAfter), 0)
            XCTAssertEqual(stBefore.st_ino, stAfter.st_ino, "checkpoint.json must not be rewritten when unchanged")
            XCTAssertEqual(stBefore.st_mtimespec.tv_sec, stAfter.st_mtimespec.tv_sec)
            XCTAssertEqual(stBefore.st_mtimespec.tv_nsec, stAfter.st_mtimespec.tv_nsec)

            // Remote mutation by another client bumps change_seq and wakes even an assumeLocalClean=true sync!
            let remoteTmp = root.appendingPathComponent("from-b.txt")
            try Data("hello from B".utf8).write(to: remoteTmp)
            _ = try clientB.uploadFile(remotePath: "docs/from-b.txt", localFilePath: remoteTmp.path, ifMatch: nil)

            try workerA.sync(assumeLocalClean: true) { _ in }
            XCTAssertEqual(
                try Data(contentsOf: folderA.appendingPathComponent("docs/from-b.txt")),
                Data("hello from B".utf8)
            )
        }
    }

    func testRecursiveFolderWatcherDetectsNestedExternalEditsAndIgnoresDSStore() throws {
        try withTemporaryDirectory { root in
            let nested = root.appendingPathComponent("a/b/c", isDirectory: true)
            try FileManager.default.createDirectory(at: nested, withIntermediateDirectories: true)

            let expectation = expectation(description: "nested file edit detected")
            let lock = NSLock()
            var fireCount = 0
            let watcher = FolderWatcher(folder: root) {
                lock.withLock {
                    fireCount += 1
                    if fireCount == 1 { expectation.fulfill() }
                }
            }
            XCTAssertNotNil(watcher)
            // Let FSEvents finish initial stream registration before emitting events.
            Thread.sleep(forTimeInterval: 0.25)

            func touchExternal(_ url: URL) throws {
                let proc = Process()
                proc.executableURL = URL(fileURLWithPath: "/usr/bin/touch")
                proc.arguments = [url.path]
                try proc.run()
                proc.waitUntilExit()
                XCTAssertEqual(proc.terminationStatus, 0)
            }

            // Touching .DS_Store in a nested directory must NOT wake sync.
            try touchExternal(nested.appendingPathComponent(".DS_Store"))
            Thread.sleep(forTimeInterval: 0.6)
            XCTAssertEqual(lock.withLock { fireCount }, 0)

            // Touching a real nested file from another process must wake sync promptly.
            try touchExternal(nested.appendingPathComponent("note.md"))
            wait(for: [expectation], timeout: 3.0)
            XCTAssertGreaterThanOrEqual(lock.withLock { fireCount }, 1)
            withExtendedLifetime(watcher) {}
        }
    }
}

private final class CancelAfterFirstChunk: TransferObserver {
    func progress(bytes: UInt64, total: UInt64) -> Bool { bytes == 0 }
}
