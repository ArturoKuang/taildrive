#!/usr/bin/env python3
"""Restart the live server during a release and confirm it runs the new version.

Run by .github/workflows/release-main.yml before it publishes the server manifest
and the GitHub release. A non-zero exit stops the job, so neither is published:
nothing is released unless the server was restarted and stayed healthy.
--preflight runs only the checks that need no restart, before anything is replaced.

The workflow log is public. Print only versions, release file names and pass or
fail: never run-server.sh, the health response, addresses or environment values.
Must run on the system Python (3.9).
"""
import argparse
import calendar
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
# Good answers from one new listening process for this long. Longer than launchd's 10 s
# respawn throttle, so a restart loop does not pass.
DEFAULT_STABLE_PERIOD = 15.0
NOT_LOADED_STATUS = 113  # `launchctl print` of a service that is not loaded.
VERSION_PATTERN = re.compile(r"\d+\.\d+\.\d+-main\.\d+\+[0-9a-f]{7}")
TARBALL_PATTERN = re.compile(r"taildrive-server-darwin-arm64-[0-9a-f]{7}\.tar\.gz")
# Source the env file as the server's start script does, without printing from it.
READ_BIND = """[ ! -e "$1" ] && { printf ok; exit; }
[ -r "$1" ] && bash -n "$1" 2>/dev/null || exit 1
set -ae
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
    if (match.group(1) is not None) != (host.version == 6):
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


def agent_status(launchctl, target):
    """Exit status of `launchctl print`, or None if it could not run."""
    try:
        return subprocess.run([launchctl, "print", target], stdout=subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL, timeout=10, check=False).returncode
    except (OSError, subprocess.TimeoutExpired):
        return None


def listeners(port):
    """Pids of this user's processes listening on the port, or None if lsof failed."""
    lsof = os.environ.get("TAILDRIVE_LSOF", "/usr/sbin/lsof")
    try:
        result = subprocess.run([lsof, "-nP", "-w", f"-iTCP:{port}", "-sTCP:LISTEN", "-t"],
                                capture_output=True, text=True, timeout=10, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return None
    # lsof also exits 1 when nothing listens.
    return set(result.stdout.split()) if result.returncode in (0, 1) else None


def started_at(pid):
    """Second (UTC epoch) in which the process started, or None if unknown."""
    ps = os.environ.get("TAILDRIVE_PS", "/bin/ps")
    try:
        result = subprocess.run([ps, "-o", "lstart=", "-p", pid], capture_output=True, text=True,
                                timeout=10, check=False, env={"LC_ALL": "C", "TZ": "UTC"})
        # Not strptime: it expects day and month names in this process's LC_TIME.
        month, *numbers = re.fullmatch(r"\w{3} (\w{3}) +(\d+) (\d+):(\d+):(\d+) (\d{4})",
                                       result.stdout.strip()).groups()
        day, hour, minute, second, year = map(int, numbers)
        months = "Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split()
        return calendar.timegm((year, months.index(month) + 1, day, hour, minute, second))
    except (OSError, ValueError, AttributeError, subprocess.TimeoutExpired):
        return None  # AttributeError: the output was not a date.


def wait_for_restarted_server(issued, address, expected, stable, progress):
    """Return once one new listener has given good answers for `stable` seconds."""
    held = since = None
    while True:
        before = listeners(address[1])
        problem = check_health(address, expected)
        after = listeners(address[1])
        if problem is None:
            if not before or before != after or len(before) > 1:
                problem = "not exactly one process was listening on the server's port"
            else:
                started = started_at(next(iter(before)))
                if started is None:
                    problem = "the listening process's start time could not be read"
                elif started < issued:
                    problem = "the process from before the restart is still listening"
        if problem is not None:
            held = None
        else:
            if before != held:
                held, since = before, time.monotonic()
            if time.monotonic() - since >= stable:
                return
            problem = f"no one process stayed healthy for {stable:g} s"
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
    say(f"::error::Release failed: {reason}. This run published nothing.")
    replaced = "~/.local/bin/taildrive-server"
    if args.thumb_replaced == "yes":
        replaced += ", taildrive-media-thumb"
    if args.web_replaced == "yes":
        replaced += ", the web UI folder"
    say(f"""
State left behind:
  - REPLACED: {replaced}.
  - UNCHANGED: the server's releases folder (downloads, manifest.json and its signature).
  - NOT PUBLISHED by this run: the GitHub release and the main-latest tag and manifest.""")
    if restarted:
        say("  - The server may be down, and launchd may keep retrying the new binary.")
    else:
        say("  - The server was NOT restarted. A process still running is the old one; its")
        say("    next start uses the new binary. Fix the cause, then re-run this job.")
    say("\nNothing was rolled back. First read ~/.taildrive/logs/taildrive-server.err.log.")
    archive = "ARCHIVE"
    if previous is None:
        say("No earlier server build was found on this Mac. To go back, download the server")
        say("archive from an earlier main-<number> GitHub release and use it as ARCHIVE below.")
    else:
        say(f"To go back to {previous[0]}, the last release in the server manifest:")
        archive = f"~/.taildrive/releases/artifacts/{previous[1]}"
    # One chain: nothing restarts unless the server binary was really restored.
    say(f"""
  dir=$(mktemp -d) &&
  gzip -t {archive} &&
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

    status = agent_status(launchctl, target)
    address = loopback_address(args.env_file)
    running = listeners(address[1]) if address else None
    reason = None
    if status != 0:
        reason = ("the server LaunchAgent is not loaded" if status == NOT_LOADED_STATUS
                  else "the state of the server LaunchAgent could not be read")
    elif address is None:
        reason = "taildrive.env could not be read for a usable TAILDRIVE_BIND"
    elif running is None:
        reason = "lsof could not list what listens on the server's port"
    elif len(running) > 1:
        reason = "more than one process is listening on the server's port"
    if reason and args.preflight:
        say(f"::error::Release stopped before anything was changed: {reason}.")
    elif reason:
        report_failure(reason, args, restarted=False)
    if reason or args.preflight:
        return 1 if reason else 0
    script = read_text(Path.home() / ".taildrive/run-server.sh")
    if script is None:
        say("::warning::run-server.sh could not be read, so its use of exec was not checked.")
    elif not starts_with_exec(script):
        say("::warning::run-server.sh does not start the server with exec, so launchd can "
            "start a new server before the old one has quit.")
    def expire(signum, frame):
        raise DeadlineReached

    failure = None
    progress = {"last": "no answer"}
    signal.signal(signal.SIGALRM, expire)
    signal.setitimer(signal.ITIMER_REAL, timeout)
    try:
        # ps gives start times in whole seconds. Restarting just after a new second begins
        # means every process started in an earlier second is from before the restart.
        issued = int(time.time()) + 1
        while time.time() < issued:
            time.sleep(0.01)
        if subprocess.run([launchctl, "kickstart", "-k", target], stdout=subprocess.DEVNULL,
                          stderr=subprocess.DEVNULL, check=False).returncode != 0:
            failure = "launchctl could not restart the server"
        else:
            wait_for_restarted_server(issued, address, args.version, stable, progress)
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
    parser.add_argument("--preflight", action="store_true")
    parser.add_argument("--version")
    parser.add_argument("--env-file", required=True, type=Path)
    parser.add_argument("--releases-dir", type=Path)
    parser.add_argument("--thumb-replaced", choices=("yes", "no"), default="no")
    parser.add_argument("--web-replaced", choices=("yes", "no"), default="no")
    args = parser.parse_args(argv)
    if not args.preflight and not (args.version and args.releases_dir):
        parser.error("--version and --releases-dir are required")
    try:
        return restart_and_confirm(args)
    except Exception as error:  # A traceback would put private paths in a public log.
        reason = f"the check itself failed ({type(error).__name__})"
        if args.preflight:
            say(f"::error::Release stopped before anything was changed: {reason}.")
        else:
            report_failure(reason, args)
        return 1


if __name__ == "__main__":
    sys.exit(main())
