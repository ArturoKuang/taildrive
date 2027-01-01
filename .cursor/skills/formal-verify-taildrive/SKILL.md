---
name: formal-verify-taildrive
description: Run and maintain TailDrive's formal verification suite — TLA+/TLC models with negative canary kill proofs (ReaderSyncProtocol, TailDriveSync3Way, TailDriveQuotaStorage), Rust property/refinement harnesses, static analysis, and spec-to-code drift checks. Use whenever changing Reader sync rules/store/blobs, 3-way folder sync planning or macOS SyncWorker, or TailDrive server quota/reservations/resumable uploads/GC.
---

# Formal Verification Skill: `taildrive`

Synchronized to commit **`0f5b830`** (`0f5b830841e6d30dc56af2faffae6beca6276dba`).
Manifest source of truth: `formal/manifest.json` (pinned `tla2tools.jar` SHA-256 `18e0d9caa517a6553ef50c7105191b1bfcfe5cc630bdbceefc087093e0520ce3`).

---

## 1. Coverage Map (`sync_commit: 0f5b830`)

### TLA+ Protocol & Concurrency Models (Gate G1)

| Model | Spec & Configs | Covered Source Files | Covered Symbols | Canary (`BUG_MODE`) -> Expected Invariant |
| --- | --- | --- | --- | --- |
| `ReaderSyncProtocol` | `formal/tla/ReaderSyncProtocol.{tla,cfg,_Deep.cfg,_Canary.cfg}` | `docs/reader-sync/SYNC_SPEC.md`, `crates/taildrive-server/src/reader/wire.rs`, `crates/taildrive-server/src/reader/store.rs`, `crates/taildrive-server/src/reader/blobs.rs`, `crates/taildrive-server/src/capacity.rs` | `wire::{same, decide, position_rejection, decide_position}`, `store::{push, apply, apply_position, apply_record, write_head, write_new, open_conflict, append_side, pull, resolve, register_book}`, `blobs::Blobs::{put, finish, finish_received, recover}`, `capacity::reserve_book` | `skip_conflict_check` -> `NoSilentOverwrite` |
| `TailDriveSync3Way` | `formal/tla/TailDriveSync3Way.{tla,cfg,_Deep.cfg,_Canary.cfg,_CanaryDeleteRace.cfg,_CanaryCreateRace.cfg,_CanaryConflictOrder.cfg,_CanaryConflictFolder.cfg,_CanaryLostAnswer.cfg}` | `crates/taildrive-ffi/src/sync.rs`, Android `ThreeWaySyncPlanner.kt`, `OfflineSyncEngine.kt` and `UnconfirmedUploads.kt`, `clients/macos/Sources/TailDriveSyncKit/SyncWorker.swift`, `clients/macos/Sources/TailDriveSyncKit/LocalMirror.swift` | `plan_folder_sync`, `SyncEntry`, `SyncAction`, `ThreeWaySyncPlanner::plan`, `OfflineSyncEngine::{runFolderSyncPass, preserveLocalConflict}`, `SyncWorker::{sync, runFullDuplexTransferWave, executeUploadAction, runDeleteWave, saveConflictLocked}`, `Checkpoint`, `LocalMirror::{preserveConflict, delete, validate}` | `drop_keep_folder_guard` -> `NonEmptyFolderProtected`; `unconditional_delete_race`, `unconditional_create_race` -> `NoSilentEditLoss`; `conflict_move_before_baseline`, `conflict_move_keeps_children` -> `ConflictMoveIsNotADelete`; `forget_sent_upload` -> `NoResurrectionOfCleanDelete` |
| `TailDriveQuotaStorage` | `formal/tla/TailDriveQuotaStorage.{tla,cfg,_Deep.cfg,_Canary.cfg}` | `crates/taildrive-server/src/{drive.rs,drive/sessions.rs,drive/reads.rs,drive/rollback.rs,capacity.rs}`, `crates/taildrive-server/src/{db.rs,db/upload_quota.rs}`, `crates/taildrive-server/src/precondition.rs`, `crates/taildrive-server/src/storage/mod.rs` | `Drive::{put, reserve_file, reserve_part, init_upload, expire_idle, made_room, put_part, complete, commit_file, publish, abort, delete, open_file, open_pinned, collect_garbage}`, `Reserved::collect`, `BlobRollback`, `Precondition::check`, `db::{check_target, write_file, delete_tree, used_bytes, pending_bytes, release_quota_on_conflict, upload_reserved, record_part, remove_upload, finish_upload, enqueue_garbage, forget_garbage}`, `Spool::{open, stage}`, `Reads::defer_if_reading` | `skip_commit_quota_recheck` -> `QuotaNeverExceeded` |

