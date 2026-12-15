#!/usr/bin/env bash
# Change-aware verification router for TailDrive.
# Detects changed files and runs the exact minimal checks needed (Rust, UniFFI/Swift stale-link
# protection, macOS .appex extensions, Web TS/build, Android JVM tests, formal models, G0 static).
#
# Usage:
#   ./scripts/verify-changed.sh               # verify working tree + staged + untracked vs HEAD
#   ./scripts/verify-changed.sh --staged      # verify staged files only
#   ./scripts/verify-changed.sh --base main   # verify diff vs <git-ref> plus working tree
#   ./scripts/verify-changed.sh --all         # run full cross-platform verification suite
#   ./scripts/verify-changed.sh --dry-run     # print planned commands without executing them
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

MODE="working"
BASE_REF=""
DRY_RUN=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --staged) MODE="staged"; shift ;;
    --all) MODE="all"; shift ;;
    --base)
      if [[ $# -lt 2 ]]; then
        echo "Missing argument for --base" >&2
        exit 2
      fi
      MODE="base"
      BASE_REF="$2"
      shift 2
      ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help)
      sed -n '2,12p' "$0"
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 2
      ;;
  esac
done

CHANGED_FILES=()
if [[ "$MODE" != "all" ]]; then
  while IFS= read -r line; do
    [[ -n "$line" ]] && CHANGED_FILES+=("$line")
  done < <(
    {
      if [[ "$MODE" == "staged" ]]; then
        git diff --cached --name-only --diff-filter=ACMRD 2>/dev/null || true
      else
        if [[ "$MODE" == "base" ]]; then
          git diff --name-only --diff-filter=ACMRD "${BASE_REF}...HEAD" 2>/dev/null || true
        fi
        git diff --name-only --diff-filter=ACMRD 2>/dev/null || true
        git diff --cached --name-only --diff-filter=ACMRD 2>/dev/null || true
        git ls-files --others --exclude-standard 2>/dev/null || true
      fi
    } | sort -u
  )
fi

has_match() {
  local pattern="$1"
  if [[ "$MODE" == "all" ]]; then
    return 0
  fi
  local f
  for f in "${CHANGED_FILES[@]}"; do
    if [[ "$f" =~ $pattern ]]; then
      return 0
    fi
  done
  return 1
}

run_step() {
  local label="$1"
  shift
  if [[ "$DRY_RUN" -eq 1 ]]; then
    printf '[dry-run] %s:\n  %s\n' "$label" "$*"
    return 0
  fi
  echo "==> $label"
  "$@"
}

RUN_STATIC=0
RUN_RUST=0
RUN_FFI_BUILD=0
RUN_MACOS_SWIFT=0
RUN_MACOS_APPEX=0
RUN_WEB=0
RUN_ANDROID=0
RUN_FORMAL_GUARD=0
FORMAL_MODELS=()

if [[ "$MODE" == "all" ]]; then
  RUN_STATIC=1
  RUN_RUST=1
  RUN_FFI_BUILD=1
  RUN_MACOS_SWIFT=1
  RUN_MACOS_APPEX=1
  RUN_WEB=1
  RUN_ANDROID=1
  RUN_FORMAL_GUARD=1
else
  if [[ ${#CHANGED_FILES[@]} -eq 0 ]]; then
    echo "No changed files detected (mode=$MODE). Nothing to verify."
    exit 0
  fi
  echo "Detected ${#CHANGED_FILES[@]} changed file(s) (mode=$MODE)."

  if has_match '^crates/|^Cargo\.(toml|lock)$|^\.cargo/'; then
    RUN_RUST=1
    RUN_STATIC=1
  fi
  if has_match '^crates/(taildrive-core|taildrive-ffi)/'; then
    RUN_FFI_BUILD=1
    RUN_MACOS_SWIFT=1
  fi
  if has_match '^clients/macos/(Package\.swift|Sources/|Tests/)'; then
    RUN_MACOS_SWIFT=1
  fi
  if has_match '^clients/macos/(ThumbnailExtension|PreviewExtension|FinderSyncExtension)/|^scripts/taildrive-media-thumb\.swift$|^scripts/package-macos\.sh$'; then
    RUN_MACOS_APPEX=1
  fi
  if has_match '^web/'; then
    RUN_WEB=1
    RUN_STATIC=1
  fi
  if has_match '^clients/android/'; then
    RUN_ANDROID=1
  fi
  if has_match '\.sh$|^\.githooks/|^\.github/|^\.ci/|^AGENTS\.md$|^GEMINI\.md$|^\.agents/'; then
    RUN_STATIC=1
  fi
  if has_match '^formal/|^crates/.*/tests/formal_|^\.cursor/skills/formal-verify-taildrive/|^\.agents/skills/formal-verify-taildrive/'; then
    RUN_FORMAL_GUARD=1
  fi

  # Identify any formal models whose covered_files were touched.
  while IFS= read -r model; do
    [[ -n "$model" ]] && FORMAL_MODELS+=("$model")
  done < <(
    python3 - "$ROOT" "${CHANGED_FILES[@]}" <<'PY'
import json, pathlib, sys
root = pathlib.Path(sys.argv[1])
changed = set(sys.argv[2:])
manifest = json.loads((root / "formal/manifest.json").read_text(encoding="utf-8"))
for m in manifest.get("models", []):
    if any(f in changed for f in m.get("covered_files", [])):
        print(m["name"])
PY
  )
fi

# Helper: run macOS Swift tests while guaranteeing fresh linking against libtaildrive_ffi.a
# (SwiftPM does not track -Xlinker static library mtimes across builds).
run_macos_swift_tests() {
  local target_dir="${CARGO_TARGET_DIR:-$ROOT/target}"
  local rust_lib="$target_dir/release/libtaildrive_ffi.a"
  if [[ "$RUN_FFI_BUILD" -eq 1 || ! -f "$rust_lib" ]]; then
    if command -v cargo >/dev/null 2>&1; then
      cargo build --release -p taildrive-ffi
    elif [[ ! -f "$rust_lib" ]]; then
      echo "WARN: cargo not installed and $rust_lib missing; skipping macOS swift test."
      return 0
    fi
  fi
  local bin_path
  bin_path="$(cd clients/macos && swift build --show-bin-path)"
  if [[ -f "$rust_lib" ]]; then
    # Invalidate cached Swift test/app executables whenever libtaildrive_ffi.a is newer.
    local cached_bin
    for cached_bin in \
      "$bin_path/TailDriveApp" \
      "$bin_path/TailDrivePackageTests.xctest/Contents/MacOS/TailDrivePackageTests"
    do
      if [[ -f "$cached_bin" && "$rust_lib" -nt "$cached_bin" ]]; then
        rm -f "$cached_bin"
      fi
    done
  fi
  (cd clients/macos && swift test)
}

run_web_checks() {
  if [[ ! -d "web/node_modules" ]]; then
    echo "WARN: web/node_modules missing; run (cd web && npm ci --no-audit --no-fund) to verify web."
    return 0
  fi
  (cd web && npm run typecheck && npm run build)
}

run_android_checks() {
  if ! command -v gradle >/dev/null 2>&1; then
    echo "WARN: gradle not found on PATH; skipping Android unit tests."
    return 0
  fi
  local android_home="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
  local java_home="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
  (cd clients/android && ANDROID_HOME="$android_home" JAVA_HOME="$java_home" gradle testDebugUnitTest --no-daemon)
}

if [[ "$RUN_STATIC" -eq 1 ]]; then
  if [[ "$MODE" == "staged" ]]; then
    run_step "G0 static analysis (staged)" ./scripts/static-analysis.sh --staged
  else
    run_step "G0 static analysis (full)" ./scripts/static-analysis.sh
  fi
fi

if [[ "$RUN_RUST" -eq 1 ]]; then
  if command -v cargo >/dev/null 2>&1 || [[ "$DRY_RUN" -eq 1 ]]; then
    run_step "Rust workspace tests" cargo test --workspace --no-fail-fast
  else
    echo "WARN: cargo not installed locally; Rust tests will run on macmini-ci."
  fi
fi

if [[ "$RUN_MACOS_APPEX" -eq 1 ]]; then
  run_step "macOS standalone Swift extensions" ./scripts/verify-macos-extensions.sh
fi

if [[ "$RUN_MACOS_SWIFT" -eq 1 ]]; then
  if [[ "$(uname -s)" == "Darwin" ]] && command -v swift >/dev/null 2>&1; then
    run_step "macOS SwiftPM build & tests (with stale FFI relink guard)" run_macos_swift_tests
  else
    echo "WARN: skipping macOS swift test (requires macOS with swift)."
  fi
fi

if [[ "$RUN_WEB" -eq 1 ]]; then
  run_step "Web TypeScript typecheck & production build" run_web_checks
fi

if [[ "$RUN_ANDROID" -eq 1 ]]; then
  run_step "Android JVM unit tests" run_android_checks
fi

if [[ "$RUN_FORMAL_GUARD" -eq 1 ]]; then
  run_step "G3 anti-cheat & manifest guard" ./scripts/verify-harness-guard.sh
fi

if [[ ${#FORMAL_MODELS[@]} -gt 0 ]]; then
  run_step "Formal spec drift check" ./scripts/check-formal-drift.sh
  if [[ -f "${TLA2TOOLS_JAR:-$HOME/ci/tools/tla2tools.jar}" || "$DRY_RUN" -eq 1 ]]; then
    for model in "${FORMAL_MODELS[@]}"; do
      run_step "G1 TLC model + canary ($model)" ./scripts/formal-verify.sh --model "$model" --skip-code --skip-static
    done
  else
    echo "WARN: tla2tools.jar not found locally; TLC models (${FORMAL_MODELS[*]}) will run on macmini-ci."
  fi
fi

echo "==> verify-changed.sh complete."
