"""Pure change routing shared by previews, verification and the topic map."""
import json
import os
import sys
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = json.loads((ROOT / "formal/manifest.json").read_text())
ANDROID = "clients/android"
MAC = "clients/macos"
SYNC = "fixtures/folder-sync.json"
ITEM = "fixtures/file-item.json"


@dataclass(frozen=True)
class Step:
    name: str
    argv: tuple
    cwd: str = "."
    counter: str = ""


def cargo(*args):
    return Step("Rust tests", ("cargo", "test", "--locked", *args), counter="rust")


def android(*filters):
    args = tuple(arg for name in filters for arg in ("--tests", "*" + name))
    return Step("Android JVM tests", ("gradle", "testDebugUnitTest", *args, "--no-daemon"),
                ANDROID, "android")


def swift(*filters):
    args = ("--filter", "|".join(filters)) if filters else ()
    return [Step("Swift prerequisites", ("./scripts/prepare-swift.sh",)),
            Step("Swift tests", ("swift", "test", *args), MAC, "swift")]


EXTENSIONS = Step("Swift extensions", ("./scripts/verify-macos-extensions.sh",))
WEB_SETUP = Step("Web dependencies", ("./scripts/setup-web.sh",))
WEB_BUILD = Step("Web build", ("npm", "run", "build"), "web")
UI = [Step("Chromium", ("./node_modules/.bin/playwright", "install", "--only-shell", "chromium"), "web"),
      Step("Web fixtures", ("npm", "run", "test:ui"), "web", "web")]
SERVER = Path(os.environ.get("CARGO_TARGET_DIR", ROOT / "target")) / "debug/taildrive-server"
WEB_SERVER = Step("Web app with server", ("node", "web/tests/embedding.mjs", str(SERVER)), counter="web")


def client_checks():
    # Invoked after G0 typechecking and extension verification on the same checkout.
    return [*swift(), Step("Vite bundle", ("./node_modules/.bin/vite", "build"), "web"),
            *UI, WEB_SERVER, android()]


def formal_inputs(model):
    return [*(model[k] for k in ("spec", "config", "deep_config", "canary_config")),
            *(canary["config"] for canary in model.get("extra_canaries", []))]


def verification(files, *, all_checks=False, staged=False):
    files = set(files)
    def touched(*prefixes):
        return all_checks or any(f.startswith(prefixes) for f in files)

    manifest = all_checks or "formal/manifest.json" in files
    sync = SYNC in files or touched("clients/android/app/src/main/java/com/taildrive/android/ThreeWaySyncPlanner.kt",
                                    "crates/taildrive-ffi/src/sync.rs")
    web = ITEM in files or touched("web/")
    native = touched("Cargo.", ".cargo/", "crates/taildrive-core/src/", "crates/taildrive-ffi/src/",
                     "crates/taildrive-core/Cargo.toml", "crates/taildrive-ffi/Cargo.toml",
                     "crates/taildrive-ffi/generate-bindings.sh")
    rust = sync or ITEM in files or touched("crates/", "Cargo.", ".cargo/")
    mac = sync or native or touched("clients/macos/Package.swift", "clients/macos/Sources/", "clients/macos/Tests/")
    extensions = touched("clients/macos/ThumbnailExtension/", "clients/macos/PreviewExtension/",
                         "clients/macos/FinderSyncExtension/",
                         "clients/macos/Sources/TailDriveSyncKit/FinderLink.swift", "scripts/taildrive-media-thumb.swift",
                         "scripts/package-macos.sh")
    mobile = native or sync or touched("clients/android/")
    static = rust or web or touched("td", "scripts/", ".ci/", ".github/", ".githooks/", ".agents/",
                                    "AGENTS.md", "GEMINI.md") or any(f.endswith(".sh") for f in files)

    steps = []
    if static:
        if not staged or web:
            steps.append(WEB_SETUP)
        args = ("--staged",) if staged else ()
        # One tsc pass. G0 owns the production build for web changes.
        steps.append(Step("Static + web build" if web else "Static analysis",
                          ("./scripts/static-analysis.sh", *args, *(("--web-build",) if web else ()))))
    if rust:
        steps.append(cargo("--workspace", "--no-fail-fast"))
    if extensions and (not static or staged or sys.platform != "darwin"):
        steps.append(EXTENSIONS)
    if mac:
        steps.extend(swift())
    if web:
        steps.extend(UI)
        if rust:  # Workspace tests build the debug server. Web-only checks stay standalone.
            steps.append(WEB_SERVER)
    if mobile:
        steps.append(android())
        if native or touched("clients/android/scripts/"):
            steps.append(Step("Android native library", ("./clients/android/scripts/build-android-rust.sh",)))
        steps.append(Step("Android APK", ("gradle", "assembleDebug", "--no-daemon"), ANDROID))

    models = []
    for model in MANIFEST["models"]:
        paths = {*model["covered_files"], *formal_inputs(model)}
        if manifest or paths & files or (sync and model["name"] == "TailDriveSync3Way"):
            models.append(model)
    proofs = [p for p in MANIFEST["kani_proofs"] if manifest or
              files.intersection([p["path"], *p["covered_files"]])]
    harness = any(files.intersection([h["path"], *h["covered_files"]])
                  for h in MANIFEST["code_harnesses"])
    if models or proofs or harness or touched("formal/", ".cursor/skills/formal-verify-taildrive/",
                                            ".agents/skills/formal-verify-taildrive/", "scripts/verify-harness-guard.sh"):
        steps.append(Step("Harness guard", ("./scripts/verify-harness-guard.sh",)))
        steps.append(Step("Formal drift", ("./scripts/check-formal-drift.sh", *(("--staged",) if staged else ()))))
    for model in models:
        name = model["name"]
        deep = ("--mode", "deep") if model["deep_config"] in files else ()
        steps.append(Step("TLC + canary " + name, ("./scripts/formal-verify.sh", "--model", name,
                          "--skip-code", "--skip-static", "--report-dir", ".formal-reports/" + name, *deep)))
    for proof in proofs:
        steps.append(Step("Kani " + proof["package"], ("cargo", "kani", "-p", proof["package"], "-j", "4", "--output-format", "terse")))
    return steps
