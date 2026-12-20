# TailDrive

Private, self-hosted Dropbox-style cloud storage data center in **Rust**, anchored on `macmini-ci` over **Tailscale**, backed by **Garage S3**, with **Web**, **native macOS (SwiftUI)**, and **native Android (Kotlin + Jetpack Compose)** clients sharing one Rust core via **UniFFI**.

## Monorepo Layout
- `crates/taildrive-core/` — Shared Rust domain models, NFC path safety, streaming SHA-256, `/v1` API client, retry backoff.
- `crates/taildrive-server/` — `axum` + `tokio` + SQLite WAL + OpenDAL (`local-fs` & `s3`/Garage) API server, resumable `/v1/uploads`, expiring `/v1/shares`, loopback TCP peer `Tailscale-User-Login` + constant-time Bearer auth, static Web UI serving.
- `crates/taildrive-ffi/` — UniFFI bindings + workspace `uniffi-bindgen` generating Swift (`clients/macos/`) and Kotlin (`clients/android/`) bindings from Rust. macOS uses the Rust folder planner and Android implements the same contract in Kotlin.
- `web/` — React + TypeScript + Vite Web UI matching `docs/design-v1.md`.
- `clients/macos/` — Native macOS 14+ SwiftUI menu-bar app + `~/TailDrive` mirror statically linked to `libtaildrive_ffi.a`.
- `clients/android/` — Native Kotlin + Jetpack Compose + WorkManager Android app (`Files`, `Backup`, `Transfers`) + UniFFI adapter.
- `deploy/` & `docs/scaling-runbook.md` — External SSD migration, multi-node Garage cluster join scripts, and LaunchAgent templates.

## First change

Run these commands from the worktree root. See the [agent workflow](docs/agent-workflow.md) for platform requirements, parallel work and verification reports.

```sh
./td doctor
./td map                         # list topics
./td setup offline-sync          # warm dependencies and builds for this task
./td map offline-sync            # trace owners, source symbols and tests
./td test offline-sync           # focused feedback
./td verify --dry-run            # inspect all checks for this branch
./td verify                      # run before delivery
```
