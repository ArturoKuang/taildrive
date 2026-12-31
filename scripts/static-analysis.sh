#!/usr/bin/env bash
# G0 Static Analysis Gate for TailDrive.
# Runs Rust formatting/linting (with unsafe_code = "forbid"), shellcheck, actionlint,
# gitleaks secret scanning, conflict-marker checks, and web TypeScript typechecking.
# Usage:
#   ./scripts/static-analysis.sh           # full repo check (CI / pre-push)
#   ./scripts/static-analysis.sh --staged  # fast staged-only check (pre-commit)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
# shellcheck source=scripts/build-env.sh
. ./scripts/build-env.sh

STAGED_ONLY=0
WEB_CHECK=typecheck
for arg in "$@"; do
  case "$arg" in
    --staged) STAGED_ONLY=1 ;;
    --web-build) WEB_CHECK=build ;;
    *) echo "Unknown option $arg" >&2; exit 2 ;;
  esac
done

FAILURES=0
step_ok() { printf '  [PASS] %s\n' "$1"; }
step_warn() { printf '  [WARN] %s\n' "$1"; }
step_fail() { printf '  [FAIL] %s\n' "$1" >&2; FAILURES=$((FAILURES + 1)); }

echo "==> G0: Static analysis (mode=$([ "$STAGED_ONLY" -eq 1 ] && echo staged || echo full))"

