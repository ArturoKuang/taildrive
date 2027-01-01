import Foundation
import TailDriveFFI
@testable import TailDriveSyncKit
import XCTest

/// An item the scan cannot identify holds back only the deletions it could explain.
extension TailDriveSyncKitTests {
    private enum Problem: CaseIterable {
        case unreadable, unsyncableName, notSearchable, nested

        /// Creates the problem folder, with one file and one folder inside.
        func create(in root: URL) throws -> URL {
            let files = FileManager.default
            let name: String
            switch self {
            case .unreadable: name = "locked"
            case .unsyncableName: name = "bad\\dir"
            case .notSearchable: name = "listed"
            case .nested: name = "bad\\outer"
            }
            let folder = root.appendingPathComponent(name)
            try files.createDirectory(at: folder.appendingPathComponent("sub"), withIntermediateDirectories: true)
            try Data("inside".utf8).write(to: folder.appendingPathComponent("inside.txt"))
            try set(folder, open: false)
            return folder
        }

        func set(_ folder: URL, open: Bool) throws {
            let mode: Int
            switch self {
            case .unreadable: mode = 0o000
            case .notSearchable: mode = 0o600
            case .unsyncableName: return
            case .nested:
                try FileManager.default.setAttributes(
                    [.posixPermissions: open ? 0o755 : 0], ofItemAtPath: folder.appendingPathComponent("sub").path
                )
                return
            }
            try FileManager.default.setAttributes([.posixPermissions: open ? 0o755 : mode], ofItemAtPath: folder.path)
        }
    }

    func testAKnownUnchangedFolderDoesNotStopUnrelatedDeletes() throws {
        for problem in Problem.allCases {
            for relaunch in [false, true] {
                try withRig { rig in
                    try rig.seed("docs/a.txt", "text a")
                    try rig.seed("b.txt", "text b")
                    var worker = try rig.worker()
                    try worker.sync { _ in }
                    let folder = try problem.create(in: rig.folder)
                    defer { try? problem.set(folder, open: true) }
                    try cycles(worker)
                    let before = try rig.remoteTexts()
                    XCTAssertEqual(before["docs/a.txt"], "text a")

                    try FileManager.default.removeItem(at: rig.folder.appendingPathComponent("docs/a.txt"))
                    if relaunch { worker = try rig.worker() }
                    try cycles(worker)
                    XCTAssertEqual(try rig.remoteTexts(), ["b.txt": "text b"], "\(problem) relaunch: \(relaunch)")
                }
            }
        }
    }

    func testAPlaceholderMovedDeepIntoAKnownFolderKeepsItsCloudFile() throws {
        for problem in Problem.allCases {
            try withRig { rig in
                try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
                try rig.seed("b.txt", "text b")
                let worker = try rig.worker()
                try worker.sync { _ in }
                let folder = try problem.create(in: rig.folder)
                defer { try? problem.set(folder, open: true) }
                try cycles(worker)

                try problem.set(folder, open: true)
                try FileManager.default.moveItem(
                    at: rig.stub("cam/a.txt"), to: folder.appendingPathComponent("sub/a.txt.taildrive")
                )
                try problem.set(folder, open: false)
                try cycles(worker, 3)
                XCTAssertEqual(try rig.remoteTexts()["cam/a.txt"], "photo a", "\(problem)")
                try cycles(try rig.worker(), 3)
                XCTAssertEqual(try rig.remoteTexts()["cam/a.txt"], "photo a", "\(problem) after a relaunch")
            }
        }
    }

