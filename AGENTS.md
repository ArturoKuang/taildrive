# TailDrive Agent Contract (`AGENTS.md`)

Canonical, agent-agnostic engineering rules for TailDrive. Mechanical checks live in `scripts/code-quality.sh`, `scripts/static-analysis.sh`, `scripts/verify-macos-extensions.sh`, and `scripts/verify-harness-guard.sh` — this file covers only delivery workflow, architecture, and invariants that cannot be enforced purely by scripts.

> `PROJECT_BRIEF.md` and `TEAM_CHAT.md` are historical build logs (they reference superseded `sqlx`, `rust-embed`, and a retired Python `server/`). Treat the code and this file as ground truth.

---

## 1. Default Delivery Workflow (Merge to `main`)

Paseo and parallel coding sessions run in isolated git worktrees. Unless the user explicitly asks to keep changes local, open a PR instead, or hold off on merging, **every completed code change (feature, bug fix, performance fix, or refactor) MUST be committed, rebased onto `origin/main`, and pushed to `origin/main` before finishing.** (Read-only questions and investigations with no code changes do not commit or push.)

1. **Verify affected components** (use `./td verify`, plus any applicable platform checks below).
2. **Stage only intended files:** never stage or commit `paseo.json` (enforced by `scripts/static-analysis.sh`), local build outputs, or scratch files.
3. **Commit on your current worktree branch** with a concise conventional commit message (`feat(...)`, `fix(...)`, `perf(...)`, `chore(...)`). If `user.name` / `user.email` are unset in git, pass `-c user.name="Arturo Kuang" -c user.email="17709843+ArturoKuang@users.noreply.github.com"` to `git commit` and `git rebase`.
4. **Rebase onto `origin/main` and push directly via `HEAD:main`:**
   ```bash
   git fetch origin main
   git -c user.name="Arturo Kuang" -c user.email="17709843+ArturoKuang@users.noreply.github.com" rebase origin/main
   git push origin HEAD:main
   ```
   - Push via `HEAD:main` directly from your linked worktree; do **not** check out or touch local `main` in `/Users/arturo/Projects/taildrive` if it has local work.
   - If a parallel session pushed first (non-fast-forward rejection) or a rebase resolved conflicts / picked up related changes, re-fetch, rebase cleanly, re-run affected checks, and push again.
5. **Release awareness (`macmini-ci`):** every push to `main` runs the reusable formal gate through `.github/workflows/release-main.yml`. Changes matching only `**/*.md` or `docs/**` stop there. For code changes it cuts a GitHub release (macOS, Android APK, server), updates `main-latest`, and **restarts live `com.local.taildrive-server` via `launchctl kickstart -k`**. Only push once tests and builds pass cleanly.

---

## 2. Ground-Truth Monorepo Map

- `crates/taildrive-core/` — Shared domain models, NFC path safety (`path.rs`), streaming SHA-256 (`hash.rs`), `/v1` HTTP client (`client.rs`), release update verifier (`update.rs`), and Kani CBMC proofs (`kani_proofs.rs`).
- `crates/taildrive-server/` — `axum` + `tokio` + bundled `rusqlite` + OpenDAL (`local-fs` & Garage `s3`), serving `web/dist` at runtime via `TAILDRIVE_WEB_DIR` (`ServeDir`). Hosts 4 subsystems:
  1. `/v1` Drive storage, fast tree + `change_seq` (`tree.rs`), resumable `/v1/uploads`, expiring `/v1/shares`, and `/v1/files/sync-mode` (`api.rs`, `drive.rs`, `db.rs`, `sync_mode.rs`, `storage/`).
  2. `/v1/reader` isolated Reader Sync protocol using its own `reader.db` (`reader/{mod,wire,store,blobs,error}.rs`, spec in `docs/reader-sync/SYNC_SPEC.md`).
  3. Streaming block cache, media tickets, and thumbnails (`content.rs`, `stream_engine.rs`, `stream_cache.rs`, `media_ticket.rs`, `thumbnails.rs` + macOS helper `scripts/taildrive-media-thumb.swift`).
  4. Signed continuous update serving & CLI signing (`api.rs`, `update_cli.rs`).