# Collect staged files if running in --staged mode.
STAGED_FILES=()
if [[ "$STAGED_ONLY" -eq 1 ]]; then
  while IFS= read -r file; do
    [[ -n "$file" ]] && STAGED_FILES+=("$file")
  done < <(git diff --cached --name-only --diff-filter=ACMR)
  if [[ ${#STAGED_FILES[@]} -eq 0 ]]; then
    echo "No staged files; skipping static analysis."
    exit 0
  fi
fi

has_staged_match() {
  local pattern="$1"
  local f
  for f in "${STAGED_FILES[@]}"; do
    if [[ "$f" =~ $pattern ]]; then
      return 0
    fi
  done
  return 1
}

# 1. Merge conflict markers
if [[ "$STAGED_ONLY" -eq 1 ]]; then
  if git diff --cached --check >/dev/null 2>&1; then
    step_ok "git diff --cached --check (whitespace & conflict markers)"
  else
    git diff --cached --check >&2 || true
    step_fail "git diff --cached --check reported conflict markers or bad whitespace"
  fi
else
  if git grep -nE '^(<<<<<<< |=======$|>>>>>>> )' -- ':!*.lock' >/dev/null 2>&1; then
    git grep -nE '^(<<<<<<< |=======$|>>>>>>> )' -- ':!*.lock' >&2 || true
    step_fail "merge conflict markers found in repository"
  else
    step_ok "no merge conflict markers"
  fi
fi

# 1b. Worktree hygiene: never stage or commit Paseo metadata (paseo.json)
if git ls-files --error-unmatch paseo.json >/dev/null 2>&1 || { [[ "$STAGED_ONLY" -eq 1 ]] && has_staged_match '^paseo\.json$'; }; then
  step_fail "paseo.json must never be staged or committed (run: git reset HEAD -- paseo.json)"
else
  step_ok "paseo.json is not tracked or staged"
fi

# 2. Secret scanning (gitleaks)
if command -v gitleaks >/dev/null 2>&1; then
  if [[ "$STAGED_ONLY" -eq 1 ]]; then
    if gitleaks protect --staged --no-banner --redact >/dev/null 2>&1; then
      step_ok "gitleaks (staged secrets scan)"
    else
      gitleaks protect --staged --no-banner --redact >&2 || true
      step_fail "gitleaks detected a potential secret in staged changes"
    fi
  else
    if python3 scripts/scan-worktree.py; then
      step_ok "gitleaks (working tree secrets scan)"
    else
      step_fail "gitleaks detected a potential secret in repository"
    fi
  fi
else
  if [[ "${CI:-}" == "true" ]]; then
    step_fail "gitleaks is required in CI but not found on PATH"
  else
    step_warn "gitleaks not installed locally; skipping secret scan (install: brew install gitleaks)"
  fi
fi

# 3. Shell script syntax & shellcheck
SHELL_TARGETS=()
if [[ "$STAGED_ONLY" -eq 1 ]]; then
  for f in "${STAGED_FILES[@]}"; do
    if [[ "$f" == td || "$f" == *.sh || "$f" == .githooks/* ]]; then
      [[ -f "$f" ]] && SHELL_TARGETS+=("$f")
    fi
  done
else
  for f in \
    td \
    scripts/*.sh \
    deploy/*.sh \
    .githooks/* \
    crates/taildrive-ffi/generate-bindings.sh \
    clients/android/scripts/build-android-rust.sh
  do
    [[ -f "$f" ]] && SHELL_TARGETS+=("$f")
  done
fi

if [[ ${#SHELL_TARGETS[@]} -gt 0 ]]; then
  SYNTAX_OK=1
  for f in "${SHELL_TARGETS[@]}"; do
    if ! bash -n "$f"; then
      SYNTAX_OK=0
    fi
  done
  if [[ "$SYNTAX_OK" -eq 1 ]]; then
    step_ok "bash -n syntax check (${#SHELL_TARGETS[@]} scripts)"
  else
    step_fail "bash -n syntax errors found"
  fi

  if command -v shellcheck >/dev/null 2>&1; then
    if shellcheck -S warning "${SHELL_TARGETS[@]}"; then
      step_ok "shellcheck -S warning (${#SHELL_TARGETS[@]} scripts)"
    else
      step_fail "shellcheck reported warnings/errors"
    fi
  elif [[ "${CI:-}" == "true" ]]; then
    step_fail "shellcheck is required in CI but not found on PATH"
  else
    step_warn "shellcheck not installed locally; skipping (install: brew install shellcheck)"
  fi
fi

# 4. GitHub Actions workflow linting (actionlint)
RUN_ACTIONLINT=0
if [[ "$STAGED_ONLY" -eq 0 ]] || has_staged_match '^\.github/'; then
  RUN_ACTIONLINT=1
fi
if [[ "$RUN_ACTIONLINT" -eq 1 ]] && compgen -G ".github/workflows/*.yml" >/dev/null; then
  if command -v actionlint >/dev/null 2>&1; then
    if actionlint .github/workflows/*.yml; then
      step_ok "actionlint (.github/workflows/*.yml)"
    else
      step_fail "actionlint reported workflow errors"
    fi
  elif [[ "${CI:-}" == "true" ]]; then
    step_fail "actionlint is required in CI but not found on PATH"
  else
    step_warn "actionlint not installed locally; skipping (install: brew install actionlint)"
  fi
fi

# 5. Rust static analysis: ratcheted rustfmt (staged/changed + formal files) + strict clippy (-D warnings, unsafe_code = forbid)
RUN_RUST=0
if [[ "$STAGED_ONLY" -eq 0 ]] || has_staged_match '(\.rs$|Cargo\.toml$|Cargo\.lock$)'; then
  RUN_RUST=1
fi
if [[ "$RUN_RUST" -eq 1 ]]; then
  FMT_TARGETS=()
  if [[ "$STAGED_ONLY" -eq 1 ]]; then
    while IFS= read -r f; do
      [[ "$f" == *.rs && -f "$f" ]] && FMT_TARGETS+=("$f")
    done < <(git diff --cached --name-only --diff-filter=A -- '*.rs' 2>/dev/null || true)
    for f in "${STAGED_FILES[@]}"; do
      [[ "$f" == crates/*/tests/formal_*.rs && -f "$f" ]] && FMT_TARGETS+=("$f")
    done
  else
    while IFS= read -r f; do
      [[ -n "$f" && -f "$f" ]] && FMT_TARGETS+=("$f")
    done < <(
      {
        git diff --name-only --diff-filter=A origin/main...HEAD -- '*.rs' 2>/dev/null || true
        git diff --cached --name-only --diff-filter=A -- '*.rs' 2>/dev/null || true
        find crates -path '*/tests/formal_*.rs' -type f 2>/dev/null || true
      } | sort -u
    )
  fi

  if [[ ${#FMT_TARGETS[@]} -gt 0 ]]; then
    if command -v rustfmt >/dev/null 2>&1; then
      if rustfmt --edition 2024 --check "${FMT_TARGETS[@]}"; then
        step_ok "rustfmt --edition 2024 --check (${#FMT_TARGETS[@]} changed/formal Rust files)"
      else
        step_fail "rustfmt check failed on changed/formal Rust files (run: rustfmt --edition 2024 ${FMT_TARGETS[*]})"
      fi
    elif [[ "${CI:-}" == "true" ]]; then
      step_fail "rustfmt is required in CI but not found on PATH"
    else
      step_warn "rustfmt not installed locally; skipping Rust formatting check (runs on macmini-ci)"
    fi
  else
    step_ok "rustfmt (no changed Rust files)"
  fi

  if command -v cargo >/dev/null 2>&1; then
    if cargo clippy --workspace --all-targets -- -D warnings; then
      step_ok "cargo clippy --workspace --all-targets -- -D warnings"
    else
      step_fail "cargo clippy reported warnings/errors"
    fi
  elif [[ "${CI:-}" == "true" ]]; then
    step_fail "cargo is required in CI but not found on PATH"
  else
    step_warn "cargo not installed locally; skipping cargo clippy (runs on macmini-ci)"
  fi
fi

# 5b. Rust dependency vulnerability audit (cargo-audit)
RUN_AUDIT=0
if [[ "$STAGED_ONLY" -eq 0 ]] || has_staged_match '(Cargo\.toml$|Cargo\.lock$)'; then
  RUN_AUDIT=1
fi
if [[ "$RUN_AUDIT" -eq 1 && -f "Cargo.lock" ]]; then
  if command -v cargo-audit >/dev/null 2>&1; then
    AUDIT_DB="${CARGO_AUDIT_DB:-${CI_SSD_ROOT:-${RUNNER_TEMP:-/tmp}}/advisory-db}"
    mkdir -p "$(dirname "$AUDIT_DB")"
    # macOS /tmp cleanup can prune .git/HEAD inside a cached advisory-db, causing git clone errors.
    if [[ -d "$AUDIT_DB" && ! -f "$AUDIT_DB/.git/HEAD" && "$(basename "$AUDIT_DB")" == "advisory-db" ]]; then
      rm -rf "$AUDIT_DB"
    fi
    if cargo-audit audit --db "$AUDIT_DB"; then
      step_ok "cargo audit (RustSec advisory scan)"
    else
      step_fail "cargo audit reported security vulnerabilities in Cargo.lock"
    fi
  elif [[ "${CI:-}" == "true" ]]; then
    step_fail "cargo-audit is required in CI but not found on PATH"
  else
    step_warn "cargo-audit not installed locally; skipping RustSec scan (install: brew install cargo-audit)"
  fi
fi

# 6. Web TypeScript static check (if node_modules installed or in CI)
RUN_WEB=0
if [[ "$STAGED_ONLY" -eq 0 || "$WEB_CHECK" == build ]] || has_staged_match '^web/'; then
  RUN_WEB=1
fi
if [[ "$RUN_WEB" -eq 1 && -f "web/package.json" ]]; then
  if ./scripts/setup-web.sh; then
    if (cd web && npm run "$WEB_CHECK"); then
      step_ok "web npm run $WEB_CHECK"
    else
      step_fail "web TypeScript typecheck failed"
    fi
  else
    step_fail "web dependency installation failed"
  fi
fi

# 6b. Standalone macOS App Extensions (.appex) & media-thumb Swift typecheck
RUN_APPEX=0
if [[ "$STAGED_ONLY" -eq 0 ]] || has_staged_match '^clients/macos/(ThumbnailExtension|PreviewExtension|FinderSyncExtension)/|^scripts/taildrive-media-thumb\.swift$'; then
  RUN_APPEX=1
fi
if [[ "$RUN_APPEX" -eq 1 && "$(uname -s)" == "Darwin" && -f "$ROOT/scripts/verify-macos-extensions.sh" ]]; then
  if bash "$ROOT/scripts/verify-macos-extensions.sh"; then
    step_ok "macOS standalone Swift extensions & media-thumb typecheck"
  else
    step_fail "macOS standalone Swift extensions typecheck failed"
  fi
fi

# 6c. Advisory UniFFI binding freshness guard (staged changes touching uniffi:: exports)
if [[ "$STAGED_ONLY" -eq 1 ]] && has_staged_match '^crates/taildrive-ffi/src/.*\.rs$'; then
  if git diff --cached -- crates/taildrive-ffi/src/ | grep -qE '^[+-].*uniffi::'; then
    if ! has_staged_match '^clients/macos/Sources/TailDriveFFI/TailDriveFFI\.swift$' \
       || ! has_staged_match '^clients/android/app/src/main/java/com/taildrive/ffi/taildrive_ffi\.kt$'; then
      step_warn "staged crates/taildrive-ffi/src/ uniffi:: changes without regenerated Swift/Kotlin bindings (run: ./crates/taildrive-ffi/generate-bindings.sh)"
    fi
  fi
fi

# 7. Code quality & architectural fitness ratchet
if [[ -x "$ROOT/scripts/code-quality.sh" ]]; then
  if "$ROOT/scripts/code-quality.sh"; then
    step_ok "code-quality architectural fitness & ratchet"
  else
    step_fail "code-quality architectural fitness & ratchet failed"
  fi
fi

if python3 -B -m unittest discover -s scripts -p 'test_td*.py'; then
  step_ok "agent routing and task map"
else
  step_fail "agent routing or task map failed"
fi

if python3 -B -m unittest discover -s scripts -p 'test_release*.py'; then
  step_ok "release server restart and health check"
else
  step_fail "release server restart and health check tests failed"
fi

if [[ "$FAILURES" -gt 0 ]]; then
  echo "G0 static analysis FAILED with $FAILURES error(s)." >&2
  exit 1
fi
echo "G0 static analysis PASSED."
