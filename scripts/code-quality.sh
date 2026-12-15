#!/usr/bin/env bash
# Code Quality & Architectural Fitness Ratchet Gate for TailDrive.
# Enforces hard architectural, security, cross-platform ABI, and rules-hygiene boundaries,
# and prevents regression of non-test panic calls, lint suppressions, and monolithic file growth
# beyond .ci/quality-ratchet.json ceilings.
# Usage:
#   ./scripts/code-quality.sh                # verify against .ci/quality-ratchet.json
#   ./scripts/code-quality.sh --update       # recompute ratchet ceilings (only tighten or intentionally update)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

UPDATE=0
if [[ "${1:-}" == "--update" ]]; then
  UPDATE=1
fi

python3 - "$ROOT" "$UPDATE" <<'PY'
import json
import pathlib
import re
import sys

root = pathlib.Path(sys.argv[1])
update = sys.argv[2] == "1"
ratchet_path = root / ".ci/quality-ratchet.json"

def strip_rust_test_module(src: str) -> str:
    # Strip trailing #[cfg(test)] mod tests { ... } blocks so production metrics ignore unit tests.
    m = re.search(r"^\s*#\[cfg\(test\)\]", src, re.M)
    return src[:m.start()] if m else src

def strip_c_style_comments(src: str) -> str:
    # Preserve newlines inside block comments so line numbers remain accurate for diagnostics.
    def _keep_newlines(match: re.Match[str]) -> str:
        return "\n" * match.group(0).count("\n")
    src = re.sub(r"/\*.*?\*/", _keep_newlines, src, flags=re.S)
    src = re.sub(r"//[^\n]*", "", src)
    return src

def find_line_matches(src: str, pattern: str, rel_path: str) -> list[str]:
    hits = []
    for match in re.finditer(pattern, src):
        line = src.count("\n", 0, match.start()) + 1
        hits.append(f"{rel_path}:{line}")
    return hits

boundary_errors: list[str] = []

# Boundary 1: taildrive-core Cargo.toml must never depend on server/DB/HTTP-server crates.
core_toml = (root / "crates/taildrive-core/Cargo.toml").read_text(encoding="utf-8")
for forbidden in ("axum", "rusqlite", "opendal", "taildrive-server"):
    if re.search(rf"^\s*{re.escape(forbidden)}\b", core_toml, re.M):
        boundary_errors.append(f"architectural boundary violation: taildrive-core depends on {forbidden}")

# Boundary 2: reader sync module must remain isolated from TailDrive's taildrive.db (crate::db).
reader_dir = root / "crates/taildrive-server/src/reader"
for rs_file in sorted(reader_dir.glob("*.rs")):
    if rs_file.name == "tests.rs":
        continue
    prod = strip_c_style_comments(strip_rust_test_module(rs_file.read_text(encoding="utf-8")))
    if re.search(r"\bcrate::db\b|\btaildrive\.db\b", prod):
        boundary_errors.append(
            f"architectural boundary violation: {rs_file.relative_to(root)} references taildrive.db / crate::db"
        )

# Boundary 3: zero unsafe code in workspace Rust source files + quality ratchet metrics.
prod_files = sorted(
    p for p in (root / "crates").glob("*/src/**/*.rs")
    if p.name not in ("tests.rs", "kani_proofs.rs")
)

metrics = {
    "rust_prod_unwrap_calls": 0,
    "rust_prod_panic_macros": 0,
    "rust_prod_allow_attrs": 0,
    "rust_prod_files_over_600_loc": 0,
    "rust_prod_max_file_loc": 0,
    "ts_prod_any_or_ignore": 0,
}

metric_locations: dict[str, list[str]] = {
    "rust_prod_unwrap_calls": [],
    "rust_prod_panic_macros": [],
    "rust_prod_allow_attrs": [],
    "rust_prod_files_over_600_loc": [],
    "rust_prod_max_file_loc": [],
    "ts_prod_any_or_ignore": [],
}

file_locs: list[tuple[int, str]] = []

for rs_file in prod_files:
    rel = str(rs_file.relative_to(root))
    raw = rs_file.read_text(encoding="utf-8")
    prod_raw = strip_rust_test_module(raw)
    prod = strip_c_style_comments(prod_raw)
    if re.search(r"\bunsafe\s*\{|\bunsafe\s+fn\b|\bunsafe\s+impl\b", prod):
        boundary_errors.append(f"memory safety violation: unsafe code in {rel}")
    loc = len(prod_raw.splitlines())
    file_locs.append((loc, rel))
    metrics["rust_prod_max_file_loc"] = max(metrics["rust_prod_max_file_loc"], loc)
    if loc > 600:
        metrics["rust_prod_files_over_600_loc"] += 1
        metric_locations["rust_prod_files_over_600_loc"].append(f"{rel} ({loc} LOC)")

    unwrap_hits = find_line_matches(prod, r"\.unwrap\s*\(", rel)
    panic_hits = find_line_matches(prod, r"\b(?:panic|todo|unimplemented)!\s*\(", rel)
    allow_hits = find_line_matches(prod, r"#\[allow\(", rel)

    metrics["rust_prod_unwrap_calls"] += len(unwrap_hits)
    metrics["rust_prod_panic_macros"] += len(panic_hits)
    metrics["rust_prod_allow_attrs"] += len(allow_hits)
    metric_locations["rust_prod_unwrap_calls"].extend(unwrap_hits)
    metric_locations["rust_prod_panic_macros"].extend(panic_hits)
    metric_locations["rust_prod_allow_attrs"].extend(allow_hits)