- `crates/taildrive-ffi/` — UniFFI `0.32.2` Rust core (`staticlib` + `cdylib`) shared by macOS and Android, including `plan_folder_sync` (`sync.rs`) and full-duplex parallel transfer engine (`transfer.rs`, `download.rs`).
- `web/` — React 19 + TypeScript + Vite Web UI with deterministic `?ui_fixture=1` state harness (`web/src/lib/uiFixture.ts`).
- `clients/macos/` — SwiftUI menu-bar app (`TailDriveApp`) + `TailDriveSyncKit` statically linked to `libtaildrive_ffi.a`, **plus 3 standalone sandboxed App Extensions** (`ThumbnailExtension`, `PreviewExtension`, `FinderSyncExtension`) compiled outside `Package.swift` by `scripts/package-macos.sh`.
- `clients/android/` — Kotlin + Jetpack Compose + WorkManager/foreground-service client (`BackgroundSync.kt`, `ThreeWaySyncPlanner.kt`, `OfflineSyncEngine.kt`, `LocalMirrorAccess.kt` mirroring offline folders to `Documents/TailDrive`), using `NativeTailDriveRepository.kt` (`libtaildrive_ffi.so`) in production and `HttpTailDriveRepository.kt` (`MockWebServer`) for fast JVM unit tests.
- `formal/` — Exhaustive TLA+/TLC specs + negative canaries (`formal/tla/*`, manifest in `formal/manifest.json`).

---

## 3. Fast Verification Entrypoints

Run `./td map` to find a topic. Use `./td setup <topic>` to warm its builds, `./td map <topic> --json` for owners, symbols and checks, then `./td test <topic>` for early feedback. For a shared feature, one owner handles the contract, fixtures and generated bindings before splitting clients by file. One integrator verifies and delivers the combined change. See [agent workflow](docs/agent-workflow.md).

Use `./td verify` before delivery. It includes committed changes since the merge base with `origin/main`. Treat unavailable or unrun steps as incomplete. The CLI and build scripts isolate local outputs. **For direct Cargo or Swift commands, run `. ./scripts/build-env.sh` from the worktree root in the same shell first.** Never reuse a compiled target across worktrees.

```bash
./td doctor                              # inspect tool availability and target
./td verify --dry-run                    # plan the branch plus local changes
./scripts/verify-changed.sh              # auto-routes checks for working/staged/untracked changes
./scripts/verify-changed.sh --dry-run    # preview planned checks
./scripts/static-analysis.sh             # G0: rustfmt ratchet, clippy -D warnings, audit, shellcheck, actionlint, gitleaks, .appex typecheck, code-quality ratchet
./scripts/code-quality.sh                # fast architectural & LOC/unwrap/any ratchet check (~1s)
./scripts/verify-macos-extensions.sh     # standalone swiftc -typecheck for the 3 .appex targets + taildrive-media-thumb.swift
./scripts/formal-verify.sh               # full G0 -> G1 (TLC + canaries) -> G1b (Kani) -> G2 (Rust harnesses + validate.py) -> G3 (anti-cheat/drift)
```

Direct platform commands when needed:
- **Rust:** `cargo test --workspace --no-fail-fast` and `cargo clippy --workspace --all-targets -- -D warnings`
- **UniFFI regeneration (ALWAYS use the script — never hand-edit generated Swift/Kotlin or call `uniffi-bindgen` directly; it applies a required Kotlin `FfiException.message` patch):** `./crates/taildrive-ffi/generate-bindings.sh`
- **macOS SwiftPM (SwiftPM ignores `-Xlinker` static-lib mtimes — rebuild `taildrive-ffi` release and remove stale Swift test/app binaries first):** `cargo build --release -p taildrive-ffi && (cd clients/macos && swift build && swift test)`
- **Web:** `./td test web` runs the typechecked build and the browser sweep
- **Android:** `(cd clients/android && ANDROID_HOME=/opt/homebrew/share/android-commandlinetools JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home gradle testDebugUnitTest assembleDebug --no-daemon)`
- **Android native `.so`:** `./clients/android/scripts/build-android-rust.sh` (requires NDK `28.2.13676358` and `aarch64-linux-android` Rust target)

Install repo git hooks once per clone/worktree: `./scripts/install-hooks.sh`.

---

## 4. Non-Negotiable Semantic Invariants

