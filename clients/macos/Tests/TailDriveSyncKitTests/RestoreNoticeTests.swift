import Foundation
@testable import TailDriveSyncKit
import XCTest

extension TailDriveSyncKitTests {
    func testRestoringTheSyncFolderTellsTheUserWhy() throws {
        for moment in ["running", "closed", "missing"] {
            try withRig { rig in
                try rig.seed("a.txt", "text a")
                try rig.seed("b.txt", "text b")
                var worker = try rig.worker()
                try withModel(rig, worker) { model, sync in
                    try sync()
                    try sync()
                    MainActor.assumeIsolated { XCTAssertNil(model.statusNotice, "a first download is no restore") }
                }
                for name in ["a.txt", "b.txt"] {
                    try FileManager.default.removeItem(at: rig.folder.appendingPathComponent(name))
                }
                if moment == "missing" { try FileManager.default.removeItem(at: rig.folder) }
                if moment != "running" { worker = try rig.worker() }
                try withModel(rig, worker) { model, sync in
                    try sync()
                    try MainActor.assumeIsolated {
                        let notice = try XCTUnwrap(model.statusNotice, moment)
                        XCTAssertTrue(notice.contains("from the cloud"), notice)
                        model.dismissNotice()
                    }
                    try sync()
                    MainActor.assumeIsolated { XCTAssertNil(model.statusNotice, "shown once") }
                }
                XCTAssertEqual(try rig.remoteTexts(), ["a.txt": "text a", "b.txt": "text b"])
                XCTAssertTrue(FileManager.default.fileExists(atPath: rig.folder.appendingPathComponent("a.txt").path))
            }
        }
    }
}
