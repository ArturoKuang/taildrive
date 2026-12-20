#!/usr/bin/env bash
# SwiftPM does not track the -Xlinker archive or the loopback test server.
set -euo pipefail
cd "$(dirname "$0")/.."
# shellcheck source=scripts/build-env.sh
. ./scripts/build-env.sh
cargo build --locked --release -p taildrive-ffi
cargo build --locked -p taildrive-server
archive="${CARGO_TARGET_DIR:-$PWD/target}/release/libtaildrive_ffi.a"
[[ -s "$archive" ]] || { echo "Missing $archive" >&2; exit 1; }
bin=$(cd clients/macos && swift build --show-bin-path)
[[ -n "$bin" ]] || exit 1
for exe in "$bin/TailDriveApp" "$bin/TailDrivePackageTests.xctest/Contents/MacOS/TailDrivePackageTests"; do
  if [[ -f "$exe" && "$archive" -nt "$exe" ]]; then
    rm -f "$exe"
  fi
done
