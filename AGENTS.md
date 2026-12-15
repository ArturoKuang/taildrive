# TailDrive Agent Guidelines

## Default Delivery Workflow (Merge to `main`)

Paseo and parallel coding sessions run in isolated git worktrees. Unless the user explicitly asks to keep changes local, open a PR instead, or hold off on merging, **every completed code change (feature, bug fix, performance fix, or refactor) MUST be committed, rebased onto `origin/main`, and pushed to `origin/main` before finishing.**

Follow this checklist before ending a coding session:

1. **Verify affected components:**
   - Rust (`crates/`): `cargo test --workspace` and `cargo clippy --workspace --all-targets -- -D warnings`
   - macOS (`clients/macos/`): `(cd clients/macos && swift build && swift test)`
   - Android (`clients/android/`): `(cd clients/android && ANDROID_HOME=/opt/homebrew/share/android-commandlinetools JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home gradle testDebugUnitTest assembleDebug)`
   - Web (`web/`): `(cd web && npm run build)`
   - Repo gates (when Rust/core/server/formal files change): `./scripts/static-analysis.sh` and `./scripts/code-quality.sh`
2. **Stage only intended files:**
   - Never stage or commit `paseo.json`, local build outputs, or scratch files.
3. **Commit on your current worktree branch:**
   - Use a concise conventional commit message (`feat(...)`, `fix(...)`, `perf(...)`, `chore(...)`).
   - If `user.name` / `user.email` are not configured in git, pass `-c user.name="Arturo Kuang" -c user.email="17709843+ArturoKuang@users.noreply.github.com"` to `git commit` and `git rebase`.
4. **Rebase onto `origin/main` and push directly:**
   ```bash
   git fetch origin main
   git -c user.name="Arturo Kuang" -c user.email="17709843+ArturoKuang@users.noreply.github.com" rebase origin/main
   git push origin HEAD:main
   ```
   - Push via `HEAD:main` directly from your linked worktree; do **not** check out or touch local `main` in `/Users/arturo/Projects/taildrive` if it has local work.
   - If a parallel session pushed first (non-fast-forward rejection) or a rebase resolved conflicts / picked up related changes, re-fetch, rebase cleanly, re-run affected tests, and push again.
5. **Release awareness:**
   - Every push to `main` (except changes matching only `**/*.md` or `docs/**`) triggers `.github/workflows/release-main.yml`, which runs formal verification, cuts a new GitHub release (macOS, Android APK, and server), updates `main-latest`, and auto-deploys the server on `macmini-ci`. Only push once tests and builds pass cleanly.
   - Read-only questions and investigations with no code changes do not commit or push.