for loc, rel in sorted(file_locs, reverse=True)[:3]:
    metric_locations["rust_prod_max_file_loc"].append(f"{rel} ({loc} LOC)")

web_src = root / "web/src"
if web_src.is_dir():
    for ts_file in sorted(list(web_src.glob("**/*.ts")) + list(web_src.glob("**/*.tsx"))):
        if ".test." in ts_file.name:
            continue
        rel = str(ts_file.relative_to(root))
        text = ts_file.read_text(encoding="utf-8")
        ts_hits = find_line_matches(
            text,
            r":\s*any\b|\bas\s+any\b|@ts-ignore|@ts-expect-error|eslint-disable",
            rel,
        )
        metrics["ts_prod_any_or_ignore"] += len(ts_hits)
        metric_locations["ts_prod_any_or_ignore"].extend(ts_hits)

# Boundary 4: macOS standalone App Extensions (.appex) are sandboxed with zero network access
# and compiled standalone via swiftc without TailDriveFFI / TailDriveSyncKit.
for ext_dir in (
    "clients/macos/ThumbnailExtension",
    "clients/macos/PreviewExtension",
    "clients/macos/FinderSyncExtension",
):
    for swift_file in sorted((root / ext_dir).glob("*.swift")):
        rel = str(swift_file.relative_to(root))
        code = strip_c_style_comments(swift_file.read_text(encoding="utf-8"))
        for bad_import in ("TailDriveFFI", "TailDriveSyncKit", "Network"):
            if re.search(rf"^\s*import\s+{bad_import}\b", code, re.M):
                boundary_errors.append(
                    f"macOS sandbox/.appex violation: {rel} must not import {bad_import}"
                )
        if re.search(r"\bURLSession\b", code):
            boundary_errors.append(
                f"macOS sandbox/.appex violation: {rel} uses URLSession (extensions have no network entitlement)"
            )

# Boundary 5: Cross-platform ABI, UniFFI Kotlin patch, rustls-platform-verifier, and CARGO_TARGET_DIR parity.
cargo_lock = (root / "Cargo.lock").read_text(encoding="utf-8")
gradle_kts = (root / "clients/android/app/build.gradle.kts").read_text(encoding="utf-8")
m_lock = re.search(
    r'name\s*=\s*"rustls-platform-verifier-android"\s*\nversion\s*=\s*"([^"]+)"',
    cargo_lock,
)
m_gradle = re.search(
    r'org\.rustls:rustls-platform-verifier:([0-9A-Za-z._-]+)',
    gradle_kts,
)
if m_lock and m_gradle and m_lock.group(1) != m_gradle.group(1):
    boundary_errors.append(
        f"Android ABI parity violation: Cargo.lock rustls-platform-verifier-android={m_lock.group(1)} "
        f"!= clients/android/app/build.gradle.kts ({m_gradle.group(1)})"
    )

kotlin_ffi = root / "clients/android/app/src/main/java/com/taildrive/ffi/taildrive_ffi.kt"
if kotlin_ffi.is_file():
    kt_text = kotlin_ffi.read_text(encoding="utf-8")
    m_exc = re.search(
        r"^sealed class FfiException:.*?(?=^public object FfiConverterTypeFfiError)",
        kt_text,
        re.M | re.S,
    )
    if not m_exc or "override val `message`: kotlin.String" not in m_exc.group(0):
        boundary_errors.append(
            "UniFFI Kotlin binding violation: taildrive_ffi.kt is missing the FfiException "
            "`override val `message`` patch (regenerate via ./crates/taildrive-ffi/generate-bindings.sh)"
        )

for rel_target_user in (
    "clients/macos/Package.swift",
    "crates/taildrive-ffi/generate-bindings.sh",
    "scripts/package-server.sh",
    "clients/android/scripts/build-android-rust.sh",
):
    p = root / rel_target_user
    if p.is_file() and "CARGO_TARGET_DIR" not in p.read_text(encoding="utf-8"):
        boundary_errors.append(
            f"build cache parity violation: {rel_target_user} does not honor CARGO_TARGET_DIR"
        )

# Boundary 6: Core security, online-only delete safety, and Web UI fixture harness invariants.
auth_prod = strip_c_style_comments(
    strip_rust_test_module((root / "crates/taildrive-server/src/auth.rs").read_text(encoding="utf-8"))
)
if "ConnectInfo" not in auth_prod:
    boundary_errors.append("security invariant violation: crates/taildrive-server/src/auth.rs must verify ConnectInfo<SocketAddr>")
