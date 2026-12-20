import Foundation
import TailDriveFFI
import XCTest

final class FolderSyncContractTests: XCTestCase {
    private struct Scenario: Decodable {
        let name: String
        let local, remote, baseline: [String: String?]
        let expected: [String]
    }

    private func nodes(_ tree: [String: String?]) -> [SyncEntry] {
        tree.map { path, digit in
            SyncEntry(path: path, kind: digit == nil ? .folder : .file,
                      sha256: digit.map { String(repeating: $0, count: 64) })
        }
    }

    private func label(_ action: SyncAction) -> String {
        switch action {
        case .upload(let path): return "Upload " + path
        case .download(let path): return "Download " + path
        case .createLocalFolder(let path): return "CreateLocalFolder " + path
        case .createRemoteFolder(let path): return "CreateRemoteFolder " + path
        case .deleteLocal(let path): return "DeleteLocal " + path
        case .deleteRemote(let path): return "DeleteRemote " + path
        case .conflict(let path): return "Conflict " + path
        }
    }

    func testSharedFolderSyncContract() throws {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../../..").standardizedFileURL
        let data = try Data(contentsOf: root.appendingPathComponent("fixtures/folder-sync.json"))
        let cases = try JSONDecoder().decode([Scenario].self, from: data)
        XCTAssertFalse(cases.isEmpty)
        for row in cases {
            let actions = try planFolderSync(localEntries: nodes(row.local), remoteEntries: nodes(row.remote),
                                             baselineEntries: nodes(row.baseline))
            XCTAssertEqual(actions.map(label), row.expected, row.name)
        }
    }
}