1. **Auth & Error Envelope:** Loopback `Tailscale-User-Login` trusts only true TCP peer `ConnectInfo<SocketAddr>` (never `X-Forwarded-For`). `tailnet_login.rs` wraps the whole router and removes the header unless the one `Host` is an IP address, a name without dots, a `*.ts.net` name or the host in `TAILDRIVE_READER_PUBLIC_URL`, and any `Origin` matches it. Read the login only inside that router. Bearer tokens do not depend on either header; they use constant-time SHA-256 comparison; `/v1/health` requires auth (`401`). All 4xx/5xx responses return `{ error: { code, message, retryable, details } }`.
2. **Online-Only Delete Safety:** `DELETE /v1/files` blocks outdated clients lacking `X-TailDrive-Client-Capabilities: sync-mode-v1` from deleting any `online_only` file or folder containing `online_only` descendants. Any new client delete path must understand sync modes before declaring `sync-mode-v1`.
3. **Conditional Sync Writes:** Every write planned from a snapshot names what it saw: `If-Match` to replace or delete (a folder's tag is its `id`), `If-None-Match: *` to create. The server checks it in the commit transaction (`precondition.rs`). On `409 ERR_CONFLICT` a client keeps the local file as a conflict copy or retries next cycle, and never repeats the write without the condition. It drops the path, and everything in it if it is a folder, from the saved baseline before moving the item to a conflict copy, so a crash in between never looks like a deletion. An upload may be saved even though it was cancelled: record a success that arrives late, and treat a cloud file with the content that was being sent as the client's own version (macOS: `Checkpoint.sentUploads`). Do that only while the outcome is unknown and for 15 minutes at most, because a false match can delete another device's file. After a revert the match is ambiguous, so forget the baseline and keep both versions. The Web UI keeps the file on the server and offers **Replace**, which names the version it reported. Requests without a precondition stay unconditional for older clients.
   **Android remote deletes need evidence:** a baseline entry missing from the scan is deleted remotely only if the folder still carries the mark the index recorded (`MirrorMark`: ID and change time of a hidden file, never inode numbers, which Android reuses), two scans in a row miss it, and no new unreadable or refused item could be it. Otherwise forget the entry, so the file is restored. One sync uses one mirror root (`MirrorMoved` restarts it), and one place in it belongs to one path. New scan branches that skip an item must record it in `LocalScan`. `409 ERR_SOURCE_CHANGED` concerns one local file, never another device: hash it again in a later pass. An upload can be saved although it was cancelled or its answer lost: record a late result at once, and otherwise keep its SHA-256 until its own refusal, at most 15 minutes (`UnconfirmedUploads.kt`). It counts as this phone's version only until the next listing. After that, for example after a revert, a match is ambiguous: forget the baseline and keep both versions. Another device may write the same content.
4. **Remote Deletes Need Evidence (macOS):** A baseline entry missing from the scan is deleted remotely only if the scan is complete, read the same folder the baseline describes (`FolderIdentity`), and found nothing unidentified that could be the item. A missing, empty or replaced sync folder is always restored from the cloud. A failed lookup or read is an error, never "absent". New scan branches that skip an item must record it as `unexplained`, `special` or `vanished`. An unidentified item stops holding back later deletes only once its `fingerprint` proves that nothing entered it since a settled scan. **Known limit:** a checkpoint from before `FolderIdentity` cannot show that the sync folder was replaced, so an old backup put in its place before the first run of a newer version can upload its older files.
5. **Paths, Quota & Disk Floor:** All drive paths pass through NFC canonicalization & traversal guards (`taildrive_core::path`). Uploads reserve capacity before staging, re-check quota and 5 GiB `free_floor_bytes` at commit, and release retired/failed blobs through `BlobRollback` / SQLite `garbage` GC. Reader `507 disk_full` gates only `Blobs::put`, never record pushes.
6. **Full-Duplex Concurrency & Timeouts:** Keep upload and download semaphores independent (`12/12` desktop, `8/8` Android, 4x concurrent waves across macOS/Android/Web — never introduce a single lock across both directions). Preserve `COMPLETE_UPLOAD_MIN_READ_TIMEOUT = 600s`.
7. **macOS Zero-Byte Placeholders & Cache Reset:** Online-only placeholders (`Placeholder.swift`) are 0-byte `<name>.taildrive` files with JSON in `com.taildrive.placeholder` xattr and JPEG preview in `com.taildrive.thumbnail` xattr (keep legacy v1 file-body read fallback). The JSON's `permissions` is the mode to restore when the file is opened: `default` for a file new from the cloud; if it is missing (older versions), the file opens as 0600. All 3 `.appex` targets run sandboxed (`com.apple.security.app-sandbox = true`, zero network, no `TailDriveFFI`/`TailDriveSyncKit`; `FinderSyncExtension` also compiles `FinderLink.swift` and may read, never write, the `com.taildrive.macos.finder` preferences domain). Installing/testing extension changes requires `pluginkit` deduplication + `qlmanage -r` / `qlmanage -r cache` + restarting `TailDriveThumbnailExtension`, `ThumbnailsAgent`, and `iconservicesagent` (see `scripts/install-macos-app.sh`).
8. **Ratchet Headroom Design Habit:** `.ci/quality-ratchet.json` has near-zero headroom (`rust_prod_files_over_600_loc = 2/2`, `drive.rs` near `688` max, `unwrap = 1/1`, `panic = 0/0`, `allow = 3/3`, `ts_any = 0/0`). Extract sibling submodules (like `sync_mode.rs`, `media_ticket.rs`, `tree.rs`) instead of growing files near 600 LOC, and place unit tests at the bottom under `#[cfg(test)]`.
9. **Live Host Safety:** Never touch live `~/TailDrive`, `~/.taildrive/`, `/Volumes/T9/ci`, invoke `launchctl`, or run `deploy/*.sh` / `scripts/install-*.sh` without explicit user confirmation (test shell scripts with `bash -n` and `--dry-run`). Always bind local test servers to `127.0.0.1:0` so tests never collide with live `127.0.0.1:8787`.

---

## 5. Cross-Platform Contract Propagation Checklist

When adding or changing a `/v1` endpoint, `FileItem`/`HealthResponse` field, or sync behavior, check every layer in order:
1. `crates/taildrive-core/src/{models,client}.rs`
2. `crates/taildrive-server/src/{api,db,sync_mode,drive,tree}.rs`
3. `crates/taildrive-ffi/src/` -> run `./crates/taildrive-ffi/generate-bindings.sh`
4. `web/src/types/api.ts`, `web/src/lib/api.ts`, and **`web/src/lib/uiFixture.ts`**
5. `clients/macos/Sources/{TailDriveSyncKit,TailDriveApp}/` (+ `.appex` if placeholder/xattr format changed)
6. `clients/android/app/src/main/java/.../NativeTailDriveRepository.kt` **and** JVM test mirror `clients/android/app/src/test/java/.../HttpTailDriveRepository.kt`

---

## 6. Formal Verification Trigger Map

Whenever modifying any file in `formal/manifest.json` (`covered_files`), read `.agents/skills/formal-verify-taildrive/SKILL.md` (symlinked from `.cursor/skills/formal-verify-taildrive/SKILL.md`) and run `./scripts/check-formal-drift.sh` + targeted TLC:

| Model (`--model <Name>`) | Covered Files | Rust Formal Harness |
| --- | --- | --- |
| `TailDriveQuotaStorage` | `crates/taildrive-server/src/{drive.rs,drive/*.rs,capacity.rs,db.rs,db/upload_quota.rs,precondition.rs,storage/mod.rs}` | `formal_drive_quota` |
| `TailDriveSync3Way` | `crates/taildrive-ffi/src/sync.rs`, Android `{ThreeWaySyncPlanner,OfflineSyncEngine,UnconfirmedUploads}.kt`, `clients/macos/Sources/TailDriveSyncKit/{SyncWorker.swift,LocalMirror.swift}` | `formal_sync_3way` |
| `ReaderSyncProtocol` | `docs/reader-sync/SYNC_SPEC.md`, `crates/taildrive-server/src/{capacity.rs,reader/{wire.rs,store.rs,blobs.rs}}` | `formal_reader_sync` |
| Kani (`cargo kani -p taildrive-core`) | `crates/taildrive-core/src/{path.rs,update.rs}` | `formal_properties` |

- **Anti-cheat (enforced by G3):** Never add `#[ignore]`, `unsafe`, `allow(clippy::all)`, `kani::assume(false)`, or weaken invariants/canaries.
- **Known audited real-code edge cases (do not mask in specs):** User-confirmed deletes send no precondition, `Blobs::put` per-SHA lock, and `reader/store.rs` fast-forward leaving `conflict_sides` unchanged.

---

## 7. Zero-Backend Web UI Verification (`?ui_fixture=1`)

Use `./td test web` for the automated production-build sweep on loopback port zero. For manual inspection without a backend, use the following steps.
1. Run `(cd web && npm run dev)` and open `http://localhost:5173/?ui_fixture=1`.
2. Switch states via `window.__SET_UI_STATE__(state)` across `'populated'`, `'empty'`, `'loading'`, `'error'`, `'offline'`, and `'extreme'` (long filenames & 21 GB sizes), in both light and dark themes (`document.documentElement.dataset.theme = 'dark' | 'light'`).
