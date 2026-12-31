import Foundation
import TailDriveFFI
@testable import TailDriveSyncKit
import XCTest

/// A remote delete needs evidence that the user removed the item. In every test here the item is
/// missing from its path for another reason, so its cloud copy must survive.
extension TailDriveSyncKitTests {
    private func cycles(_ worker: SyncWorker, _ count: Int = 2) throws {
        for _ in 0..<count { try worker.sync { _ in } }
    }

    private func chmod(_ mode: Int, _ url: URL) throws {
        try FileManager.default.setAttributes([.posixPermissions: mode], ofItemAtPath: url.path)
    }

    // MARK: Items the scan cannot identify

    func testPlaceholderRenamedToAnUnsyncableNameKeepsItsCloudFile() throws {
        for name in ["b\\c.txt", "b\u{7}.txt"] {
            try withRig { rig in
                try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
                let worker = try rig.worker()
                try worker.sync { _ in }
                try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/\(name)"))
                try cycles(worker, 3)
                XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a"])
                try cycles(try rig.worker())
                XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a"], "after a relaunch")

                try FileManager.default.moveItem(at: rig.stub("cam/\(name)"), to: rig.stub("cam/good.txt"))
                try cycles(worker)
                XCTAssertEqual(try rig.remoteTexts(), ["cam/good.txt": "photo a"])
            }
        }
    }