### Interpreting the models

- Run `./td test offline-sync` to exercise the shared planner cases in Rust, Kotlin and Swift. A valid 64-digit hex digest identifies one content value regardless of letter case. The sync model compares content values and sequential planner actions. Swift executes independent transfers in waves after folder creation and before bottom-up deletes. The model does not exhaustively schedule worker threads, hydration or thumbnail activity.
- A placeholder counts as a file with the hash it stands for. `SyncWorker::relocateMovedPlaceholders` copies cloud content to the new path of a moved placeholder after folder creation and before bottom-up deletes. The copy is conditional like any upload, and a failed or refused copy marks the old path unavailable, which blocks its `DeleteRemote`. That delete names the version that was copied. Unidentified items are filtered from the plan, and `SyncWorker::holdUnprovenRemovals` holds back every `DeleteRemote`, and every upload over an online-only file, that they might explain. An item unchanged since an earlier scan explains nothing new. A moved placeholder whose new path holds other content becomes a conflict copy, with the baseline dropped first. `PlaceholderSafetyTests.swift`, `UnexplainedLossTests.swift`, `HeldDeletionTests.swift` and `RefusedWriteTests.swift` cover these steps because they are outside the modeled planner.
- The sync model lets another client edit, create, delete or replace a path between the snapshot and the conditional upload or delete. An upload can also be refused because another one to the same path is in progress. The client can stop during a sync, including between the two steps of a conflict move. Each of these uses one of the `MaxEdits`. Keep `MaxEdits = 2`: with 3, `NoSilentEditLoss` also reports a user who deletes the folder that holds a conflict copy, because the ghost set does not track deliberate deletes of copies.
- `StartSync` may forget baseline entries and postpone every `DeleteRemote` until a second pass agrees. Only Android postpones deletes, so both are optional steps. Forgetting uses one of the `MaxEdits`, except when the sync folder is empty, where both apps always forget everything. `RemoteDeleteEvidenceTest.kt` covers when Android forgets.
- Once per behavior, a sync may end during an upload without learning whether the server saved the file, after a cancel or a crash. Both apps remember what they sent (`UnconfirmedUploads.kt`, `Checkpoint.sentUploads`), and `StartSync` takes exactly that content on the server for its own upload. They forget it after 15 minutes, so remembering is optional too.
- The quota model serializes metadata and reservation mutations. The implementation uses the write side of an RwLock for mutations and permits concurrent read-side opens. Part assembly debits the same disk reservation as streaming writes. A completion conflict releases the quota claim and retains the verified parts. Every later attempt reserves its growth again. A selected response pins an immutable object until close or cancellation. Recovery drops staging files and moves outstanding publication intents into garbage. The model abstracts away buffers, stream caches and the order of independent garbage deletions. Local publication syncs the file and directory entries before metadata commit. Interrupted S3 multipart writes are outside the model. The server records their exact upload IDs before sending parts and skips locked records during recovery. See `tests/s3_restart.rs`.
- Every `init_upload` opens its own session, because nothing tells two devices apart. Sessions of one path share one quota claim, and the first to complete ends the others, so an older client without `If-Match` cannot silently replace a file it never saw. `init_upload` may also end an idle session at the same path, and `expire_idle` ends sessions after a day. The hourly timer uses this same check under the reservation lock and skips sessions in use. `abort` ends a session at any time, even while a part or completion is running, and that request rolls back when it commits. The quota model omits both time limits and treats all three as the same step, without the lock that the idle checks also need. A write that finds the disk too full ends expired sessions, collects their garbage and tries once more, which is a sequence of steps the model already allows.
- Reader live-payload validation precedes the SQLite transaction. Resolution identity includes the conflict ID. The replay and conflict harness tests cover these wire details. The model treats the request as one abstract identity. The core streaming hash now uses ring, with digest equivalence checked in the property harness.

### Rust Code-Level Formal Harnesses (Gate G2)

