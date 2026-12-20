# Working in a fresh TailDrive checkout

Start with `./td doctor` and `./td map`. The CLI needs Git and Python 3.9 or newer. It never commits, pushes, installs hooks or deploys. Follow [AGENTS.md](../AGENTS.md) for delivery.

## A first change

For a folder that reappears after deletion, use `./td map offline-sync`. Look up the listed symbols in the Rust and Android planners. Add a minimal case in `fixtures/folder-sync.json`. Each tree maps a path to a repeated hex digit for a file, or null for a folder. The order of the expected actions matters. Run `./td test offline-sync` to check the case through Rust, Kotlin and Swift. For a wire-format change, `fixtures/file-item.json` feeds both the Rust serialization test and the production web fixture harness.

- Run `./td setup <topic>` while reading the code. It prepares dependencies and warms relevant builds without running the tests. Without a topic it installs locked web dependencies and headless Chromium and compiles the Rust workspace tests. Later invocations reuse worktree-local builds.
- Use `./td test <topic> --dry-run` to inspect commands. A test command selecting zero tests fails. The web topic builds once and checks six states at two widths in light and dark. Its local server has no API proxy. Playwright stubs thumbnails and blocks unexpected requests.
- For ad hoc builds, run `. ./scripts/build-env.sh` at the root of **each shell** before running Cargo or Swift. Local scripts override inherited Cargo targets with this checkout's absolute `target`. Bare Cargo commands in other shells still use the caller's environment. Dependency downloads remain shared. Retire build outputs with the worktree.
- Native checks need macOS with Swift, Java 17, Gradle, Android SDK 35, NDK 28.2.13676358 and the Rust aarch64-linux-android target as applicable. Set `ANDROID_HOME`, `ANDROID_NDK_HOME`, `JAVA_HOME` and `TLA2TOOLS_JAR` for nonstandard installs. Kani needs `cargo-kani` on PATH. Full static checks also use the tools listed by `./td doctor`.

## Concurrent work

Use `./td map api offline-sync --json` to group sources by owner. Agree on a shared fixture and old-client defaults first. A contract owner edits core, server, FFI and fixtures, then runs `./crates/taildrive-ffi/generate-bindings.sh` for binding changes. Assign web, macOS and Android changes to separate file owners after the contract is stable. Include the JVM test repository for Android. If tasks share a file, name one writer and have the other owner supply tests or wait for the first edit. Never have two processes regenerate bindings in the same checkout.

The integrator checks the combined change with `./td verify` after fetching main. This includes committed, staged, unstaged and new files. The legacy `./scripts/verify-changed.sh` defaults to local changes only. Both support `--base REF`, `--staged`, `--all`, `--dry-run` and `--json`. Staged mode selects paths from the index and runs against the working files. A failed step stops the run. Reports separate failed, unavailable and remaining checks. The CI-only client phase follows formal verification on the same checkout. The release job depends on that gate and excludes documentation-only pushes.

## Measuring changes

```sh
./td bench --json > /tmp/taildrive-bench.json
./td verify --json > /tmp/taildrive-verification.json
```

Logs go to stderr and structured results to stdout. The benchmark runs current regression checks for six historical changes covering vault interruption, transfer concurrency, idle sync, Finder previews, online-only deletes and upload completion. It does not check out historical revisions or publish anything. Record the commit and distinguish cold and warm caches. Compare repeated timings for the same machine, toolchain and workload.

For a productivity study, replay the original tasks in disposable copies at the parents of the listed commits. Hide the patches, disable publishing, hold model and time budget constant and alternate workflows. Use identical independent acceptance tests. Record failures, retries, skipped checks, elapsed time through verification, agent-hours, cost per accepted change and regressions. Build timings alone cannot establish overall agent productivity.
