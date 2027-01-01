#!/usr/bin/env bash
# Fast standalone Swift typecheck for macOS App Extensions (.appex) and media-thumb helper.
# These targets are NOT part of clients/macos/Package.swift (they are compiled directly via
# swiftc in scripts/package-macos.sh and scripts/package-server.sh), so `swift build` / `swift test`
# never compiles them.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "Skipping macOS Swift extension typecheck (host OS is $(uname -s), not Darwin)."
  exit 0
fi

if ! command -v swiftc >/dev/null 2>&1; then
  if [[ "${CI:-}" == "true" ]]; then
    echo "FAIL: swiftc is required in CI on macOS but not found on PATH" >&2
    exit 1
  fi
  echo "WARN: swiftc not found locally; skipping macOS Swift extension typecheck."
  exit 0
fi

FAILURES=0

check_target() {
  local label="$1"
  local module_name="$2"
  local file="$3"
  local mode="$4"
  local shared=("${@:5}")

  if [[ ! -f "$file" ]]; then
    echo "  [FAIL] $label: missing file $file" >&2
    FAILURES=$((FAILURES + 1))
    return
  fi

  local args=(-typecheck -module-name "$module_name")
  if [[ "$mode" == "library" ]]; then
    args+=(-parse-as-library)
  fi

  if swiftc "${args[@]}" "$file" ${shared[@]+"${shared[@]}"}; then
    echo "  [PASS] swiftc -typecheck $label ($file)"
  else
    echo "  [FAIL] swiftc -typecheck $label ($file)" >&2
    FAILURES=$((FAILURES + 1))
  fi
}

echo "==> Verifying standalone macOS Swift extensions & media-thumb helper"
check_target "TailDriveThumbnailExtension" "TailDriveThumbnailExtension" "clients/macos/ThumbnailExtension/ThumbnailProvider.swift" "library"
check_target "TailDrivePreviewExtension" "TailDrivePreviewExtension" "clients/macos/PreviewExtension/PreviewProvider.swift" "library"
check_target "TailDriveFinderSync" "TailDriveFinderSync" "clients/macos/FinderSyncExtension/FinderSync.swift" "library" "clients/macos/Sources/TailDriveSyncKit/FinderLink.swift"
check_target "taildrive-media-thumb" "taildrive_media_thumb" "scripts/taildrive-media-thumb.swift" "script"

if [[ "$FAILURES" -gt 0 ]]; then
  echo "macOS standalone Swift extension check FAILED with $FAILURES error(s)." >&2
  exit 1
fi
echo "macOS standalone Swift extension check PASSED."