if re.search(r"x[-_]forwarded[-_]for", auth_prod, re.I):
    boundary_errors.append("security invariant violation: auth.rs production code must never inspect X-Forwarded-For")

web_api = (root / "web/src/lib/api.ts").read_text(encoding="utf-8")
if "X-TailDrive-Client-Capabilities" not in web_api or "sync-mode-v1" not in web_api:
    boundary_errors.append(
        "protocol invariant violation: web/src/lib/api.ts must declare X-TailDrive-Client-Capabilities: sync-mode-v1"
    )

fixture_path = root / "web/src/lib/uiFixture.ts"
app_tsx_path = root / "web/src/App.tsx"
if fixture_path.is_file() and app_tsx_path.is_file():
    fixture_text = fixture_path.read_text(encoding="utf-8")
    app_text = app_tsx_path.read_text(encoding="utf-8")
    for state in ("populated", "empty", "loading", "error", "offline", "extreme"):
        if f"'{state}'" not in fixture_text:
            boundary_errors.append(f"web UI fixture violation: web/src/lib/uiFixture.ts missing state '{state}'")
    if "__SET_UI_STATE__" not in app_text:
        boundary_errors.append("web UI fixture violation: web/src/App.tsx missing window.__SET_UI_STATE__ hook")

# Boundary 7: Agent rules budget & skill discovery hygiene.
max_rule_bytes = 20_000  # Safe headroom below Antigravity's 24,000-byte per-file cap
for rule_name in ("AGENTS.md", "GEMINI.md"):
    rule_file = root / rule_name
    if rule_file.is_file():
        size = rule_file.stat().st_size
        if size > max_rule_bytes:
            boundary_errors.append(
                f"agent rules budget violation: {rule_name} is {size} bytes (max {max_rule_bytes}; "
                "split subtree guidance into subdirectory rules or skills)"
            )

gemini_md = root / "GEMINI.md"
if gemini_md.is_file():
    gemini_text = gemini_md.read_text(encoding="utf-8")
    if re.search(r"@\[[^\]]*\]\([^)]*AGENTS\.md\)|^\s*@AGENTS\.md\b", gemini_text, re.M):
        boundary_errors.append(
            "agent rules hygiene violation: GEMINI.md must not @-include AGENTS.md (Antigravity auto-loads both)"
        )

agents_skill = root / ".agents/skills/formal-verify-taildrive/SKILL.md"
cursor_skill = root / ".cursor/skills/formal-verify-taildrive/SKILL.md"
if not agents_skill.exists():
    boundary_errors.append(
        "skill discovery violation: missing .agents/skills/formal-verify-taildrive/SKILL.md "
        "(symlink to ../../../.cursor/skills/formal-verify-taildrive/SKILL.md)"
    )
elif cursor_skill.exists() and agents_skill.resolve() != cursor_skill.resolve():
    boundary_errors.append(
        "skill drift violation: .agents/skills/formal-verify-taildrive/SKILL.md must resolve to "
        ".cursor/skills/formal-verify-taildrive/SKILL.md (single source of truth)"
    )

if update:
    ratchet_path.parent.mkdir(parents=True, exist_ok=True)
    payload = {
        "description": "Code quality ceilings for TailDrive. Values may tighten over time but CI blocks regressions.",
        "ceilings": metrics,
    }
    ratchet_path.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    print(f"Updated {ratchet_path.relative_to(root)}: {json.dumps(metrics)}")
    sys.exit(0)

if not ratchet_path.is_file():
    print(f"FAIL: missing {ratchet_path.relative_to(root)} (run with --update to initialize)", file=sys.stderr)
    sys.exit(1)

ceilings = json.loads(ratchet_path.read_text(encoding="utf-8"))["ceilings"]
ratchet_errors: list[str] = []
improvements: list[str] = []
for key, ceiling in ceilings.items():
    actual = metrics.get(key, 0)
    if actual > ceiling:
        locs = metric_locations.get(key, [])
        detail = f" -> {', '.join(locs[:10])}" if locs else ""
        if len(locs) > 10:
            detail += f" (+{len(locs) - 10} more)"
        ratchet_errors.append(f"{key}: actual={actual} exceeds ceiling={ceiling}{detail}")
    elif actual < ceiling:
        improvements.append(f"{key}: improved {ceiling} -> {actual} (tighten with ./scripts/code-quality.sh --update)")

if boundary_errors or ratchet_errors:
    print("Code quality & architectural fitness gate FAILED:", file=sys.stderr)
    for err in boundary_errors + ratchet_errors:
        print(f"  - {err}", file=sys.stderr)
    sys.exit(1)

print(
    "  [PASS] architectural boundaries "
    "(core/reader isolation, zero unsafe, .appex sandbox, ABI/CARGO_TARGET_DIR parity, "
    "auth/sync-mode/uiFixture invariants, rules budget & skill bridge)"
)
print(f"  [PASS] quality ratchet ceilings ({', '.join(f'{k}={v}/{ceilings[k]}' for k, v in metrics.items())})")
for imp in improvements:
    print(f"  [TIP]  {imp}")
PY
