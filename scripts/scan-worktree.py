"""Scan all tracked and local files, keeping untracked compiler output out of G0."""
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

# Do not use --exclude-standard. Ignored .env and other local files still need
# scanning. Git applies these exclusions to untracked paths only.
BUILDS = ("/target/", "/web/node_modules/", "/web/dist/", "/clients/android/.gradle/",
          "/clients/android/.kotlin/", "/clients/android/**/build/", "/clients/macos/.build/")


def scan():
    paths = subprocess.check_output(["git", "ls-files", "--cached", "--others", "-z",
                                     *("--exclude=" + path for path in BUILDS)])
    with tempfile.TemporaryDirectory(prefix="taildrive-scan-") as folder:
        for raw in paths.split(b"\0"):
            path = Path(os.fsdecode(raw))
            if not raw or path.is_symlink() or not path.is_file():
                continue
            target = Path(folder) / path
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, target)
        return subprocess.call(["gitleaks", "detect", "--no-git", "--source", folder,
                                "--no-banner", "--redact"])


if __name__ == "__main__":
    raise SystemExit(scan())
