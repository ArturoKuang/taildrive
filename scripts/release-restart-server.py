#!/usr/bin/env python3
"""Restart the live server during a release and wait until it reports the new version.

Run by .github/workflows/release-main.yml before it publishes the server manifest
and the GitHub release. A non-zero exit stops the job, so neither is published.

The workflow log is public. Print only versions, release file names and pass or
fail: never run-server.sh, the health response, addresses or environment values.
Must run on the system Python (3.9).
"""
import argparse
import http.client
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

LABEL = "com.local.taildrive-server"
DEFAULT_PORT = 8787
# The old server may take 10 s to stop and the new one waits up to 20 s for the
# data lock, so this leaves a wide margin inside the step's 10 minute timeout.
DEFAULT_TIMEOUT = 90.0
VERSION_PATTERN = re.compile(r"\d+\.\d+\.\d+(-[0-9A-Za-z.+-]{1,48})?")
TARBALL_PATTERN = re.compile(r"taildrive-server-darwin-arm64-[0-9a-f]{7,40}\.tar\.gz")


def say(message):
    print(message, flush=True)


def read_text(path):
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None


def starts_with_exec(script):
    """Whether some command in the script replaces the shell with the server."""
    for line in script.replace("\\\n", " ").splitlines():
        if line.lstrip().startswith("#"):
            continue
        for command in re.split(r";|&&|\|\|", line):
            command = re.sub(r"^\s*(then|else|do|\{)\s+", "", command).strip()
            match = re.match(r"exec\s+(.+)", command)
            if not match:
                continue
            arguments = re.split(r"\s#", match.group(1))[0]
            # `exec >>log` and `exec 2>&1` only redirect the shell itself.
            if re.match(r"\d*[<>]|&>", arguments):
                continue
            if "taildrive-server" in arguments or "$" in arguments:
                return True
    return False


def loopback_address(env_file):
    """Loopback host and port for the TAILDRIVE_BIND in the server's env file."""
    text = read_text(env_file) or ""
    values = re.findall(r"^[ \t]*(?:export[ \t]+)?TAILDRIVE_BIND=(.*)$", text, re.MULTILINE)
    bind = values[-1].strip().strip("\"'") if values else ""
    host, _, port = bind.rpartition(":")
    if not port.isdigit() or not 0 < int(port) < 65536:
        return "127.0.0.1", DEFAULT_PORT
    return ("::1" if host.startswith("[") else "127.0.0.1"), int(port)


def check_health(address, expected, timeout):
    """Return None when healthy on the expected version, else why it is not."""
    # http.client ignores proxy settings and does not follow redirects.
    connection = http.client.HTTPConnection(*address, timeout=timeout)
    try:
        connection.request("GET", "/v1/health", headers={"Tailscale-User-Login": "verify@ts.net"})
        response = connection.getresponse()
        if response.status != 200:
            return f"HTTP {response.status}"
        body = json.loads(response.read(65536))
    except (OSError, http.client.HTTPException):
        return "no answer"
    except (ValueError, RecursionError):
        return "unreadable answer"
    finally:
        connection.close()
    if not isinstance(body, dict) or body.get("status") != "ok":
        return "unreadable answer"
    version = body.get("server_version")
    if version == expected:
        return None
    if isinstance(version, str) and VERSION_PATTERN.fullmatch(version):
        return f"still reporting version {version}"
    return "no usable version in the answer"


def wait_for_health(address, expected, timeout):
    deadline = time.monotonic() + timeout
    while True:
        remaining = deadline - time.monotonic()
        problem = check_health(address, expected, max(0.1, min(5.0, remaining)))
        remaining = deadline - time.monotonic()
        if problem is None or remaining <= 0:
            return problem
        time.sleep(min(1.0, remaining))


def previous_server(releases_dir):
    """Version and tarball name from the still-unreplaced server manifest."""
    try:
        manifest = json.loads(read_text(releases_dir / "manifest.json") or "")
        version = manifest["version"]
        name = manifest["artifacts"]["server-darwin-arm64"]["url"].rsplit("/", 1)[-1]
        if not (VERSION_PATTERN.fullmatch(version) and TARBALL_PATTERN.fullmatch(name)):
            return None
    except (ValueError, KeyError, TypeError, AttributeError, RecursionError):
        return None
    return (version, name) if (releases_dir / "artifacts" / name).is_file() else None