    /// Items can enter a folder that cannot be listed but can be searched, and only its own
    /// direct changes would show.
    func testAFolderThatHidesItsSubfoldersStillHoldsDeletes() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let folder = rig.folder.appendingPathComponent("drop")
            try FileManager.default.createDirectory(
                at: folder.appendingPathComponent("sub"), withIntermediateDirectories: true
            )
            try chmod(0o300, folder)
            defer { try? chmod(0o755, folder) }
            try cycles(worker)
            try FileManager.default.moveItem(
                at: rig.stub("cam/a.txt"), to: folder.appendingPathComponent("sub/a.txt.taildrive")
            )
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a"])
        }
    }

    func testAPlaceholderMovedIntoAProblemFolderDuringTheScanKeepsItsCloudFile() throws {
        try withRig { rig in
            try rig.seed("cam/one/a.txt", "photo one", onlineOnly: "cam")
            try rig.seed("cam/two/a.txt", "photo two")
            let worker = try rig.worker()
            try worker.sync { _ in }
            for name in ["one", "two"] {
                let bad = rig.folder.appendingPathComponent("cam/\(name)/bad\\dir")
                try FileManager.default.createDirectory(at: bad, withIntermediateDirectories: false)
            }
            try cycles(worker)
            // The scan has seen the placeholder and inspects the folder it moves to afterwards.
            var source: String?
            worker.mirror.onListed = { path in
                guard source == nil, path == "cam/one" || path == "cam/two" else { return }
                source = path
            }
            try worker.sync { _ in }
            let from = try XCTUnwrap(source)
            let to = from == "cam/one" ? "cam/two" : "cam/one"
            var moved = false
            worker.mirror.onListed = { path in
                guard path == to, !moved else { return }
                moved = true
                try? FileManager.default.moveItem(
                    at: rig.stub("\(from)/a.txt"), to: rig.stub("\(to)/bad\\dir/a.txt")
                )
            }
            try worker.sync { _ in }
            XCTAssertTrue(moved)
            worker.mirror.onListed = nil
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/one/a.txt": "photo one", "cam/two/a.txt": "photo two"])
        }
    }

    func testFixingTheCauseReleasesItsDeletesWhileAnotherKnownProblemStays() throws {
        try withRig { rig in
            try rig.seed("a.txt", "text a")
            try rig.seed("b.txt", "text b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let folder = try Problem.unreadable.create(in: rig.folder)
            defer { try? chmod(0o755, folder) }
            try cycles(worker)
            let bad = rig.folder.appendingPathComponent("x\\y.txt")
            try Data("bad".utf8).write(to: bad)
            try FileManager.default.removeItem(at: rig.folder.appendingPathComponent("a.txt"))
            try cycles(worker)
            XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "text a", "b.txt": "text b"])

            try FileManager.default.removeItem(at: bad)
            try cycles(worker)
            XCTAssertEqual(try rig.remoteTexts(), ["b.txt": "text b"])
        }
    }

    func testIgnoredLinksAndVolumeFoldersDoNotCauseFullChecksWhileIdle() throws {
        try withRig { rig in
            try rig.seed("a.txt", "text a")
            let files = FileManager.default
            let worker = try rig.worker()
            try worker.sync { _ in }
            for setup in ["link", ".Trashes"] {
                let url = rig.folder.appendingPathComponent(setup)
                if setup == "link" {
                    try files.createSymbolicLink(at: url, withDestinationURL: rig.root)
                } else {
                    try files.createDirectory(at: url, withIntermediateDirectories: false)
                }
                try cycles(worker)
                // A change from elsewhere makes the worker fetch the tree once more.
                try rig.seed("\(setup) seen.txt", "x")
                try cycles(worker)
                var checked = false
                try worker.sync(assumeLocalClean: true) { if case .folders = $0 { checked = true } }
                XCTAssertFalse(checked, setup)
                try files.removeItem(at: url)
            }
        }
    }

    // MARK: What the user sees

    /// Runs cycles whose updates also reach a model, as in the app.
    func withModel(
        _ rig: Rig, _ worker: SyncWorker, _ body: (SyncModel, _ sync: () throws -> Void) throws -> Void
    ) throws {
        try MainActor.assumeIsolated {
            let model = SyncModel()
            model.install(worker, configuration: DriveConfiguration(server: rig.server, folder: rig.folder))
            defer { model.prepareForShutdown() }
            try body(model) {
                let lock = NSLock()
                var updates: [SyncUpdate] = []
                try worker.sync { update in lock.withLock { updates.append(update) } }
                MainActor.assumeIsolated { updates.forEach { model.receive($0, from: worker) } }
            }
        }
    }

    func testTheReasonForHeldDeletesFollowsTheirState() throws {
        for isFolder in [false, true] {
            try withRig { rig in
                try rig.seed("a.txt", "text a")
                try rig.seed("b.txt", "text b")
                let worker = try rig.worker()
                try withModel(rig, worker) { model, sync in
                    let bad = rig.folder.appendingPathComponent("bad\\item")
                    func change() throws {
                        if isFolder {
                            try FileManager.default.createDirectory(
                                at: bad.appendingPathComponent(UUID().uuidString), withIntermediateDirectories: true
                            )
                        } else {
                            try Data(UUID().uuidString.utf8).write(to: bad)
                        }
                    }
                    func message() -> String? {
                        MainActor.assumeIsolated {
                            guard case .failed(let text)? = model.transfers.first?.state else { return nil }
                            return text
                        }
                    }
                    try sync()
                    try change()
                    try sync()
                    XCTAssertEqual(message()?.contains("stay in the cloud"), false)

                    try change()
                    let file = rig.folder.appendingPathComponent("a.txt")
                    try FileManager.default.removeItem(at: file)
                    try sync()
                    XCTAssertEqual(message()?.contains("stay in the cloud"), true, "folder: \(isFolder)")

                    try Data("text a".utf8).write(to: file)
                    try sync()
                    XCTAssertEqual(message()?.contains("stay in the cloud"), false, "folder: \(isFolder)")

                    try FileManager.default.removeItem(at: bad)
                    try sync()
                    XCTAssertNil(message())
                }
            }
        }
    }
}
