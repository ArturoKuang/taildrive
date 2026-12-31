#!/usr/bin/env python3
"""Restart the live server during a release and confirm it runs the new version.

Run by .github/workflows/release-main.yml before it publishes the server manifest
and the GitHub release. A non-zero exit stops the job, so neither is published:
nothing is released unless the server was restarted and stayed healthy.

The workflow log is public. Print only versions, release file names and pass or
fail: never run-server.sh, the health response, addresses or environment values.
Must run on the system Python (3.9).
"""
import argparse
import http.client
import ipaddress
import json
import os
import re
import signal
import subprocess
import sys
import time
from pathlib import Path

LABEL = "com.local.taildrive-server"
DEFAULT_PORT = 8787
# One limit for the restart and all checks. The old server may take 10 s to stop and
# the new one waits up to 20 s for the data lock; the step's timeout is 10 minutes.
DEFAULT_TIMEOUT = 90.0
# Good answers from one new process for this long. Longer than launchd's 10 s
# respawn throttle, so a restart loop does not pass.
DEFAULT_STABLE_PERIOD = 15.0
NOT_LOADED_STATUS = 113  # `launchctl print` of a service that is not loaded.
VERSION_PATTERN = re.compile(r"\d+\.\d+\.\d+-main\.\d+\+[0-9a-f]{7}")
TARBALL_PATTERN = re.compile(r"taildrive-server-darwin-arm64-[0-9a-f]{7}\.tar\.gz")
# Source the env file as the server's start script does, without printing from it.
READ_BIND = """[ ! -e "$1" ] && { printf ok; exit; }
[ -r "$1" ] && bash -n "$1" 2>/dev/null || exit 1
set -a
. "$1" >/dev/null 2>&1
printf 'ok%s' "${TAILDRIVE_BIND+=$TAILDRIVE_BIND}"
"""


class DeadlineReached(BaseException):
    """Not an Exception, so no handler for a failed request can swallow it."""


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
    """Loopback host and port for TAILDRIVE_BIND, or None if it cannot be used."""
    try:
        read = subprocess.run(
            ["bash", "-c", READ_BIND, "read-bind", str(env_file)], capture_output=True,
            text=True, timeout=10, check=False,
            env={"HOME": str(Path.home()), "PATH": "/usr/bin:/bin"}).stdout
    except (OSError, ValueError, subprocess.TimeoutExpired):
        return None
    if read == "ok":
        return "127.0.0.1", DEFAULT_PORT
    match = re.fullmatch(r"ok=(?:\[([0-9a-fA-F:.]+)\]|([0-9.]+)):([0-9]{1,5})", read)
    if not match or not 0 < int(match.group(3)) < 65536:
        return None
    try:
        host = ipaddress.ip_address(match.group(1) or match.group(2))
    except ValueError:
        return None
    if host.is_unspecified:
        return ("::1" if host.version == 6 else "127.0.0.1"), int(match.group(3))
    return (str(host), int(match.group(3))) if host.is_loopback else None


def check_health(address, expected, timeout=5.0):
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


