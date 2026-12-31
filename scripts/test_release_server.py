"""Release restart and health check, against a stub launchctl and a throwaway server."""
import importlib.util
import json
import locale
import os
import re
import signal
import socket
import subprocess
import sys
import tarfile
import tempfile
import textwrap
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "scripts/release-restart-server.py"
NEW = "0.1.0-main.74+436e2c2"
OLD = "0.1.0-main.73+aaaaaaa"
OLD_TARBALL = "taildrive-server-darwin-arm64-aaaaaaa.tar.gz"
PRIVATE = "private-host.example.ts.net"


def health(version):
    return 200, json.dumps({"status": "ok", "server_version": version, "node": PRIVATE})


class Server:
    """Loopback server on a free port that starts listening after `delay` seconds.

    Each request gets the next answer and the last one repeats. None drops the
    connection; "drip" sends a good answer a byte at a time.
    """

    def __init__(self, answers, delay=0.0, latency=0.0):
        self.requests = []
        self.times = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                outer.requests.append((self.path, self.headers["Tailscale-User-Login"]))
                outer.times.append(time.monotonic())
                answer = answers[min(len(outer.requests), len(answers)) - 1]
                outer.stopped.wait(latency)
                if answer is None:
                    return
                drip = answer == "drip"
                status, body = health(NEW) if drip else answer
                self.send_response(status)
                self.end_headers()
                try:
                    if not drip:
                        self.wfile.write(body.encode())
                        return
                    for byte in body.encode():
                        if outer.stopped.wait(0.2):
                            return
                        self.wfile.write(bytes([byte]))
                except OSError:
                    pass  # The check gave up on us.

            def log_message(self, *args):
                pass

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler, bind_and_activate=False)
        self.httpd.daemon_threads = True
        self.httpd.block_on_close = False
        self.httpd.server_bind()  # Bound but not listening: connections are refused.
        self.port = self.httpd.server_address[1]
        self.stopped = threading.Event()
        self.lock = threading.Lock()
        self.serving = None
        self.starter = None
        if delay == 0:
            self.start()
        elif delay is not None:
            self.starter = threading.Thread(target=self.start_after, args=(delay,), daemon=True)
            self.starter.start()

    def start(self):
        with self.lock:
            if self.stopped.is_set():
                return
            self.httpd.server_activate()
            self.serving = threading.Thread(
                target=self.httpd.serve_forever, args=(0.05,), daemon=True)
            self.serving.start()

    def start_after(self, delay):
        if not self.stopped.wait(delay):
            self.start()

    def close(self):
        with self.lock:
            self.stopped.set()
        if self.starter:
            self.starter.join(5)
        if self.serving:
            # Safe even if serve_forever has not been scheduled yet: it then exits at once.
            self.httpd.shutdown()
            self.serving.join(5)
        self.httpd.server_close()


# The `pid =` line stands for the launchd wrapper: it changes even if the listener does not.
STUB_LAUNCHCTL = r'''#!/bin/sh
echo "$*" >> "$STUB_CALLS"
case "$1" in
print)
  [ -z "$STUB_PRINT_STATUS" ] || exit "$STUB_PRINT_STATUS"
  if [ -f "$STUB_CALLS.restarted" ]; then echo "	pid = 200"; else echo "	pid = 100"; fi ;;
kickstart)
  [ "$STUB_FAIL" != kickstart ] || exit 1
  : > "$STUB_CALLS.restarted"
  [ -z "$STUB_RESTART" ] || /bin/sh "$STUB_RESTART" ;;
esac
'''

# Listener pids: 100 before the restart, then STUB_NEW_PID.
STUB_LSOF = r'''#!/bin/sh
if [ ! -f "$STUB_CALLS.restarted" ]; then printf '%s\n' ${STUB_OLD_PID-100}; exit; fi
echo x >> "$STUB_CALLS.lsof"
n=$(wc -l < "$STUB_CALLS.lsof" | tr -d ' ')
case "${STUB_NEW_PID-200}" in
loop) echo $(((n + 1) / 2 + 500)) ;;  # A new one for every answer.
swap) echo $((n + 500)) ;;            # A new one during every answer.
*) printf '%s\n' ${STUB_NEW_PID-200} ;;
esac
'''