    func testOnlineOnlyFolderRenamedToAnUnsyncableNameKeepsItsCloudFiles() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            try rig.seed("cam/sub/b.txt", "photo b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.moveItem(
                at: rig.folder.appendingPathComponent("cam"), to: rig.folder.appendingPathComponent("c\\m")
            )
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a", "cam/sub/b.txt": "photo b"])
        }
    }

    func testOnlineOnlyFolderRenamedAndUnreadableKeepsItsCloudFiles() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let trip = rig.folder.appendingPathComponent("trip")
            try FileManager.default.moveItem(at: rig.folder.appendingPathComponent("cam"), to: trip)
            try chmod(0o000, trip)
            defer { try? chmod(0o755, trip) }
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a"])

            try chmod(0o755, trip)
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["trip/a.txt": "photo a"])
        }
    }

    func testPlaceholderRenamedOntoAnUnreadableFileKeepsItsCloudFile() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let blocked = rig.folder.appendingPathComponent("cam/b.txt")
            try Data("private".utf8).write(to: blocked)
            try chmod(0o000, blocked)
            try worker.sync { _ in }
            try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a"])
        }
    }

    func testUnreadableLegacyPlaceholderKeepsItsCloudFile() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let url = rig.stub("cam/a.txt")
            let body = try JSONEncoder().encode(XCTUnwrap(PlaceholderStub.read(from: url)))
            try FileManager.default.removeItem(at: url)
            try body.write(to: url)
            try chmod(0o000, url)
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a"])
        }
    }

    func testPlaceholdersThatCannotBeInspectedKeepTheirCloudFiles() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            // The folder can be listed, but nothing in it can be looked up.
            let cam = rig.folder.appendingPathComponent("cam")
            try chmod(0o600, cam)
            defer { try? chmod(0o755, cam) }
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a"])
        }
    }

    func testPlaceholderWithoutItsExtensionNeverReplacesCloudContent() throws {
        for name in ["a.txt", "b.txt"] {
            try withRig { rig in
                try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
                let worker = try rig.worker()
                try worker.sync { _ in }
                try FileManager.default.moveItem(
                    at: rig.stub("cam/a.txt"), to: rig.folder.appendingPathComponent("cam/\(name)")
                )
                try cycles(worker, 3)
                XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a"])
            }
        }
    }

    func testRenamedPlaceholderWithoutMetadataKeepsItsCloudFile() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            XCTAssertEqual(removexattr(rig.stub("cam/a.txt").path, PlaceholderStub.xattrName, 0), 0)
            try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b.txt"))
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a"])
        }
    }

    func testFolderReplacedByASymbolicLinkKeepsItsCloudFiles() throws {
        try withRig { rig in
            try rig.seed("docs/a.txt", "text a")
            try rig.seed("other.txt", "other")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let docs = rig.folder.appendingPathComponent("docs")
            let outside = rig.root.appendingPathComponent("outside")
            try FileManager.default.moveItem(at: docs, to: outside)
            try FileManager.default.createSymbolicLink(at: docs, withDestinationURL: outside)
            var blocked: Set<String> = []
            try worker.sync { if case .blocked(let path, _, _) = $0 { blocked.insert(path) } }
            try cycles(worker)
            XCTAssertEqual(try rig.remoteTexts(), ["docs/a.txt": "text a", "other.txt": "other"])
            XCTAssertEqual(blocked, ["docs"])
        }
    }

    /// The other half of the rule: an old, unchanged problem item must not stop later deletes.
    func testAKnownUnsyncableFileDoesNotStopLaterDeletes() throws {
        try withRig { rig in
            try rig.seed("a.txt", "text a")
            try rig.seed("b.txt", "text b")
            let worker = try rig.worker()
            try Data("bad".utf8).write(to: rig.folder.appendingPathComponent("x\\y.txt"))
            try cycles(worker)
            try FileManager.default.removeItem(at: rig.folder.appendingPathComponent("a.txt"))
            try cycles(worker)
            XCTAssertEqual(try rig.remoteTexts(), ["b.txt": "text b"])
        }
    }

    func testHeldDeletesFinishOnceTheProblemItemIsGone() throws {
        try withRig { rig in
            try rig.seed("a.txt", "text a")
            try rig.seed("b.txt", "text b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let bad = rig.folder.appendingPathComponent("x\\y.txt")
            try FileManager.default.removeItem(at: rig.folder.appendingPathComponent("a.txt"))
            try Data("bad".utf8).write(to: bad)
            var message = ""
            try worker.sync { if case .blocked(_, let error, _) = $0 { message = error.localizedDescription } }
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "text a", "b.txt": "text b"])
            XCTAssertTrue(message.contains("stay in the cloud"), message)

            try FileManager.default.removeItem(at: bad)
            try worker.sync { _ in }
            XCTAssertEqual(try rig.remoteTexts(), ["b.txt": "text b"])
        }
    }

    func testNewFileAtTheOldPathOfAnUnidentifiedPlaceholderWaits() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b\\c.txt"))
            try Data("new a".utf8).write(to: rig.folder.appendingPathComponent("cam/a.txt"))
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a"])

            try FileManager.default.moveItem(at: rig.stub("cam/b\\c.txt"), to: rig.stub("cam/good.txt"))
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "new a", "cam/good.txt": "photo a"])
        }
    }

    func testPlaceholderMovedToTheOldPathOfAnUnidentifiedOneWaits() throws {
        try withRig { rig in
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            try rig.seed("cam/z.txt", "photo z")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try FileManager.default.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/b\\c.txt"))
            try FileManager.default.moveItem(at: rig.stub("cam/z.txt"), to: rig.stub("cam/a.txt"))
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo a", "cam/z.txt": "photo z"])

            try FileManager.default.moveItem(at: rig.stub("cam/b\\c.txt"), to: rig.stub("cam/good.txt"))
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "photo z", "cam/good.txt": "photo a"])
        }
    }

    func testVolumeFoldersOfMacOSAreNotSyncProblems() throws {
        try withRig { rig in
            try rig.seed("a.txt", "text a")
            try rig.seed("b.txt", "text b")
            let worker = try rig.worker()
            let trashes = rig.folder.appendingPathComponent(".Trashes")
            try FileManager.default.createDirectory(at: trashes, withIntermediateDirectories: false)
            try chmod(0o000, trashes)
            defer { try? chmod(0o755, trashes) }
            var blocked = 0
            try worker.sync { if case .blocked = $0 { blocked += 1 } }
            try FileManager.default.removeItem(at: rig.folder.appendingPathComponent("a.txt"))
            try cycles(worker)
            XCTAssertEqual(blocked, 0)
            XCTAssertEqual(try rig.remoteTexts(), ["b.txt": "text b"])

            // They do not make an empty volume look used.
            try FileManager.default.removeItem(at: rig.folder.appendingPathComponent("b.txt"))
            try cycles(worker)
            XCTAssertEqual(try rig.remoteTexts(), ["b.txt": "text b"])
        }
    }

    // MARK: A sync folder that is not the one the baseline describes

    func testReplacedSyncFolderRestoresFromTheCloud() throws {
        for relaunch in [false, true] {
            try withRig { rig in
                try rig.seed("docs/a.txt", "text a")
                try rig.seed("b.txt", "text b")
                var worker = try rig.worker()
                try worker.sync { _ in }
                try FileManager.default.moveItem(at: rig.folder, to: rig.root.appendingPathComponent("old"))
                if !relaunch { XCTAssertThrowsError(try worker.sync { _ in }) }
                try FileManager.default.createDirectory(at: rig.folder, withIntermediateDirectories: false)
                try Data("new".utf8).write(to: rig.folder.appendingPathComponent("new.txt"))
                // An old copy of a synced file must not replace the cloud version either.
                try Data("stale".utf8).write(to: rig.folder.appendingPathComponent("b.txt"))
                if relaunch { worker = try rig.worker() }
                try cycles(worker, 3)

                var texts = try rig.remoteTexts()
                XCTAssertEqual(texts.removeValue(forKey: "docs/a.txt"), "text a")
                XCTAssertEqual(texts.removeValue(forKey: "b.txt"), "text b")
                XCTAssertEqual(texts.removeValue(forKey: "new.txt"), "new")
                XCTAssertEqual(Array(texts.values), ["stale"], "kept as a conflict copy")
                XCTAssertTrue(FileManager.default.fileExists(atPath: rig.folder.appendingPathComponent("docs/a.txt").path))
            }
        }
    }

    func testEmptySyncFolderRestoresFromTheCloud() throws {
        for relaunch in [false, true] {
            try withRig { rig in
                try rig.seed("docs/a.txt", "text a")
                try rig.seed("b.txt", "text b")
                var worker = try rig.worker()
                try worker.sync { _ in }
                for name in ["docs", "b.txt"] {
                    try FileManager.default.removeItem(at: rig.folder.appendingPathComponent(name))
                }
                try Data().write(to: rig.folder.appendingPathComponent(".DS_Store"))
                if relaunch { worker = try rig.worker() }
                try cycles(worker)
                XCTAssertEqual(try rig.remoteTexts(), ["docs/a.txt": "text a", "b.txt": "text b"])
                XCTAssertTrue(FileManager.default.fileExists(atPath: rig.folder.appendingPathComponent("docs/a.txt").path))
            }
        }
    }

    func testSyncFolderThatWasAwayRestoresWhatIsMissing() throws {
        try withRig { rig in
            try rig.seed("a.txt", "text a")
            try rig.seed("b.txt", "text b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let away = rig.root.appendingPathComponent("away")
            try FileManager.default.moveItem(at: rig.folder, to: away)
            XCTAssertThrowsError(try worker.sync { _ in })
            try FileManager.default.removeItem(at: away.appendingPathComponent("a.txt"))
            try Data("edited".utf8).write(to: away.appendingPathComponent("b.txt"))
            try FileManager.default.moveItem(at: away, to: rig.folder)
            try cycles(worker)
            XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "text a", "b.txt": "edited"])
        }
    }

    func testBaselineFromAnOlderVersionNeverDeletes() throws {
        try withRig { rig in
            try rig.seed("a.txt", "text a")
            try rig.seed("b.txt", "text b")
            try rig.worker().sync { _ in }
            let state = rig.root.appendingPathComponent("state")
            let file = try XCTUnwrap(FileManager.default.contentsOfDirectory(at: state, includingPropertiesForKeys: nil).first)
            var json = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
            json["folder"] = nil
            try JSONSerialization.data(withJSONObject: json).write(to: file)
            try FileManager.default.removeItem(at: rig.folder.appendingPathComponent("a.txt"))
            let worker = try rig.worker()
            try cycles(worker)
            XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "text a", "b.txt": "text b"])

            try FileManager.default.removeItem(at: rig.folder.appendingPathComponent("a.txt"))
            try cycles(worker)
            XCTAssertEqual(try rig.remoteTexts(), ["b.txt": "text b"], "normal deletes work afterwards")
        }
    }

    // MARK: Changes while the scan runs

    func testSyncFolderVanishingDuringTheScanNeverDeletesTheCloud() throws {
        try withRig { rig in
            try rig.seed("a.txt", "text a")
            try rig.seed("b.txt", "text b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let away = rig.root.appendingPathComponent("away")
            worker.mirror.onListed = { if $0.isEmpty { try? FileManager.default.moveItem(at: rig.folder, to: away) } }
            XCTAssertThrowsError(try worker.sync { _ in })
            XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "text a", "b.txt": "text b"])
        }
    }

    func testPlaceholderMovedDuringTheScanKeepsItsCloudContent() throws {
        try withRig { rig in
            try rig.seed("cam/one/a.txt", "photo a", onlineOnly: "cam")
            try rig.seed("cam/two/b.txt", "photo b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            // Move each file into the folder that was listed first, so the scan sees it nowhere.
            var first: String?
            worker.mirror.onListed = { path in
                guard path.hasPrefix("cam/") else { return }
                if first == nil { first = path }
            }
            try worker.sync { _ in }
            let target = try XCTUnwrap(first)
            let (from, to) = target == "cam/one" ? ("cam/two/b.txt", "cam/one/b.txt") : ("cam/one/a.txt", "cam/two/a.txt")
            worker.mirror.onListed = { path in
                if path == target { try? FileManager.default.moveItem(at: rig.stub(from), to: rig.stub(to)) }
            }
            try worker.sync { _ in }
            XCTAssertNotNil(try rig.remoteTexts()[from])
            worker.mirror.onListed = nil
            try cycles(worker, 3)
            let texts = try rig.remoteTexts()
            XCTAssertEqual(texts.values.sorted(), ["photo a", "photo b"])
            XCTAssertNotNil(texts[to])
        }
    }

    // MARK: Names that differ only by case

    func testFullFileNeverReplacesThePlaceholderOfAnotherCaseVariant() throws {
        try withRig { rig in
            try rig.seed("cam/A.txt", "upper", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try Data("lower".utf8).write(to: rig.folder.appendingPathComponent("cam/a.txt"))
            try cycles(worker, 4)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/A.txt": "upper", "cam/a.txt": "lower"])
        }
    }

    func testNamesTooLongForAPlaceholderStillSync() throws {
        try withRig { rig in
            let name = String(repeating: "n", count: 250)
            let worker = try rig.worker()
            try Data("long".utf8).write(to: rig.folder.appendingPathComponent(name))
            try Data("kept".utf8).write(to: rig.folder.appendingPathComponent("kept.txt"))
            try cycles(worker)
            XCTAssertEqual(try rig.remoteTexts(), [name: "long", "kept.txt": "kept"])
            try FileManager.default.removeItem(at: rig.folder.appendingPathComponent(name))
            try cycles(worker)
            XCTAssertEqual(try rig.remoteTexts(), ["kept.txt": "kept"])
        }
    }

    // MARK: Renamed online-only folders

    func testRenamedFolderBecomesOnlineOnlyAfterAFailedRequest() throws {
        for relaunch in [false, true] {
            try withRig { rig in
                try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
                var worker = try rig.worker()
                try worker.sync { _ in }
                try FileManager.default.moveItem(
                    at: rig.folder.appendingPathComponent("cam"), to: rig.folder.appendingPathComponent("trip")
                )
                let send = worker.changeSyncMode
                var failed = false
                worker.changeSyncMode = { path, mode in
                    guard failed else { failed = true; throw SyncError.message("offline") }
                    return try send(path, mode)
                }
                try worker.sync { _ in }
                XCTAssertTrue(failed)
                if relaunch { worker = try rig.worker() }
                try cycles(worker, 3)
                XCTAssertEqual(try rig.remoteTexts(), ["trip/a.txt": "photo a"])
                XCTAssertNotNil(PlaceholderStub.read(from: rig.stub("trip/a.txt"), expectedPath: "trip/a.txt"))
                let trip = try rig.client.listTree(cursor: nil, limit: 10).items.first { $0.path == "trip" }
                XCTAssertEqual(trip?.syncMode, .onlineOnly)
            }
        }
    }
}