| Harness | Covered Source Files | Scope |
| --- | --- | --- |
| `crates/taildrive-core/tests/formal_properties.rs` | `crates/taildrive-core/src/path.rs`, `crates/taildrive-core/src/hash.rs` | Path canonicalization (NFC/NFD equivalence, traversal/control-char rejection, conflict-path round-trip bounds) and SHA-256 determinism. |
| `crates/taildrive-ffi/tests/formal_sync_3way.rs` | `crates/taildrive-ffi/src/sync.rs` | Stateful refinement & property tests of `plan_folder_sync` across randomized nested trees, deletes, kind conflicts, and convergence, plus another device winning the race against one planned upload or delete. |
| `crates/taildrive-server/tests/formal_reader_sync.rs` | `crates/taildrive-server/src/reader/{wire.rs,store.rs,blobs.rs}`, `crates/taildrive-server/src/capacity.rs` | Exhaustive §6 merge matrix, word-id fixture, idempotency, crash-before-commit rollback, register rules 1–3, and `disk_full` isolation against real SQLite `reader.db`. |
| `crates/taildrive-server/tests/formal_drive_quota.rs` | `crates/taildrive-server/src/{drive.rs,drive/sessions.rs,drive/reads.rs,drive/rollback.rs,capacity.rs,db.rs,db/upload_quota.rs,precondition.rs,storage/mod.rs}` | Concurrent `put`, resumable uploads, `delete`, `open_file`, `If-Match` / `If-None-Match` races, `BlobRollback`, disk-floor, and GC invariants against real `Drive` + SQLite `taildrive.db`. |

---

## 2. Exact Commands

### Full Unified Verification Harness (`G0 -> G1 -> G2 -> G3`)

`./scripts/formal-verify.sh` runs all four gates (G0 static analysis + code-quality ratchet + pinned `tla2tools.jar` SHA-256 check, G1 TLC standard/deep + mandatory canary kill proofs, G2 Rust code harnesses + `docs/reader-sync/tools/validate.py`, G3 anti-cheat & spec-to-code drift guard) and emits `.formal-reports/formal-report.{md,json}`:

```bash
# Standard verification (PR gate)
./scripts/formal-verify.sh

# Deep verification (nightly / pre-release gate)
./scripts/formal-verify.sh --mode deep

# Single TLA+ model + its mandatory canary only
./scripts/formal-verify.sh --model ReaderSyncProtocol --skip-code --skip-static
./scripts/formal-verify.sh --model TailDriveSync3Way --skip-code --skip-static
./scripts/formal-verify.sh --model TailDriveQuotaStorage --skip-code --skip-static

# Install local git hooks (pre-commit / pre-push drift & static guards)
./scripts/install-hooks.sh
```

### Direct TLC Invocation (Single Model or Canary Debugging)

```bash
JAVA=/opt/homebrew/opt/openjdk@21/bin/java
JAR="$HOME/ci/tools/tla2tools.jar"
META=$(mktemp -d /tmp/tlc-td-XXXXXX)

# Example: standard run (MUST exit 0, zero errors, deadlock checking enabled)
"$JAVA" -XX:+UseParallelGC -Xmx2g -cp "$JAR" tlc2.TLC \
  -noGenerateSpecTE -workers 2 -cleanup -metadir "$META" \
  -config formal/tla/ReaderSyncProtocol.cfg formal/tla/ReaderSyncProtocol.tla

# Example: canary run (MUST exit non-zero and report the expected violated invariant)
"$JAVA" -XX:+UseParallelGC -Xmx2g -cp "$JAR" tlc2.TLC \
  -noGenerateSpecTE -workers 2 -cleanup -metadir "$META" \
  -config formal/tla/ReaderSyncProtocol_Canary.cfg formal/tla/ReaderSyncProtocol.tla

rm -rf "$META"
```

### Drift & Anti-Cheat Guards

```bash
./scripts/check-formal-drift.sh            # Advisory drift check vs sync_commit
./scripts/check-formal-drift.sh --strict   # Exit 2 on drift
./scripts/verify-harness-guard.sh          # Manifest integrity & anti-cheat scan
```

---

## 3. Properties Verified & Harms Prevented