# Start times for the stub pids: 100 is long-running, any other started just now.
STUB_PS = r'''#!/bin/sh
PATH=/usr/bin:/bin
[ "$4" != 100 ] || { echo "Thu Jan  1 00:00:00 1970"; exit; }
LC_ALL=C TZ=UTC date "+%a %b %e %T %Y"
'''


class ReleaseServer(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        self.config = self.home / ".taildrive"
        self.releases = self.config / "releases"
        (self.releases / "artifacts").mkdir(parents=True)
        (self.releases / "artifacts" / OLD_TARBALL).write_bytes(b"old")
        self.old_manifest = json.dumps({"version": OLD, "artifacts": {"server-darwin-arm64": {
            "url": "/v1/updates/artifacts/" + OLD_TARBALL}}})
        (self.releases / "manifest.json").write_text(self.old_manifest)
        self.run_server("#!/bin/sh\nexec \"$HOME/.local/bin/taildrive-server\"\n")
        self.calls = self.home / "launchctl.calls"
        self.launchctl = self.home / "launchctl-stub"
        self.launchctl.write_text(STUB_LAUNCHCTL)
        self.launchctl.chmod(0o755)
        self.lsof = self.home / "lsof-stub"
        self.lsof.write_text(STUB_LSOF)
        self.lsof.chmod(0o755)
        self.ps = self.home / "ps-stub"
        self.ps.write_text(STUB_PS)
        self.ps.chmod(0o755)

    def run_server(self, text):
        (self.config / "run-server.sh").write_text(text)

    def server(self, answers, **options):
        server = Server(answers, **options)
        self.addCleanup(server.close)
        (self.config / "taildrive.env").write_text(f"TAILDRIVE_BIND=127.0.0.1:{server.port}\n")
        return server

    def environment(self, timeout=3.0, stable=0.5, **stub):
        return {"HOME": str(self.home), "PATH": "/usr/bin:/bin", "STUB_CALLS": str(self.calls),
                "TAILDRIVE_LAUNCHCTL": str(self.launchctl),
                "TAILDRIVE_LSOF": str(self.lsof), "TAILDRIVE_PS": str(self.ps),
                "TAILDRIVE_HEALTH_TIMEOUT": str(timeout),
                "TAILDRIVE_STABLE_PERIOD": str(stable), **stub}

    def check(self, *arguments, **kwargs):
        for suffix in (".restarted", ".lsof"):
            Path(str(self.calls) + suffix).unlink(missing_ok=True)
        result = subprocess.run(
            [sys.executable, str(SCRIPT), "--version", NEW,
             "--env-file", str(self.config / "taildrive.env"),
             "--releases-dir", str(self.releases), *arguments],
            env=self.environment(**kwargs), capture_output=True, text=True, timeout=30)
        output = result.stdout + result.stderr
        self.assertNotIn(PRIVATE, output)
        self.assertNotIn(str(self.home), output)
        self.assertNotIn("127.0.0.1", output)
        self.assertNotIn("Traceback", output)
        return result.returncode, output

    def test_healthy_at_once_and_after_a_delay(self):
        for answers, delay in (([health(NEW)], 0), ([(503, ""), health(OLD), health(NEW)], 1.0)):
            with self.subTest(delay=delay):
                server = self.server(answers, delay=delay)
                code, output = self.check(timeout=30)
                self.assertEqual(code, 0, output)
                self.assertIn("health check passed", output)
                self.assertNotIn("::warning::", output)
                self.assertEqual(set(server.requests), {("/v1/health", "verify@ts.net")})
        self.assertIn("kickstart -k gui/", self.calls.read_text())

    def assert_failure(self, reason):
        code, output = self.check()
        self.assertEqual(code, 1, output)
        self.assertIn("::error::", output)
        self.assertIn("This run published nothing", output)
        self.assertIn("UNCHANGED: the server's releases folder", output)
        self.assertIn("last result: " + reason, output)
        self.assertIn(f"To go back to {OLD}", output)
        self.assertIn("~/.taildrive/releases/artifacts/" + OLD_TARBALL, output)

    def test_unhealthy_answers(self):
        for answers, options, reason in (
            ([], {"delay": None}, "no answer"),
            ([health(OLD)], {"latency": 0.25}, "still reporting version " + OLD),
            ([health(NEW), None], {}, "no answer"),  # One good answer is not enough.
            ([(200, "<html>" + PRIVATE)], {}, "unreadable answer"),
            ([(200, json.dumps([PRIVATE]))], {}, "unreadable answer"),
            ([health(PRIVATE + "\n::error::x")], {}, "no usable version"),
            ([health("1.2.3-" + PRIVATE)], {}, "no usable version"),
            ([(401, PRIVATE)], {}, "HTTP 401"),
        ):
            with self.subTest(reason=reason, answers=answers):
                self.server(answers, **options)
                self.assert_failure(reason)

    def test_restart_failure(self):
        self.server([health(NEW)])
        code, output = self.check(STUB_FAIL="kickstart")
        self.assertEqual(code, 1, output)
        self.assertIn("could not restart", output)

    def test_stable_period_starts_again_after_a_failure(self):
        server = self.server([health(NEW), (503, ""), health(NEW)])
        code, output = self.check(timeout=30, stable=2.0)
        self.assertEqual(code, 0, output)
        self.assertGreaterEqual(time.monotonic() - server.times[1], 2.0)

    def test_answer_must_come_from_one_new_listener(self):
        for pid, reason in (("100", "from before the restart is still listening"),
                            ("", "not exactly one process"),
                            ("swap", "not exactly one process"),
                            ("200 300", "not exactly one process"),
                            ("loop", "no one process stayed healthy")):
            with self.subTest(pid=pid):
                self.server([health(NEW)])
                code, output = self.check(STUB_NEW_PID=pid)
                self.assertEqual(code, 1, output)
                self.assertIn(reason, output)
        self.server([health(NEW)])
        code, output = self.check(TAILDRIVE_PS=str(self.home / "no-ps"))
        self.assertEqual(code, 1, output)
        self.assertIn("start time could not be read", output)

    def test_replaced_listener_passes_with_and_without_exec(self):
        source = self.home / "listener.py"
        source.write_text(
            "import http.server, os, signal, sys, time\n"
            "signal.alarm(60)\n"
            "class H(http.server.BaseHTTPRequestHandler):\n"
            "    def do_GET(self):\n"
            "        self.send_response(200)\n"
            "        self.end_headers()\n"
            f"        self.wfile.write({health(NEW)[1].encode()!r})\n"
            "    def log_message(self, *args):\n"
            "        pass\n"
            "open(sys.argv[2], 'w').write(str(os.getpid()))\n"
            "while len(sys.argv) > 3 and not os.path.exists(sys.argv[3]):\n"
            "    time.sleep(0.05)\n"
            "server = http.server.HTTPServer(('127.0.0.1', int(sys.argv[1])), H)\n"
            "server.serve_forever()\n")
        pid_file = self.home / "listener.pid"
        wrapper = self.home / "wrapper.sh"
        go = self.home / "go"
        blind = self.home / "lsof-blind-before-restart"
        blind.write_text('#!/bin/sh\n[ -f "$STUB_CALLS.restarted" ] || exit 1\n'
                         'exec /usr/sbin/lsof "$@"\n')
        blind.chmod(0o755)
        restart = self.home / "restart.sh"

        def stop():
            if pid_file.exists() and pid_file.read_text():
                try:
                    os.kill(int(pid_file.read_text()), signal.SIGKILL)
                except ProcessLookupError:
                    pass
            pid_file.unlink(missing_ok=True)

        self.addCleanup(stop)
        # "; true" keeps the shell. In the last three the old process survives the restart:
        # plainly, with lsof missing it beforehand, and listening only afterwards.
        for prefix, suffix, case in (("exec ", "", "replaced"), ("", "; true", "replaced"),
                                     ("", "; true", "survives"), ("exec ", "", "unseen"),
                                     ("exec ", "", "listens late")):
            replaced = case == "replaced"
            with self.subTest(exec=bool(prefix), case=case):
                stop()
                go.unlink(missing_ok=True)
                with socket.socket() as probe:
                    probe.bind(("127.0.0.1", 0))
                    port = probe.getsockname()[1]
                (self.config / "taildrive.env").write_text(f"TAILDRIVE_BIND=127.0.0.1:{port}\n")
                wrapper.write_text(
                    f'{prefix}"{sys.executable}" "{source}" {port} "{pid_file}"'
                    + (f' "{go}"' if case == "listens late" else "") + f'{suffix}\n')
                restart.write_text(f'kill -9 $(cat "{pid_file}")\n'
                                   f'/bin/sh "{wrapper}" >/dev/null 2>&1 &\n' if replaced
                                   else f': > "{go}"\n')
                subprocess.Popen(["/bin/sh", str(wrapper)])
                deadline = time.monotonic() + 20
                while not pid_file.exists() and time.monotonic() < deadline:
                    time.sleep(0.05)
                old = pid_file.read_text()
                code, output = self.check(timeout=20 if replaced else 3,
                                          TAILDRIVE_LSOF=(str(blind) if case == "unseen"
                                                          else "/usr/sbin/lsof"),
                                          TAILDRIVE_PS="/bin/ps",
                                          STUB_RESTART=str(restart))
                self.assertEqual(code, 0 if replaced else 1, output)
                self.assertEqual(pid_file.read_text() != old, replaced)

    def test_preflight_runs_the_checks_without_restarting(self):
        self.server([health(NEW)])
        for stub, reason in (({}, None),
                             ({"STUB_PRINT_STATUS": "113"}, "is not loaded"),
                             ({"STUB_OLD_PID": "100 101"}, "more than one process"),
                             ({"TAILDRIVE_LSOF": str(self.home / "none")}, "lsof could not")):
            with self.subTest(stub=stub):
                code, output = self.check("--preflight", **stub)
                self.assertEqual(code, 1 if reason else 0, output)
                if reason:
                    self.assertIn("before anything was changed", output)
                    self.assertIn(reason, output)
        self.assertNotIn("kickstart", self.calls.read_text())

    def test_agent_not_loaded_or_unreadable_fails(self):
        missing = str(self.home / "no-launchctl")
        for stub, reason in (({"STUB_PRINT_STATUS": "113"}, "is not loaded"),
                             ({"STUB_PRINT_STATUS": "1"}, "could not be read"),
                             ({"TAILDRIVE_LAUNCHCTL": missing}, "could not be read")):
            with self.subTest(stub=stub):
                server = self.server([health(NEW)])
                code, output = self.check(**stub)
                self.assertEqual(code, 1, output)
                self.assertIn(reason, output)
                self.assertIn("NOT restarted", output)
                self.assertEqual(server.requests, [])
        self.assertNotIn("kickstart", self.calls.read_text())

    def test_one_deadline_covers_slow_answers_and_the_stable_period(self):
        for answer, stable in (("drip", 0.5), (health(NEW), 30)):
            with self.subTest(stable=stable):
                self.server([answer])
                started = time.monotonic()
                code, output = self.check(stable=stable)
                self.assertEqual(code, 1, output)
                self.assertLess(time.monotonic() - started, 10)

    def test_start_time_is_read_under_another_locale(self):
        spec = importlib.util.spec_from_file_location("release_restart_server", SCRIPT)
        script = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(script)
        self.addCleanup(locale.setlocale, locale.LC_TIME, locale.setlocale(locale.LC_TIME))
        locale.setlocale(locale.LC_TIME, "fr_FR.UTF-8")
        with patch.dict(os.environ, TAILDRIVE_PS=str(self.ps)):
            self.assertEqual(script.started_at("100"), 0)  # Thu Jan 1 1970

    def test_bind_value(self):
        spec = importlib.util.spec_from_file_location("release_restart_server", SCRIPT)
        script = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(script)
        env_file = self.config / "taildrive.env"
        for text, address in (
            ("", ("127.0.0.1", 8787)),
            ("TAILDRIVE_BIND=127.0.0.1:9000 # tailscale serve", ("127.0.0.1", 9000)),
            ('export TAILDRIVE_BIND="127.0.0.2:9000"', ("127.0.0.2", 9000)),
            ("PORT=9001\nTAILDRIVE_BIND=0.0.0.0:$PORT", ("127.0.0.1", 9001)),
            ("TAILDRIVE_BIND='[::]:9000'", ("::1", 9000)),
            ("TAILDRIVE_BIND=", None),
            (f"TAILDRIVE_BIND={PRIVATE}:9000", None),
            ("TAILDRIVE_BIND=100.64.0.7:9000", None),
            ("TAILDRIVE_BIND=127.0.0.1", None),
            ("TAILDRIVE_BIND='[127.0.0.1]:9000'", None),
            ("TAILDRIVE_BIND='unclosed", None),
            ("TAILDRIVE_BIND=127.0.0.1:9000\nfalse", None),
            ("no-such-command\nTAILDRIVE_BIND=127.0.0.1:9000", None),
            ("return 1\nTAILDRIVE_BIND=127.0.0.1:9000", None),
        ):
            with self.subTest(text=text):
                env_file.write_text(text + "\n")
                self.assertEqual(script.loopback_address(env_file), address)
        env_file.write_text(f"TAILDRIVE_BIND={PRIVATE}:9000\n")
        code, output = self.check()  # check() asserts that the value is not printed.
        self.assertEqual(code, 1, output)
        self.assertIn("usable TAILDRIVE_BIND", output)

    def test_no_usable_earlier_build_keeps_the_recovery_text(self):
        self.server([], delay=None)
        artifacts = self.releases / "artifacts"
        self.addCleanup(artifacts.chmod, 0o755)
        for manifest, mode in (("not json", 0o755), (self.old_manifest, 0)):
            with self.subTest(mode=mode):
                (self.releases / "manifest.json").write_text(manifest)
                artifacts.chmod(mode)
                code, output = self.check(timeout=0.5)
                self.assertEqual(code, 1, output)
                self.assertIn("No earlier server build", output)
                self.assertIn("launchctl kickstart", output)

    def test_names_only_what_was_replaced(self):
        self.server([], delay=None)
        code, output = self.check("--thumb-replaced=no", "--web-replaced=no")
        self.assertNotIn("thumb", output.split("REPLACED:")[1].split("UNCHANGED:")[0])
        self.assertNotIn("web UI", output)
        code, output = self.check("--thumb-replaced=yes", "--web-replaced=yes")
        replaced = output.split("REPLACED:")[1].split("UNCHANGED:")[0]
        self.assertIn("taildrive-media-thumb", replaced)
        self.assertIn("web UI", replaced)

    def recovery_commands(self):
        self.server([], delay=None)
        code, output = self.check(timeout=0.5)
        lines = output.splitlines()
        start = next(i for i, line in enumerate(lines) if line.startswith("  dir="))
        end = lines.index("", start)
        return "\n".join(lines[start:end])

    def test_recovery_commands_restart_only_after_restoring_the_server(self):
        commands = self.recovery_commands()
        bin_dir = self.home / ".local/bin"
        bin_dir.mkdir(parents=True)
        source = self.home / "source"
        source.mkdir()
        (source / "taildrive-server").write_text("old server")
        (source / "taildrive-media-thumb").write_text("old thumb")
        (source / "other").write_text("no server here")
        archive = self.releases / "artifacts" / OLD_TARBALL
        restarts = self.home / "restarts"
        # A shell function wins over PATH, so this never reaches the real launchctl.
        stub = f'launchctl() {{ echo "$*" >> "{restarts}"; }}\n'
        for shell in (["bash", "-c"], ["zsh", "-f", "-c"]):
            for case in ("good", "missing", "damaged", "bad checksum", "no server",
                         "install fails"):
                with self.subTest(shell=shell[0], case=case):
                    restarts.unlink(missing_ok=True)
                    bin_dir.chmod(0o755)
                    (bin_dir / "taildrive-server").write_text("new server")
                    archive.unlink(missing_ok=True)
                    if case == "damaged":
                        archive.write_bytes(b"not an archive")
                    elif case != "missing":
                        with tarfile.open(archive, "w:gz") as tar:
                            names = ["other"] if case == "no server" else [
                                "taildrive-server", "taildrive-media-thumb"]
                            for name in names:
                                tar.add(source / name, arcname=name)
                    if case == "bad checksum":  # tar alone extracts this and exits 0.
                        data = bytearray(archive.read_bytes())
                        data[-8] ^= 1
                        archive.write_bytes(data)
                    if case == "install fails":
                        bin_dir.chmod(0o555)
                    result = subprocess.run(
                        [*shell, stub + commands], env={"HOME": str(self.home),
                        "PATH": "/usr/bin:/bin"}, capture_output=True, text=True, timeout=30)
                    bin_dir.chmod(0o755)
                    restored = case == "good"
                    self.assertEqual(restarts.exists(), restored, result.stdout + result.stderr)
                    self.assertEqual((bin_dir / "taildrive-server").read_text(),
                                     "old server" if restored else "new server")
                    if restored:
                        self.assertEqual(
                            (bin_dir / "taildrive-media-thumb").read_text(), "old thumb")

    def test_exec_warning(self):
        self.server([health(NEW)])
        for script, warns in (
            ('exec "$HOME/.local/bin/taildrive-server"', False),
            ('. ./env\nexec env A=1 \\\n  /x/taildrive-server', False),
            ('[ -x "$BIN" ] && exec "$BIN"', False),
            ('/x/taildrive-server # secret-marker', True),
            ('exec >>"$LOG" 2>&1\n/x/taildrive-server', True),
            ('# exec /x/taildrive-server\n/x/taildrive-server', True),
        ):
            with self.subTest(script=script):
                self.run_server(script + "\n")
                code, output = self.check()
                self.assertEqual(code, 0, output)
                self.assertEqual("does not start the server with exec" in output, warns, output)
                self.assertNotIn("secret-marker", output)

    def test_order_of_the_release_steps(self):
        workflow = (ROOT / ".github/workflows/release-main.yml").read_text()
        self.assertIn("\npermissions:\n  contents: write\n", workflow)  # To see drafts.
        steps = workflow.split("\n      - name: ")
        names = [step.splitlines()[0] for step in steps]
        check = names.index("Check that nothing blocks this release")
        server = next(i for i, name in enumerate(names)
                      if name.startswith("Auto-update TailDrive server"))
        publishing = [i for i, step in enumerate(steps)
                      if re.search(r"gh release (create|upload|edit|delete)|git push", step)]
        self.assertEqual(check + 1, server)
        self.assertGreater(min(publishing), server)
        # A condition or ignored error would let a later step run after a failed one.
        for step in steps[check:]:
            self.assertNotRegex(step, r"(?m)^        (if|continue-on-error):")

    def test_preflight_step_stops_on_a_blocking_draft(self):
        stubs = self.home / "stubs"
        stubs.mkdir()
        (stubs / "gh").write_text(
            '#!/bin/sh\n[ "$1 $2 $3" = "api --paginate repos/o/r/releases" ] || exit 9\n'
            '[ -z "$STUB_LIST_FAILS" ] || exit 1\nprintf "%s" "$STUB_DRAFTS"\n')
        (stubs / "gh").chmod(0o755)
        self.server([health(NEW)])
        env = dict(self.environment(), PATH=f"{stubs}:/usr/bin:/bin", TAG="main-74",
                   GITHUB_REPOSITORY="o/r")
        step = self.release_step("Check that nothing blocks this release")
        for stub, message in (
            ({}, None),
            ({"STUB_DRAFTS": "main-73\nmain-740\n"}, None),
            ({"STUB_DRAFTS": "main-73\nmain-74\n"}, "draft release for main-74 exists"),
            ({"STUB_DRAFTS": "main-latest\n"}, "draft release for main-latest exists"),
            ({"STUB_LIST_FAILS": "1"}, "could not be listed"),
            ({"STUB_PRINT_STATUS": "113"}, "is not loaded"),
        ):
            with self.subTest(stub=stub):
                result = subprocess.run(["bash", "-e", "-c", step], cwd=ROOT, text=True,
                                        env=dict(env, **stub), capture_output=True, timeout=60)
                output = result.stdout + result.stderr
                self.assertEqual(result.returncode == 0, message is None, output)
                self.assertIn(message or "", output)

    def release_step(self, name="Auto-update TailDrive server"):
        workflow = (ROOT / ".github/workflows/release-main.yml").read_text()
        step = workflow.split("- name: " + name, 1)[1]
        block = []
        for line in step.split("run: |\n", 1)[1].splitlines(keepends=True):
            if line.strip() and not line.startswith(" " * 10):
                break
            block.append(line)
        return textwrap.dedent("".join(block))

    def release_fixture(self):
        release = self.home / "release"
        (release / "web-dist").mkdir(parents=True)
        binary = release / "taildrive-server"
        binary.write_text("#!/bin/sh\necho stub\n")
        with tarfile.open(release / "taildrive-server-darwin-arm64-436e2c2.tar.gz", "w:gz") as tar:
            tar.add(binary, arcname="taildrive-server")
            tar.add(release / "web-dist", arcname="web-dist")
        (release / "server-manifest.json").write_text("new manifest")
        (release / "server-manifest.json.sig").write_text("new signature")
        return dict(self.environment(), RELEASE_DIR=str(release), SHORT_SHA="436e2c2",
                    VERSION=NEW, PATH=os.environ["PATH"])

    def run_release_step(self, env, web):
        Path(str(self.calls) + ".restarted").unlink(missing_ok=True)
        self.server([health(NEW)])
        with (self.config / "taildrive.env").open("a") as env_file:
            env_file.write(f"TAILDRIVE_WEB_DIR={web}\n")
        result = subprocess.run(["bash", "-e", "-c", self.release_step()], cwd=ROOT, env=env,
                                capture_output=True, text=True, timeout=60)
        output = result.stdout + result.stderr
        self.assertNotIn("private", output.replace(PRIVATE, ""))
        self.assertNotIn(str(self.home), output)
        return result.returncode, output

    def test_failed_web_copy_names_no_path(self):
        env = self.release_fixture()
        locked = self.home / "private-parent"
        locked.mkdir(mode=0o555)
        self.addCleanup(locked.chmod, 0o755)
        code, output = self.run_release_step(env, locked / "private-web-folder")
        self.assertNotEqual(code, 0)
        self.assertIn("::error::Failed to install the web UI.", output)

    def test_failed_cleanup_is_a_warning_that_names_no_file(self):
        env = self.release_fixture()
        artifacts = self.releases / "artifacts"
        stuck = artifacts / "TailDrive-macos-arm64-private-name"
        stuck.mkdir()  # unlink() cannot remove a folder.
        os.utime(stuck, (0, 0))
        for number in range(5):
            (artifacts / f"TailDrive-macos-arm64-{number}").write_text("newer")
        code, output = self.run_release_step(env, self.home / "private-web-folder")
        self.assertEqual(code, 0, output)
        self.assertIn("::warning::Old release files could not be cleaned up.", output)

    def test_failed_download_copy_says_what_state_it_leaves(self):
        env = self.release_fixture()
        artifacts = self.releases / "artifacts"
        artifacts.chmod(0o555)
        self.addCleanup(artifacts.chmod, 0o755)
        code, output = self.run_release_step(env, self.home / "private-web-folder")
        self.assertNotEqual(code, 0)
        self.assertIn("health check passed", output)
        for text in ("::error::Failed to copy the downloads.", "running and healthy",
                     "may not match", "GitHub was not updated", "Re-running this same job"):
            self.assertIn(text, output)
        self.assertEqual((self.releases / "manifest.json").read_text(), self.old_manifest)

    def test_workflow_publishes_manifest_only_after_a_healthy_restart(self):
        env = self.release_fixture()
        web = self.home / "private-web-folder"
        # The step's exit status also decides whether the GitHub step after it runs.
        for version, status, succeeds in ((OLD, "", False), (NEW, "113", False), (NEW, "", True)):
            with self.subTest(version=version, status=status):
                Path(str(self.calls) + ".restarted").unlink(missing_ok=True)
                (self.releases / "manifest.json").write_text(self.old_manifest)
                (self.releases / "manifest.json.sig").unlink(missing_ok=True)
                self.server([health(version)])
                with (self.config / "taildrive.env").open("a") as env_file:
                    env_file.write(f"TAILDRIVE_WEB_DIR={web}\n")
                # -x stands in for a runner that has shell tracing switched on.
                result = subprocess.run(["bash", "-x", "-e", "-c", self.release_step()], cwd=ROOT,
                                        env=dict(env, STUB_PRINT_STATUS=status),
                                        capture_output=True, text=True, timeout=60)
                output = result.stdout + result.stderr
                self.assertEqual(result.returncode == 0, succeeds, output)
                self.assertNotIn(web.name, output)
                # Downloads are only added once the server passed.
                added = self.releases / "artifacts" / "taildrive-server-darwin-arm64-436e2c2.tar.gz"
                self.assertEqual(added.exists(), succeeds)
                added.unlink(missing_ok=True)
                self.assertEqual((self.releases / "manifest.json").read_text(),
                                 "new manifest" if succeeds else self.old_manifest)
                self.assertEqual((self.releases / "manifest.json.sig").exists(), succeeds)


if __name__ == "__main__":
    unittest.main()