def report_failure(reason, expected, releases_dir):
    previous = previous_server(releases_dir)
    say(f"::error::Release failed: {reason}. This run published nothing to GitHub "
        "and did not update the server manifest.")
    say("""
State left behind:
  - REPLACED: ~/.local/bin/taildrive-server (and taildrive-media-thumb) and the web UI folder.
  - ADDED: the new files in ~/.taildrive/releases/artifacts.
  - UNCHANGED: the server's manifest.json and manifest.json.sig.
  - NOT PUBLISHED: the GitHub release, and the main-latest tag and manifest, so clients
    are not offered this build through GitHub.
  - The server may be down, and launchd may keep retrying the new binary.""")
    if previous is not None and previous[0] == expected:
        say("""
This is a re-run: the server manifest already names this version. Its files were just
replaced, so downloads of it from this server fail their checksum until a release
succeeds. An earlier run may also have published it to GitHub.""")
    say("\nNothing was rolled back. First read ~/.taildrive/logs/taildrive-server.err.log.")
    if previous is None or previous[0] == expected:
        say("No earlier server build was found on this Mac. To go back, download the server")
        say("archive from an earlier main-<number> GitHub release and use it as ARCHIVE below.")
        archive = "ARCHIVE"
    else:
        say(f"To go back to {previous[0]}, the last release in the server manifest:")
        shown = str(releases_dir / "artifacts" / previous[1])
        home = str(Path.home())
        archive = "~" + shown[len(home):] if shown.startswith(home + "/") else "ARCHIVE"
        if archive == "ARCHIVE":
            say(f"(ARCHIVE is {previous[1]} in the releases artifacts folder.)")
    say(f"""
  dir=$(mktemp -d) && tar -xzf {archive} -C "$dir"
  for name in taildrive-server taildrive-media-thumb; do
    [ -f "$dir/$name" ] || continue
    install -m 755 "$dir/$name" ~/.local/bin/".$name.rollback" &&
      mv ~/.local/bin/".$name.rollback" ~/.local/bin/"$name"
  done
  launchctl kickstart -k "gui/$(id -u)/{LABEL}"

For the web UI, replace the folder named by TAILDRIVE_WEB_DIR with "$dir/web-dist".
Then check /v1/health for the version.""")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--version", required=True)
    parser.add_argument("--env-file", required=True, type=Path)
    parser.add_argument("--releases-dir", required=True, type=Path)
    args = parser.parse_args(argv)
    # Overrides exist for tests, which must never reach the real launchctl.
    launchctl = os.environ.get("TAILDRIVE_LAUNCHCTL", "launchctl")
    timeout = float(os.environ.get("TAILDRIVE_HEALTH_TIMEOUT", DEFAULT_TIMEOUT))

    def run(*arguments):
        try:
            return subprocess.run([launchctl, *arguments], stdout=subprocess.DEVNULL,
                                  stderr=subprocess.DEVNULL, check=False).returncode == 0
        except OSError:
            return False

    target = f"gui/{os.getuid()}/{LABEL}"
    loaded = run("print", target)
    script = read_text(Path.home() / ".taildrive/run-server.sh")
    if script is not None and not starts_with_exec(script):
        say("::warning::run-server.sh does not start the server with exec, so launchd can "
            "start a new server before the old one has quit.")
    elif script is None and loaded:
        say("::warning::run-server.sh could not be read, so its use of exec was not checked.")

    if not loaded:
        say("::warning::The server LaunchAgent is not loaded. The server was NOT restarted "
            "or checked.")
        return 0
    if not run("kickstart", "-k", target):
        report_failure("launchctl could not restart the server", args.version, args.releases_dir)
        return 1
    problem = wait_for_health(loopback_address(args.env_file), args.version, timeout)
    if problem is not None:
        report_failure(f"the server was not healthy on version {args.version} after "
                       f"{timeout:g} s (last result: {problem})", args.version, args.releases_dir)
        return 1
    say(f"Server health check passed: version {args.version}.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