def agent_state(launchctl, target):
    """Exit status of `launchctl print` (None if it could not run) and the agent's pid."""
    try:
        result = subprocess.run([launchctl, "print", target], capture_output=True,
                                text=True, errors="replace", timeout=10, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return None, None
    pid = re.search(r"^\s*pid = (\d+)$", result.stdout, re.MULTILINE)
    return result.returncode, pid.group(1) if pid else None


def wait_for_restarted_server(launchctl, target, old_pid, address, expected, stable, progress):
    """Return once one new process has given good answers for `stable` seconds."""
    held = since = None
    restarts = 0
    while True:
        pid = agent_state(launchctl, target)[1]
        problem = check_health(address, expected)
        if problem is None and pid is None:
            problem = "the LaunchAgent reports no running process"
        elif problem is None and pid == old_pid:
            problem = "the process from before the restart is still running"
        if problem is not None:
            held = None
        elif pid == held and time.monotonic() - since >= stable:
            return
        else:
            if pid != held:
                restarts += held is not None
                held, since = pid, time.monotonic()
            problem = ("the server process keeps being restarted" if restarts
                       else f"healthy, but not yet for {stable:g} s")
        progress["last"] = problem
        time.sleep(min(1.0, stable / 5))


def previous_server(releases_dir):
    """Version and tarball name from the still-unreplaced server manifest."""
    try:
        manifest = json.loads(read_text(releases_dir / "manifest.json") or "")
        version = manifest["version"]
        name = manifest["artifacts"]["server-darwin-arm64"]["url"].rsplit("/", 1)[-1]
        if not (VERSION_PATTERN.fullmatch(version) and TARBALL_PATTERN.fullmatch(name)):
            return None
        archive = releases_dir / "artifacts" / name
        if not (archive.is_file() and os.access(archive, os.R_OK)):
            return None
    except (OSError, ValueError, KeyError, TypeError, AttributeError, RecursionError):
        return None
    return version, name


def report_failure(reason, args, restarted=True):
    previous = previous_server(args.releases_dir)
    say(f"::error::Release failed: {reason}. This run published nothing to GitHub "
        "and did not update the server manifest.")
    replaced = "~/.local/bin/taildrive-server"
    if args.thumb_replaced == "yes":
        replaced += ", taildrive-media-thumb"
    if args.web_replaced == "yes":
        replaced += ", the web UI folder"
    say(f"""
State left behind:
  - REPLACED: {replaced}.
  - ADDED: the new files in ~/.taildrive/releases/artifacts.
  - UNCHANGED: the server's manifest.json and manifest.json.sig.
  - NOT PUBLISHED: the GitHub release, and the main-latest tag and manifest, so clients
    are not offered this build through GitHub.""")
    if restarted:
        say("  - The server may be down, and launchd may keep retrying the new binary.")
    else:
        say("  - The server was NOT restarted. A process still running is the old one; its")
        say("    next start uses the new binary. Fix the cause, then re-run this job.")
    if previous is not None and previous[0] == args.version:
        say("""
This is a re-run: the server manifest already names this version. Its files were just
replaced, so downloads of it from this server fail their checksum until a release
succeeds. An earlier run may also have published it to GitHub.""")
    say("\nNothing was rolled back. First read ~/.taildrive/logs/taildrive-server.err.log.")
    archive = "ARCHIVE"
    if previous is None or previous[0] == args.version:
        say("No earlier server build was found on this Mac. To go back, download the server")
        say("archive from an earlier main-<number> GitHub release and use it as ARCHIVE below.")
    else:
        say(f"To go back to {previous[0]}, the last release in the server manifest:")
        shown = str(args.releases_dir / "artifacts" / previous[1])
        home = str(Path.home())
        if shown.startswith(home + "/"):
            archive = "~" + shown[len(home):]
        else:
            say(f"(ARCHIVE is {previous[1]} in the releases artifacts folder.)")
    # One chain: nothing restarts unless the server binary was really restored.
    say(f"""
  dir=$(mktemp -d) &&
  tar -xzf {archive} -C "$dir" &&
  install -m 755 "$dir/taildrive-server" ~/.local/bin/.taildrive-server.rollback &&
  mv -f ~/.local/bin/.taildrive-server.rollback ~/.local/bin/taildrive-server &&
  {{
    [ ! -f "$dir/taildrive-media-thumb" ] ||
      {{ install -m 755 "$dir/taildrive-media-thumb" ~/.local/bin/.taildrive-media-thumb.rollback &&
        mv -f ~/.local/bin/.taildrive-media-thumb.rollback ~/.local/bin/taildrive-media-thumb; }} ||
      echo "The thumbnail helper was not restored."
    launchctl kickstart -k "gui/$(id -u)/{LABEL}"
  }} || echo "Going back did not finish. See the error above."
""")
    if args.web_replaced == "yes":
        say('For the web UI, replace the folder named by TAILDRIVE_WEB_DIR with "$dir/web-dist".')
    say("Then check /v1/health for the version.")


def restart_and_confirm(args):
    # Overrides exist for tests, which must never reach the real launchctl.
    launchctl = os.environ.get("TAILDRIVE_LAUNCHCTL", "launchctl")
    timeout = float(os.environ.get("TAILDRIVE_HEALTH_TIMEOUT", DEFAULT_TIMEOUT))
    stable = float(os.environ.get("TAILDRIVE_STABLE_PERIOD", DEFAULT_STABLE_PERIOD))
    target = f"gui/{os.getuid()}/{LABEL}"

    status, old_pid = agent_state(launchctl, target)
    if status != 0:
        reason = ("the server LaunchAgent is not loaded" if status == NOT_LOADED_STATUS
                  else "the state of the server LaunchAgent could not be read")
        report_failure(reason, args, restarted=False)
        return 1
    script = read_text(Path.home() / ".taildrive/run-server.sh")
    if script is None:
        say("::warning::run-server.sh could not be read, so its use of exec was not checked.")
    elif not starts_with_exec(script):
        say("::warning::run-server.sh does not start the server with exec, so launchd can "
            "start a new server before the old one has quit.")
    address = loopback_address(args.env_file)
    if address is None:
        report_failure("TAILDRIVE_BIND in taildrive.env could not be understood as a "
                       "loopback address and port", args, restarted=False)
        return 1

    def expire(signum, frame):
        raise DeadlineReached

    failure = None
    progress = {"last": "no answer"}
    signal.signal(signal.SIGALRM, expire)
    signal.setitimer(signal.ITIMER_REAL, timeout)
    try:
        if subprocess.run([launchctl, "kickstart", "-k", target], stdout=subprocess.DEVNULL,
                          stderr=subprocess.DEVNULL, check=False).returncode != 0:
            failure = "launchctl could not restart the server"
        else:
            wait_for_restarted_server(launchctl, target, old_pid, address, args.version,
                                      stable, progress)
    except DeadlineReached:
        failure = (f"the server was not healthy on version {args.version} within "
                   f"{timeout:g} s (last result: {progress['last']})")
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
    if failure:
        report_failure(failure, args)
        return 1
    say(f"Server health check passed: version {args.version}.")
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--version", required=True)
    parser.add_argument("--env-file", required=True, type=Path)
    parser.add_argument("--releases-dir", required=True, type=Path)
    parser.add_argument("--thumb-replaced", choices=("yes", "no"), default="no")
    parser.add_argument("--web-replaced", choices=("yes", "no"), default="no")
    args = parser.parse_args(argv)
    try:
        return restart_and_confirm(args)
    except Exception as error:  # A traceback would put private paths in a public log.
        report_failure(f"the check itself failed ({type(error).__name__})", args)
        return 1


if __name__ == "__main__":
    sys.exit(main())
