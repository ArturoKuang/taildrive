import Foundation
@testable import TailDriveSyncKit
import XCTest

extension TailDriveSyncKitTests {
    private func mode(_ url: URL) throws -> Int {
        try XCTUnwrap(FileManager.default.attributesOfItem(atPath: url.path)[.posixPermissions] as? Int)
    }

    /// Runs `body` with a fixed umask and the permissions it gives new files. The caller's own umask
    /// may be 077, which would hide a file left at 0600.
    private func withUmasks(_ body: (Int) throws -> Void) throws {
        for (mask, expected) in [(0o022, 0o644), (0o027, 0o640)] as [(mode_t, Int)] {
            let previous = umask(mask)
            defer { umask(previous) }
            try body(expected)
        }
    }

    func testANewerCloudVersionKeepsTheFilePermissions() throws {
        try withRig { rig in
            for (name, permissions) in [("run.sh", 0o755), ("private.txt", 0o600), ("fixed.txt", 0o444)] {
                try rig.seed(name, "v1")
                let worker = try rig.worker()
                try worker.sync { _ in }
                let file = rig.folder.appendingPathComponent(name)
                try FileManager.default.setAttributes([.posixPermissions: permissions], ofItemAtPath: file.path)

                try rig.put(name, "v2", replacing: rig.etag(name))
                try worker.sync { _ in }
                XCTAssertEqual(try String(contentsOf: file, encoding: .utf8), "v2")
                XCTAssertEqual(try mode(file), permissions, name)
            }
        }
    }

    func testDownloadedFilesGetTheDefaultPermissions() throws {
        try withUmasks { expected in try withRig { rig in
            try rig.seed("new.txt", "new")
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            try rig.seed("cam/b.txt", "photo b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            XCTAssertEqual(try mode(rig.folder.appendingPathComponent("new.txt")), expected)
            XCTAssertEqual(try mode(worker.hydrate(path: "cam/a.txt") { _ in }), expected, "opened placeholder")
        } }
    }

    func testSwappedPlaceholdersGetTheDefaultPermissions() throws {
        try withUmasks { expected in try withRig { rig in
            let files = FileManager.default
            try rig.seed("cam/a.txt", "photo a", onlineOnly: "cam")
            try rig.seed("cam/b.txt", "photo b")
            let worker = try rig.worker()
            try worker.sync { _ in }
            try files.moveItem(at: rig.stub("cam/a.txt"), to: rig.stub("cam/tmp"))
            try files.moveItem(at: rig.stub("cam/b.txt"), to: rig.stub("cam/a.txt"))
            try files.moveItem(at: rig.stub("cam/tmp"), to: rig.stub("cam/b.txt"))
            // The content is on disk while it is uploaded to its new name.
            var modes: Set<Int> = []
            try worker.sync { update in
                guard case .transfer(let transfer) = update, transfer.direction == .upload,
                      let mode = try? self.mode(rig.folder.appendingPathComponent(transfer.path)) else { return }
                modes.insert(mode)
            }
            XCTAssertEqual(modes, [expected])
        } }
    }
}
