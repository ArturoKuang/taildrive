"""Start from a behavior. Keep the source, focused checks and invariants together."""
from td_plan import EXTENSIONS, ITEM, SYNC, UI, WEB_BUILD, WEB_SETUP, android, cargo, swift

CORE = "crates/taildrive-core/src/"
SERVER = "crates/taildrive-server/src/"
FFI = "crates/taildrive-ffi/src/"
KIT = "clients/macos/Sources/TailDriveSyncKit/"
APP = "clients/android/app/src/main/java/com/taildrive/android/"
JVM = APP.replace("/main/", "/test/")
WEB = "web/src/"


def live(pattern):
    return cargo("-p", "taildrive-server", "--test", "live_tcp", pattern)


def topic(rule, files, *checks):
    return {"invariant": rule, "sources": files, "checks": checks}


TOPICS = {
    "paths": topic("Normalize NFC and reject traversal before storage.",
                   {CORE+"path.rs": "parse_path", CORE+"kani_proofs.rs": "proof_parent_path"},
                   cargo("-p", "taildrive-core", "--lib", "path::")),
    "tree": topic("Reuse a remote snapshot only at its matching change sequence.",
                  {SERVER+"tree.rs": "handle_list_tree", CORE+"client.rs": "list_tree",
                   KIT+"SyncWorker.swift": "fetchRemoteTreeSnapshot"},
                  live("health_change_seq"), *swift("testIdleSyncShortCircuits")),
    "quota": topic("Reserve before staging and recheck quota and the disk floor at commit.",
                   {SERVER+"drive.rs": "commit_file", SERVER+"db.rs": "used_bytes",
                    SERVER+"storage/mod.rs": "Spool"}, live("quota")),
    "online-only": topic("Protect online-only descendants from legacy deletes. Preserve placeholder xattrs.",
                         {SERVER+"api.rs": "delete_file", SERVER+"sync_mode.rs": "SyncMode",
                          KIT+"Placeholder.swift": "com.taildrive.placeholder", WEB+"lib/api.ts": "sync-mode-v1"},
                         live("sync_mode"), *swift("testOnlineOnly")),
    "offline-sync": topic("Preserve conflicting edits and retained descendants. Delete children first.",
                          {FFI+"sync.rs": "plan_folder_sync", KIT+"SyncWorker.swift": "planFolderSync",
                           APP+"ThreeWaySyncPlanner.kt": "ThreeWaySyncPlanner",
                           APP+"OfflineSyncEngine.kt": "runFolderSyncPass", SYNC: "expected"},
                          cargo("-p", "taildrive-ffi", "--test", "folder_sync"),
                          android("FolderSyncContractTest", "OfflineMirrorAndSyncTest"),
                          *swift("FolderSyncContractTests", "testDeleteVsConcurrent")),
    "vault": topic("Resume interrupted pins without overwriting local edits.",
                   {APP+"OfflineFolderPin.kt": "OfflineFolderPin", APP+"OfflineMediaStore.kt": "OfflineStore",
                    APP+"BackgroundSync.kt": "OfflineFolderPin", JVM+"OfflineMirrorAndSyncTest.kt": "interruptedVault"},
                   android("OfflineMirrorAndSyncTest", "BackgroundSyncTest")),
    "completion": topic("Keep the multipart completion read timeout at least 600 seconds.",
                        {CORE+"client.rs": "COMPLETE_UPLOAD_MIN_READ_TIMEOUT"},
                        cargo("-p", "taildrive-core", "--lib", "complete_upload_uses_extended_read_timeout")),
    "transfers": topic("Keep upload and download permits independent.",
                       {FFI+"transfer.rs": "upload", FFI+"download.rs": "download",
                        WEB+"hooks/useUploadQueue.ts": "useUploadQueue",
                        WEB+"hooks/useDownloadQueue.ts": "useDownloadQueue"},
                       cargo("-p", "taildrive-ffi", "--test", "parallel_transfers"), android("TransferQueueTest")),
    "reader": topic("Keep Reader records isolated. Disk floor gates blobs only.",
                    {SERVER+"reader/wire.rs": "decide", SERVER+"reader/store.rs": "apply_record",
                     SERVER+"reader/blobs.rs": "Blobs", "docs/reader-sync/SYNC_SPEC.md": "disk_full"},
                    cargo("-p", "taildrive-server", "--test", "formal_reader_sync")),
    "web": topic("Use backend-free fixtures for every state and theme.",
                 {WEB+"App.tsx": "__SET_UI_STATE__", WEB+"components/Workspace.tsx": "Workspace",
                  WEB+"components/FileTable.tsx": "FileTable", WEB+"lib/uiFixture.ts": "getFixtureSnapshot",
                  ITEM: "online_only"}, WEB_SETUP, WEB_BUILD, *UI),
    "finder": topic("Extensions stay sandboxed, with no networking or linkage to the sync engine.",
                    {KIT+"Placeholder.swift": "com.taildrive.placeholder",
                     "clients/macos/ThumbnailExtension/ThumbnailProvider.swift": "ThumbnailProvider"},
                    EXTENSIONS, *swift("testThumbnail", "testLegacyBodyJsonPlaceholder")),
    "api": topic("Specify defaults for absent fields. Regenerate bindings only with generate-bindings.sh.",
                 {CORE+"models.rs": "FileItem", SERVER+"api.rs": "list_files", FFI+"models.rs": "FileItem",
                  WEB+"types/api.ts": "FileItem", WEB+"lib/api.ts": "FileItem", WEB+"lib/uiFixture.ts": "FileItem",
                  KIT+"SyncWorker.swift": "FileItem", APP+"NativeTailDriveRepository.kt": "FileItem",
                  JVM+"HttpTailDriveRepository.kt": "DriveItem", ITEM: "online_only"},
                 cargo("-p", "taildrive-core", "--test", "web_contract"), android("DriveContractTest")),
}


def owner(path):
    if path.startswith("web/"):
        return "web"
    if path.startswith("clients/android/"):
        return "android"
    if path.startswith("clients/macos/"):
        return "macos"
    return "contract"


# Representative tasks from the history, always tested on the current checkout.
TRIALS = {
    "d54cc2a": "vault",
    "f682c94": "transfers",
    "9794258": "tree",
    "98e838a": "finder",
    "6680186": "online-only",
    "1951a8b": "completion",
}