### `ReaderSyncProtocol`
- **`SeqStrictlyMonotonic` & `SeqNeverDecreases`**: Global `meta.seq` never regresses, `record_versions` seqs strictly increase with version, and every live record holds a unique `seq`. *Prevents:* offline devices skipping edits or looping pull feeds forever.
- **`IdempotentReplaySound`**: Replaying a committed `batchId`/`changeId` with an identical body returns the stored result without advancing `seq`; reusing an ID with a different body rejects `change_id_reused`; crash-before-commit rolls back atomically so retries apply cleanly once. *Prevents:* duplicate highlights/notes or phantom conflicts under mobile network retries.
- **`PositionNeverConflicts`**: `kind: position` enforces owner-only writes, rejects deletes (`bad_request`), ignores `baseVersion`, fast-forwards on new payloads, and never opens a conflict. *Prevents:* spurious conflict badges on reading progress or cross-device position overwrites.
- **`IdenticalContentNeverConflicts`**: Pushing content canonically equal to head or an open side is always a `noop`; every open conflict retains at least two canonically distinct sides. *Prevents:* redundant "2 versions" conflicts when two devices make identical edits or deletes.
- **`NoSilentOverwrite`**: Every concurrent divergent edit (`baseVersion < head.version`) stays visible as either `head` or a side in `conflict_sides` until explicitly fast-forwarded or resolved. *Prevents:* silent loss of offline annotations.
- **`BookRegisterDeterministic`**: `register_book` Rules 1 (`existing`), 2 (`attached` on matching `(format, docId)`), and 3 (`created`) execute atomically and never merge distinct formats. *Prevents:* split highlight histories after re-saving a PDF or cross-format corruption.
- **`BookCapacitySafe`** models two different digests competing for one remaining unit of book quota. Admission counts outstanding reservations. The SQLite commit converts a reservation into committed usage. A local rename before that commit remains pending. Startup rechecks the digest and quota before retrying the commit. Drive and Reader share disk reservations while their logical quotas remain independent.
- **`DiskFullNeverBlocksRecords`**: Free-disk floor enforcement (`507 disk_full`) gates only book blob uploads (`Blobs::put`); record pushes, positions, resolves, and registers continue unimpeded. *Prevents:* note/highlight sync outages when large book uploads pause near the disk floor.

### `TailDriveSync3Way`
- **`TreeWellFormed`**: Every file/folder in `local` and `remote` always has a present folder parent (guaranteed by top-down forward emission and bottom-up delete emission). *Prevents:* orphaned paths or failed writes into missing directories.
- **`NoSilentEditLoss`**: Every active local or remote user edit survives at its path, its conflict sibling, or under a moved kind-conflict folder (`a_c/*`), including when another client changes the path between the snapshot and a conditional upload or delete. *Prevents:* silent loss of edits during concurrent modification or folder deletion.
- **`NoResurrectionOfCleanDelete`**: Files cleanly deleted on one side while unchanged on the other are never re-uploaded/re-downloaded and stay absent once converged. A client that remembers an upload without an answer counts its content as unchanged. *Prevents:* deleted files reappearing as zombies.
- **`NonEmptyFolderProtected`**: `plan_folder_sync` never schedules `DeleteRemote` or `DeleteLocal` on a folder that retains any non-deleted descendant (`keep_remote_folders` / `keep_local_folders`). *Prevents:* wiping out newly added/edited files inside a folder deleted on the other side.
- **`ConflictMoveIsNotADelete`**: A path that is empty only because its file became a conflict copy is never planned for `DeleteRemote`. This includes everything in a moved folder. The client drops those paths from the saved baseline before it moves the item. *Prevents:* an interrupted conflict move looking like a deletion by the user, which would delete the other device's version from the server.
- **`EventualConvergence` (liveness)**: Under weak fairness of sync steps, once bounded user edits quiesce, `local`, `remote`, and `baseline` converge permanently. *Prevents:* infinite rescan loops or stuck divergence.

