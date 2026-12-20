# TailDrive Gemini / Antigravity Execution Playbook (`GEMINI.md`)

> **Zero-duplication rule:** Antigravity automatically loads both `AGENTS.md` (canonical repo contract) and `GEMINI.md` against a shared 20,000-token rules budget (24,000 bytes/file cap, guarded by `scripts/code-quality.sh`). Never duplicate `AGENTS.md` here or `@`-include it; place deep platform-only guidance in subdirectory `GEMINI.md` files or `.agents/skills/`.

---

## 1. Context Hygiene (Do-Not-Read-Full Denylist)

Avoid wasting context/latency on massive generated or historical artifacts:
- **Never read in full:** `Cargo.lock`, `web/package-lock.json`, generated `clients/macos/Sources/TailDriveFFI/TailDriveFFI.swift`, generated `clients/android/app/src/main/java/com/taildrive/ffi/taildrive_ffi.kt`, or `web/dist/*`.
- **Read sources of truth instead:** read `crates/taildrive-ffi/src/*.rs` directly and only grep specific symbol names in generated Swift/Kotlin bindings when checking ABI naming.
- **Ignore historical docs for current specs:** do not infer current DB/serving architecture from `PROJECT_BRIEF.md` or `TEAM_CHAT.md`.

---

## 2. Parallelism & Two-Stage Subagent Fan-Out

- **Small / single-platform tasks (<3 files):** stay in main context; batch parallel `read_file` calls across matching contract files (`models.rs`, `ffi/src/models.rs`, `web/src/types/api.ts`, `DriveRepository.kt`) in one turn.
- **Cross-platform features (Core + Server + FFI + Clients):**
  1. **Research fan-out:** launch parallel `research` subagents across `crates/`, `web/`, `clients/macos/`, and `clients/android/` to map call sites.
  2. **Stage 1 (Serial Core):** edit `taildrive-core`, `taildrive-server`, and `taildrive-ffi`, then run `./crates/taildrive-ffi/generate-bindings.sh` **before** touching clients so workers never race on generated bindings.
  3. **Stage 2 (Parallel Clients & Verification):** fan out `web/`, `clients/macos/`, and `clients/android/` edits and verification runs concurrently.

---

## 3. Pre-Edit Ratchet Habit

Before adding >15 lines to any Rust file already >500 LOC (`drive.rs`, `db.rs`, `api.rs`, `update.rs`, `download.rs`, `transfer.rs`, `storage/mod.rs`, `stream_engine.rs`, `thumbnails.rs`), extract a focused sibling submodule first instead of appending. Run `./scripts/code-quality.sh` immediately after Rust/TS edits to catch ceiling or boundary violations in ~1 second.

---

## 4. Stateless `run_command` & Non-Interactive Shell Hygiene

Every `run_command` starts a fresh `zsh` session (no persisted `cd` or `export`):
- Source `. ./scripts/build-env.sh` from the worktree root before direct builds. Inline required env vars on the same command (`ANDROID_HOME=/opt/homebrew/share/android-commandlinetools`, `JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home`, `FORMAL_SEED=1337`).
- Always use non-interactive / daemon-free flags: `gradle ... --no-daemon`, `npm ci --no-audit --no-fund`, `cargo test --no-fail-fast`.
- Use `./td test <topic>` for early feedback and `./td verify` for delivery so Swift stale-FFI relink invalidation and `.appex` typechecking happen automatically.
- Write any temporary helper scripts or screenshots to the conversation `scratch/` directory or `/tmp` — **never** inside the repo worktree (where `gitleaks`, `static-analysis.sh`, and `git status` inspect untracked files).

---

## 5. Closed-Loop Web UI Browser Verification

When modifying `web/src/**`:
1. Start `(cd web && npm run dev)` as a daemon (`IsDaemon: true`) and open `http://localhost:5173/?ui_fixture=1`.
2. Sweep `window.__SET_UI_STATE__` across all 6 states (`populated`, `empty`, `loading`, `error`, `offline`, `extreme`) in both light and dark modes, verifying zero console errors and clean truncation/layout.
3. Kill the dev-server daemon via `manage_task` before finishing.

---

## 6. Skill-Escalation Triggers

Load the matching skill **before** designing a fix when any trigger hits:
- Touching any file in `formal/manifest.json` `covered_files` -> `formal-verify-taildrive` (auto-discovered via `.agents/skills/formal-verify-taildrive/SKILL.md`).
- Fixing 2+ related bugs in sync/quota/streaming/reader or designing retries/fallbacks -> `solve-at-the-right-layer`.
- Modifying wire models (`models.rs`, `reader/wire.rs`) or `PlaceholderStub` -> `type-driven-design`.
- Non-trivial Web UI / UX layout work -> `pdesign`.
- High-risk server/sync PRs (`drive.rs`, `db.rs`, `sync.rs`, `SyncWorker.swift`, `reader/`) -> recommend or invoke cross-family review (`paseo-advisor` / `cli-router` / `pskill`).

---

## 7. Proof-by-Run & Worktree Hard Stops

- Never claim "done" without concrete command output for every touched area (if a local tool like `cargo` or `cargo-kani` is unavailable on this host, report explicitly what ran vs. what is deferred to `macmini-ci`).
- If `clients/macos/{ThumbnailExtension,PreviewExtension,FinderSyncExtension}/` or `scripts/taildrive-media-thumb.swift` changed, report `./scripts/verify-macos-extensions.sh` (or `package-macos.sh`) output — `swift test` does not compile them.
- End every editing task with `git status -s` confirming `paseo.json`, `.formal-reports/`, `dist/`, and scratch files are NOT staged or committed, then follow `AGENTS.md` §1 (rebase onto `origin/main` and `git push origin HEAD:main` once all checks pass cleanly — never touch local `main` in `/Users/arturo/Projects/taildrive`).
- **Live-host hard stops (require explicit user confirmation):** running `scripts/install-*.sh` or `deploy/*.sh`, invoking `launchctl`, mutating sibling worktrees, or modifying `~/TailDrive`, `~/.taildrive/`, or `/Volumes/T9/ci`.
