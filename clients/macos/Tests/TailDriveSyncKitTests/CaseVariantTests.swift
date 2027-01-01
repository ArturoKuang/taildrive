import Foundation
@testable import TailDriveSyncKit
import XCTest

extension TailDriveSyncKitTests {
    func testOpeningCaseVariantKeepsBothCloudFiles() throws {
        try withRig { rig in
            try rig.seed("cam/A.txt", "upper", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let stubURL = rig.stub("cam/A.txt")
            let stub = try XCTUnwrap(PlaceholderStub.read(from: stubURL))
            let other = rig.folder.appendingPathComponent("cam/a.txt")
            try Data("lower".utf8).write(to: other)
            try worker.sync { _ in }
            let both = ["cam/A.txt": "upper", "cam/a.txt": "lower"]
            XCTAssertEqual(try rig.remoteTexts(), both)
            XCTAssertEqual(worker.localRevealURL(for: stub.path), stubURL)

            if try rig.folder.resourceValues(forKeys: [.volumeSupportsCaseSensitiveNamesKey])
                .volumeSupportsCaseSensitiveNames == false {
                XCTAssertThrowsError(try worker.hydrate(path: stub.path) { _ in }) { error in
                    XCTAssertTrue(error.localizedDescription.localizedCaseInsensitiveContains("rename"))
                }
                XCTAssertEqual(PlaceholderStub.read(from: stubURL), stub)
                XCTAssertEqual(try String(contentsOf: other, encoding: .utf8), "lower")
            } else {
                // A case-sensitive volume can store both placeholders.
                let opened = try worker.hydrate(path: stub.path) { _ in }
                XCTAssertEqual(try String(contentsOf: opened, encoding: .utf8), "upper")
            }
            try worker.sync { _ in }
            XCTAssertEqual(try rig.remoteTexts(), both)
        }
    }

    func testCaseVariantPlaceholderRenameIsNotStale() throws {
        try withRig { rig in
            try rig.seed("cam/A.txt", "upper", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let renamed = rig.stub("cam/a.txt")
            try FileManager.default.moveItem(at: rig.stub("cam/A.txt"), to: renamed)
            try Data("new".utf8).write(to: rig.folder.appendingPathComponent("cam/A.txt"))
            if FileManager.default.fileExists(atPath: rig.stub("cam/A.txt").path) {
                XCTAssertThrowsError(try worker.hydrate(path: "cam/A.txt") { _ in })
            }
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["cam/a.txt": "upper", "cam/A.txt": "new"])
            XCTAssertNotNil(PlaceholderStub.read(from: renamed, expectedPath: "cam/a.txt"))
        }
    }

    func testCaseVariantAppearingDuringDownloadSurvives() throws {
        try withRig { rig in
            try rig.seed("cam/A.txt", "upper", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let other = rig.folder.appendingPathComponent("cam/a.txt")
            let result = Result {
                try worker.hydrate(path: "cam/A.txt") { update in
                    if case .transfer = update, !FileManager.default.fileExists(atPath: other.path) {
                        self.race { try Data("lower".utf8).write(to: other) }
                    }
                }
            }
            XCTAssertEqual(try String(contentsOf: other, encoding: .utf8), "lower")
            if try rig.folder.resourceValues(forKeys: [.volumeSupportsCaseSensitiveNamesKey])
                .volumeSupportsCaseSensitiveNames == false {
                XCTAssertThrowsError(try result.get())
                XCTAssertNotNil(PlaceholderStub.read(from: rig.stub("cam/A.txt")))
            } else {
                XCTAssertEqual(try String(contentsOf: result.get(), encoding: .utf8), "upper")
            }
        }
    }

    func testCaseVariantParentBlocksOpenAndDownloadUntilRenameSyncs() throws {
        try withRig { rig in
            try rig.seed("cam/A.txt", "upper", onlineOnly: "cam")
            let worker = try rig.worker()
            try worker.sync { _ in }
            let files = FileManager.default
            let original = rig.folder.appendingPathComponent("cam")
            try files.moveItem(at: original, to: rig.folder.appendingPathComponent("Cam"))
            if files.fileExists(atPath: original.path) {
                XCTAssertThrowsError(try worker.hydrate(path: "cam/A.txt") { _ in })
                XCTAssertNotNil(PlaceholderStub.read(from: rig.stub("Cam/A.txt")))
                XCTAssertFalse(files.fileExists(atPath: rig.folder.appendingPathComponent("Cam/A.txt").path))
            }
            try cycles(worker, 3)
            XCTAssertEqual(try rig.remoteTexts(), ["Cam/A.txt": "upper"])
            let opened = try worker.hydrate(path: "Cam/A.txt") { _ in }
            XCTAssertEqual(try String(contentsOf: opened, encoding: .utf8), "upper")
        }
    }

    func testCaseVariantRenameAfterScanProtectsSameContentFromReplacementAndDeletion() throws {
        try withTemporaryDirectory { root in
            let path = "Note.txt"
            let original = root.appendingPathComponent(path)
            let renamed = root.appendingPathComponent("note.txt")
            try Data("original".utf8).write(to: original)
            var mirror = LocalMirror(root: root)
            let entry = try XCTUnwrap(mirror.scan()[path])
            try FileManager.default.moveItem(at: original, to: renamed)
            let staged = root.appendingPathComponent("staged")
            try Data("new".utf8).write(to: staged)
            XCTAssertThrowsError(try mirror.validate(original, expected: entry, path: path))
            XCTAssertThrowsError(try mirror.install(staged, expected: entry, path: path))
            if FileManager.default.fileExists(atPath: original.path) {
                XCTAssertThrowsError(try mirror.delete(original, expected: entry, path: path))
            }
            XCTAssertEqual(try String(contentsOf: renamed, encoding: .utf8), "original")
            XCTAssertNoThrow(try mirror.validateAbsent(path))
        }
    }

    func testAlreadyDownloadedFileOpensWithEquivalentUnicodeSpelling() throws {
        try withRig { rig in
            let worker = try rig.worker()
            let file = rig.folder.appendingPathComponent("cafe\u{301}.txt")
            try Data("local".utf8).write(to: file)
            try worker.sync { _ in }
            let opened = try worker.hydrate(path: "café.txt") { _ in }
            XCTAssertEqual(try String(contentsOf: opened, encoding: .utf8), "local")
            XCTAssertEqual(try rig.remoteTexts(), ["café.txt": "local"])
        }
    }
}