### `TailDriveQuotaStorage`
- **`QuotaNeverExceeded`**: Committed live bytes (`usage.used_bytes`) never exceed `quota_limit`, even under concurrent overwrite-vs-delete-vs-upload interleavings. *Prevents:* quota overruns bypassing initial admission checks.
- **`UsageMatchesLiveFiles`**: SQLite trigger-maintained `usage.used_bytes` always equals `SUM(files.size_bytes)`. *Prevents:* permanent quota accounting drift.
- **`DiskFloorRespected`**: Actual free disk (counting both published blobs and staged spool files) never dips below `free_floor_bytes`. *Prevents:* disk exhaustion breaking macOS or SQLite WAL durability.
- **`NoDanglingLiveBlob` & `NoOrphanedBlob`**: Every live file and live upload part references a present non-garbage blob (`open_file` never sees a deleted blob), and every stored blob is accounted for by a live file, live part, durable `BlobRollback` intent, or `garbage`. *Prevents:* broken downloads (`404`/`500`) and silent disk leaks.
- **`GarbageEventuallyReclaimed` (liveness)**: Under weak fairness of `CollectGarbage`, `BlobRollback` and `CloseResponse`, every retired/rolled-back blob in `garbage` is eventually deleted from storage and removed from SQLite. *Prevents:* unbounded retired-blob accumulation starving disk headroom.

---

## 4. Bounds, Assumptions, and Non-Goals

- **Finite bounds**: TLC checks all interleavings exhaustively within the bounded constants in `formal/manifest.json` (2 devices / 2 workers / 2–4 paths / 3–5 seqs or blob IDs). Safety invariants hold for every reachable state within bounds; larger combinatorics are complemented by G2 randomized Rust property/refinement tests (`PROPTEST_CASES`, `FORMAL_CASES`).
- **Atomic boundary assumptions**: SQLite transactions (`Store::conn`, `Db`) are assumed ACID/serializable (`WAL`, `synchronous=FULL`); `LocalFsStorage::publish` rename is assumed atomic with net zero additional disk bytes; external non-TailDrive host processes are assumed not to consume disk space concurrently inside `TailDriveQuotaStorage`.
- **Explicit non-goals**:
  - TLS / Tailscale identity middleware, bearer token cryptography, pairing QR expiry, and redeem IP rate limiting.
  - Byte-level HTTP `Range` framing, S3 backend eventual consistency, and APFS symlink/inode caching.
  - Reader Markdown projection (`markdown-mapping.md`) and Swift/JS Unicode word-id normalization (verified separately via `normalize.json` fixture tests).

---

## 5. Triaging Failures: Real Bug vs. Spec Drift

When TLC or a Rust formal harness fails:

1. **Do NOT weaken invariants, drop canaries, or add `#[ignore]`** (Gate G3 `verify-harness-guard.sh` explicitly blocks anti-cheat shortcuts).
2. **Read the counterexample trace in code terms**: map every TLA+ action in the shortest counterexample back to its exact Rust/Swift function and mutex/transaction boundary listed in the Coverage Map above.
3. **Classify the root cause**:
   - **Real product bug**: the counterexample trace is reproducible in the actual Rust/Swift code (for example, an unguarded TOCTOU window, a missing commit-time re-check, or an unconditional `DELETE` racing with a concurrent edit). Fix the product code and add a regression test in the matching G2 harness.
   - **Spec drift**: the product code intentionally changed its contract or atomic boundary since `sync_commit` (check `./scripts/check-formal-drift.sh`), so the TLA+ model no longer matches the real implementation.
4. **Known real-code edge cases audited at `451e80d`** (do not mask these in models):
   - Requests without a precondition still overwrite or delete whatever is at the path: older app versions, and deletes a user confirms in an app. Sync writes are conditional, and the `unconditional_delete_race` and `unconditional_create_race` canaries show what happens without that.
   - `reader/store.rs:673-677`: Fast-forwarding `head` while a conflict is open leaves `conflict_sides` unchanged, so the new `head` is absent from `conflict.sides` while the superseded head remains in side 0 (clients resolving conflicts must inspect `envelope.payload` alongside `conflict.sides`).

---

## 6. Maintenance Loop

Whenever a PR modifies any file listed in `formal/manifest.json` (`covered_files`):

1. Run `./scripts/check-formal-drift.sh` to see which models are affected.
2. Audit each affected model's actions and atomic boundaries against the real implementation diff (or invoke `/maintain-formal-verification-skill` to guide the sync update).
3. Update the TLA+ spec, configs, Rust formal harnesses, and this `SKILL.md` if protocol semantics or boundaries changed.
4. Run `./scripts/formal-verify.sh` (standard) and `./scripts/formal-verify.sh --mode deep` — verify every model passes, every canary is killed on its expected invariant, and G0/G2/G3 are green.
5. Bump `sync_commit` in `formal/manifest.json` and the header of this `SKILL.md` to the new verified commit SHA.
