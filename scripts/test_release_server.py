"""Release restart and health check, against a stub launchctl and a throwaway server."""
import json
import os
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

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "scripts/release-restart-server.py"
NEW = "0.1.0-main.74+436e2c2"
OLD = "0.1.0-main.73+aaaaaaa"
OLD_TARBALL = "taildrive-server-darwin-arm64-aaaaaaa.tar.gz"
PRIVATE = "private-host.example.ts.net"


def health(version):
    return 200, json.dumps({"status": "ok", "server_version": version, "node": PRIVATE})


class Server:
    """Loopback server on a free port that starts listening after `delay` seconds."""

    def __init__(self, answers, delay=0.0):
        self.requests = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                outer.requests.append((self.path, self.headers["Tailscale-User-Login"]))
                status, body = answers[min(len(outer.requests), len(answers)) - 1]
                self.send_response(status)
                self.end_headers()
                self.wfile.write(body.encode())

            def log_message(self, *args):
                pass

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler, bind_and_activate=False)
        self.httpd.server_bind()  # Bound but not listening: connections are refused.
        self.port = self.httpd.server_address[1]
        self.stopped = threading.Event()
        self.listening = False
        self.thread = threading.Thread(target=self.serve, args=(delay,), daemon=True)
        self.thread.start()

    def serve(self, delay):
        if delay is None or self.stopped.wait(delay):
            return
        self.httpd.server_activate()
        self.listening = True
        self.httpd.serve_forever(poll_interval=0.05)

    def close(self):
        self.stopped.set()
        if self.listening:
            self.httpd.shutdown()
        self.thread.join()
        self.httpd.server_close()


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
        self.launchctl.write_text(
            '#!/bin/sh\necho "$*" >> "$STUB_CALLS"\n[ "$1" != "$STUB_FAIL" ]\n')
        self.launchctl.chmod(0o755)

    def run_server(self, text):
        (self.config / "run-server.sh").write_text(text)

    def server(self, answers, delay=0.0):
        server = Server(answers, delay)
        self.addCleanup(server.close)
        (self.config / "taildrive.env").write_text(f"TAILDRIVE_BIND=127.0.0.1:{server.port}\n")
        return server

    def environment(self, fail="", timeout=1.0):
        return {"HOME": str(self.home), "PATH": "/usr/bin:/bin", "STUB_FAIL": fail,
                "STUB_CALLS": str(self.calls), "TAILDRIVE_LAUNCHCTL": str(self.launchctl),
                "TAILDRIVE_HEALTH_TIMEOUT": str(timeout)}

    def check(self, **kwargs):
        result = subprocess.run(
            [sys.executable, str(SCRIPT), "--version", NEW,
             "--env-file", str(self.config / "taildrive.env"),
             "--releases-dir", str(self.releases)],
            env=self.environment(**kwargs), capture_output=True, text=True, timeout=30)
        output = result.stdout + result.stderr
        self.assertNotIn(PRIVATE, output)
        self.assertNotIn(str(self.home), output)
        self.assertNotIn("127.0.0.1", output)
        self.assertNotIn("Traceback", output)
        return result.returncode, output

    def test_healthy_at_once(self):
        server = self.server([health(NEW)])
        code, output = self.check()
        self.assertEqual(code, 0, output)
        self.assertIn("health check passed", output)
        self.assertNotIn("::warning::", output)
        self.assertEqual(server.requests, [("/v1/health", "verify@ts.net")])
        self.assertIn("kickstart -k gui/", self.calls.read_text())

    def test_healthy_after_delay(self):
        self.server([(503, ""), health(OLD), health(NEW)], delay=1.0)
        started = time.monotonic()
        code, output = self.check(timeout=20)
        self.assertEqual(code, 0, output)
        self.assertGreaterEqual(time.monotonic() - started, 1.0)

    def assert_failure(self, reason):
        code, output = self.check()
        self.assertEqual(code, 1, output)
        self.assertIn("::error::", output)
        self.assertIn("published nothing to GitHub", output)
        self.assertIn("NOT PUBLISHED: the GitHub release", output)
        self.assertNotIn("re-run", output)
        self.assertIn("last result: " + reason, output)
        self.assertIn(f"To go back to {OLD}", output)
        self.assertIn("~/.taildrive/releases/artifacts/" + OLD_TARBALL, output)

    def test_never_healthy(self):
        self.server([], delay=None)
        self.assert_failure("no answer")

    def test_still_old_version(self):
        self.server([health(OLD)])
        self.assert_failure("still reporting version " + OLD)

    def test_malformed_answers(self):
        for answer, reason in (
            ((200, "<html>" + PRIVATE), "unreadable answer"),
            ((200, json.dumps([PRIVATE])), "unreadable answer"),
            (health(PRIVATE + "\n::error::x"), "no usable version"),
            ((401, PRIVATE), "HTTP 401"),
        ):
            with self.subTest(reason=reason, body=answer[1]):
                self.server([answer])
                self.assert_failure(reason)

    def test_restart_failure(self):
        self.server([health(NEW)])
        code, output = self.check(fail="kickstart")
        self.assertEqual(code, 1, output)
        self.assertIn("could not restart", output)

    def test_rerun_of_a_published_version(self):
        self.server([], delay=None)
        (self.releases / "manifest.json").write_text(self.old_manifest.replace(OLD, NEW))
        code, output = self.check(timeout=0.2)
        self.assertEqual(code, 1, output)
        self.assertIn("This is a re-run", output)
        self.assertIn("No earlier server build", output)

    def test_no_earlier_build(self):
        self.server([], delay=None)
        (self.releases / "manifest.json").write_text("not json")
        code, output = self.check(timeout=0.2)
        self.assertEqual(code, 1, output)
        self.assertIn("No earlier server build", output)

    def test_agent_not_loaded(self):
        server = self.server([health(OLD)])
        code, output = self.check(fail="print")
        self.assertEqual(code, 0, output)
        self.assertIn("NOT restarted or checked", output)
        self.assertEqual(server.requests, [])
        self.assertNotIn("kickstart", self.calls.read_text())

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

    def test_github_publishing_waits_for_the_server_step(self):
        workflow = (ROOT / ".github/workflows/release-main.yml").read_text()
        steps = workflow.split("\n      - name: ")
        names = [step.splitlines()[0] for step in steps]
        server = next(i for i, name in enumerate(names)
                      if name.startswith("Auto-update TailDrive server"))
        publishing = [i for i, step in enumerate(steps)
                      if "gh release " in step or "git push" in step]
        self.assertTrue(publishing)
        self.assertGreater(min(publishing), server)
        # A condition or ignored error would let publishing run after a failed check.
        for step in steps[server:]:
            self.assertNotRegex(step, r"(?m)^        (if|continue-on-error):")

    def release_step(self):
        workflow = (ROOT / ".github/workflows/release-main.yml").read_text()
        step = workflow.split("- name: Auto-update TailDrive server", 1)[1]
        block = []
        for line in step.split("run: |\n", 1)[1].splitlines(keepends=True):
            if line.strip() and not line.startswith(" " * 10):
                break
            block.append(line)
        return textwrap.dedent("".join(block))

    def test_workflow_publishes_manifest_only_after_a_healthy_restart(self):
        release = self.home / "release"
        release.mkdir()
        binary = release / "taildrive-server"
        binary.write_text("#!/bin/sh\necho stub\n")
        with tarfile.open(release / "taildrive-server-darwin-arm64-436e2c2.tar.gz", "w:gz") as tar:
            tar.add(binary, arcname="taildrive-server")
        (release / "server-manifest.json").write_text("new manifest")
        (release / "server-manifest.json.sig").write_text("new signature")
        env = dict(self.environment(), RELEASE_DIR=str(release), SHORT_SHA="436e2c2",
                   VERSION=NEW, PATH=os.environ["PATH"])
        # The step's exit status also decides whether the GitHub step after it runs.
        for version, fail, succeeds in ((OLD, "", False), (OLD, "print", True), (NEW, "", True)):
            with self.subTest(version=version, fail=fail):
                (self.releases / "manifest.json").write_text(self.old_manifest)
                (self.releases / "manifest.json.sig").unlink(missing_ok=True)
                self.server([health(version)])
                result = subprocess.run(["bash", "-e", "-c", self.release_step()], cwd=ROOT,
                                        env=dict(env, STUB_FAIL=fail), capture_output=True,
                                        text=True, timeout=60)
                output = result.stdout + result.stderr
                self.assertEqual(result.returncode == 0, succeeds, output)
                self.assertEqual((self.releases / "manifest.json").read_text(),
                                 "new manifest" if succeeds else self.old_manifest)
                self.assertEqual((self.releases / "manifest.json.sig").exists(), succeeds)


if __name__ == "__main__":
    unittest.main()
