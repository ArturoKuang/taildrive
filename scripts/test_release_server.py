"""Release restart and health check, against a stub launchctl and a throwaway server."""
import importlib.util
import json
import os
import shutil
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
    """Loopback server on a free port that starts listening after `delay` seconds.

    Each request gets the next answer and the last one repeats. None drops the
    connection; "drip" sends a good answer a byte at a time.
    """

    def __init__(self, answers, delay=0.0, latency=0.0):
        self.requests = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                outer.requests.append((self.path, self.headers["Tailscale-User-Login"]))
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


STUB_LAUNCHCTL = r'''#!/bin/sh
echo "$*" >> "$STUB_CALLS"
case "$1" in
print)
  [ -z "$STUB_PRINT_STATUS" ] || exit "$STUB_PRINT_STATUS"
  pid=100
  [ ! -f "$STUB_CALLS.restarted" ] || pid=${STUB_NEW_PID-200}
  [ "$pid" != loop ] || pid=$(wc -l < "$STUB_CALLS" | tr -d ' ')
  printf 'gui/1/x = {\n\tstate = running\n'
  [ -z "$pid" ] || printf '\tpid = %s\n' "$pid"
  printf '}\n' ;;
kickstart)
  [ "$STUB_FAIL" != kickstart ] || exit 1
  : > "$STUB_CALLS.restarted" ;;
esac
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
                "TAILDRIVE_HEALTH_TIMEOUT": str(timeout),
                "TAILDRIVE_STABLE_PERIOD": str(stable), **stub}

    def check(self, *arguments, **kwargs):
        Path(str(self.calls) + ".restarted").unlink(missing_ok=True)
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

    def test_healthy_at_once(self):
        server = self.server([health(NEW)])
        code, output = self.check()
        self.assertEqual(code, 0, output)
        self.assertIn("health check passed", output)
        self.assertNotIn("::warning::", output)
        self.assertEqual(set(server.requests), {("/v1/health", "verify@ts.net")})
        self.assertIn("kickstart -k gui/", self.calls.read_text())

    def test_healthy_after_delay(self):
        self.server([(503, ""), health(OLD), health(NEW)], delay=1.0)
        started = time.monotonic()
        code, output = self.check(timeout=30)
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
        self.server([health(OLD)], latency=0.25)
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
        code, output = self.check(STUB_FAIL="kickstart")
        self.assertEqual(code, 1, output)
        self.assertIn("could not restart", output)

    def test_rerun_of_a_published_version(self):
        self.server([], delay=None)
        (self.releases / "manifest.json").write_text(self.old_manifest.replace(OLD, NEW))
        code, output = self.check()
        self.assertEqual(code, 1, output)
        self.assertIn("This is a re-run", output)
        self.assertIn("No earlier server build", output)

    def test_no_earlier_build(self):
        self.server([], delay=None)
        (self.releases / "manifest.json").write_text("not json")
        code, output = self.check()
        self.assertEqual(code, 1, output)
        self.assertIn("No earlier server build", output)

    def test_one_good_answer_is_not_enough(self):
        self.server([health(NEW), None])
        code, output = self.check()
        self.assertEqual(code, 1, output)
        self.assertIn("last result: no answer", output)

    def test_stable_period_starts_again_after_a_failure(self):
        server = self.server([health(NEW), health(NEW), (503, ""), health(NEW)])
        code, output = self.check(timeout=20, stable=1.0)
        self.assertEqual(code, 0, output)
        # Polls are at most 0.2 s apart, so a full second needs several after the failure.
        self.assertGreaterEqual(len(server.requests), 7)

    def test_answer_must_come_from_the_restarted_process(self):
        for pid, reason in (("100", "process from before the restart"),
                            ("", "no running process"),
                            ("loop", "keeps being restarted")):
            with self.subTest(pid=pid):
                self.server([health(NEW)])
                code, output = self.check(STUB_NEW_PID=pid)
                self.assertEqual(code, 1, output)
                self.assertIn(reason, output)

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

    def test_one_deadline_covers_a_slow_answer(self):
        self.server(["drip"])
        started = time.monotonic()
        code, output = self.check()
        self.assertEqual(code, 1, output)
        self.assertLess(time.monotonic() - started, 10)

    def test_stable_period_counts_against_the_deadline(self):
        self.server([health(NEW)])
        code, output = self.check(timeout=2, stable=30)
        self.assertEqual(code, 1, output)
        self.assertIn("healthy, but not yet for 30 s", output)

    def test_bind_value_is_read_like_a_shell_reads_it(self):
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
        ):
            with self.subTest(text=text):
                env_file.write_text(text + "\n")
                self.assertEqual(script.loopback_address(env_file), address)

    def test_unusable_bind_value_fails_without_printing_it(self):
        for value in ("", PRIVATE + ":9000", "100.64.0.7:9000", "127.0.0.1", "'unclosed"):
            with self.subTest(value=value):
                (self.config / "taildrive.env").write_text(f"TAILDRIVE_BIND={value}\n")
                code, output = self.check()
                self.assertEqual(code, 1, output)
                self.assertIn("TAILDRIVE_BIND", output)
                self.assertNotIn("100.64", output)
                self.assertNotIn("unclosed", output)

    def test_only_release_versions_are_printed(self):
        self.server([health("1.2.3-" + PRIVATE)])
        self.assert_failure("no usable version")

    def test_unreadable_archive_folder_keeps_the_recovery_text(self):
        self.server([], delay=None)
        artifacts = self.releases / "artifacts"
        artifacts.chmod(0)
        self.addCleanup(artifacts.chmod, 0o755)
        code, output = self.check()
        self.assertEqual(code, 1, output)
        self.assertIn("No earlier server build", output)
        self.assertIn("launchctl kickstart", output)

    def test_names_only_what_was_replaced(self):
        self.server([], delay=None)
        code, output = self.check("--thumb-replaced=no", "--web-replaced=no")
        self.assertNotIn("thumb", output.split("REPLACED:")[1].split("ADDED:")[0])
        self.assertNotIn("web UI", output)
        code, output = self.check("--thumb-replaced=yes", "--web-replaced=yes")
        replaced = output.split("REPLACED:")[1].split("ADDED:")[0]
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
            for case in ("good", "missing", "damaged", "no server", "install fails"):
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

    def release_step(self, name="Auto-update TailDrive server"):
        workflow = (ROOT / ".github/workflows/release-main.yml").read_text()
        step = workflow.split("- name: " + name, 1)[1]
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
                self.assertEqual((self.releases / "manifest.json").read_text(),
                                 "new manifest" if succeeds else self.old_manifest)
                self.assertEqual((self.releases / "manifest.json.sig").exists(), succeeds)


# A release store that behaves like `gh release` for the calls the workflow makes.
STUB_GH = """
import json, os, pathlib, sys
store = pathlib.Path(os.environ["STUB_STORE"])
releases = json.loads(store.read_text()) if store.exists() else {}
command, args = sys.argv[2], sys.argv[3:]
with open(os.environ["STUB_LOG"], "a") as log:
    print("gh", command, *args[:1], file=log)
tag = args[0] if args else None
files, options = [], {}
rest = iter(args[1:])
for arg in rest:
    if arg in ("--target", "--title", "--notes", "--json", "--jq", "--limit"):
        options[arg] = next(rest)
    elif arg.startswith("--"):
        options[arg] = True
    else:
        files.append(pathlib.Path(arg).name)

def add(names):
    for name in names:
        if name != os.environ.get("STUB_DROP"):
            releases[tag]["assets"][name] = "uploaded"

status = 0
if command == "list":
    print("\\n".join(releases))
elif command == "create":
    releases[tag] = {"tagName": tag, "targetCommitish": options.get("--target", "main"),
                     "isDraft": False, "assets": {}}
    if os.environ.get("STUB_INTERRUPT") == tag:
        # Killed during the upload: a draft stays behind with a half-sent file.
        releases[tag].update(isDraft=True, assets={files[0]: "starter"})
        status = 1
    else:
        add(files)
elif tag not in releases:
    status = 1
elif command == "view":
    assets = [{"name": n, "state": v} for n, v in releases[tag]["assets"].items()]
    print(json.dumps(dict(releases[tag], assets=assets)))
elif command == "upload":
    add(files)
elif command == "edit" and "--draft=false" in options and not os.environ.get("STUB_STUCK"):
    releases[tag]["isDraft"] = False
store.write_text(json.dumps(releases))
sys.exit(status)
"""


class PublishRelease(unittest.TestCase):
    TAG = "main-74"
    SHA = "436e2c2" + "0" * 33

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        self.release = self.home / "release"
        self.release.mkdir()
        self.files = {"TailDrive-macos-arm64-436e2c2.zip",
                      "taildrive-server-darwin-arm64-436e2c2.tar.gz",
                      "manifest.json", "manifest.json.sig"}
        for name in self.files:
            (self.release / name).write_text(name)
        stubs = self.home / "stubs"
        stubs.mkdir()
        (stubs / "gh.py").write_text(STUB_GH)
        (stubs / "gh").write_text(
            f'#!/bin/sh\nexec "{sys.executable}" "{stubs}/gh.py" "$@"\n')
        (stubs / "git").write_text('#!/bin/sh\necho "git $*" >> "$STUB_LOG"\n')
        for name in ("gh", "git"):
            (stubs / name).chmod(0o755)
        self.store = self.home / "releases.json"
        self.log = self.home / "calls"
        # Neither Homebrew's gh nor a real repository is reachable from here.
        self.env = {"HOME": str(self.home), "PATH": f"{stubs}:/usr/bin:/bin",
                    "STUB_STORE": str(self.store), "STUB_LOG": str(self.log),
                    "RELEASE_DIR": str(self.release), "TAG": self.TAG, "GITHUB_SHA": self.SHA,
                    "VERSION": NEW, "SHORT_SHA": "436e2c2", "NOTES": "notes"}

    def publish(self, **stub):
        self.log.write_text("")
        step = ReleaseServer.release_step(self, "Publish immutable GitHub release")
        return subprocess.run(["bash", "-e", "-c", step], cwd=self.home, capture_output=True,
                              text=True, timeout=60, env=dict(self.env, **stub))

    def assert_public(self, tag, files):
        release = json.loads(self.store.read_text())[tag]
        self.assertFalse(release["isDraft"], tag)
        self.assertEqual({n for n, state in release["assets"].items() if state == "uploaded"},
                         files)

    def assert_latest_not_moved(self, result):
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn("main-latest", self.log.read_text())

    def test_first_run_publishes_both(self):
        result = self.publish()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_public(self.TAG, self.files)
        self.assert_public("main-latest", {"manifest.json", "manifest.json.sig"})

    def test_rerun_after_an_interrupted_create(self):
        for tag in (self.TAG, "main-latest"):
            with self.subTest(tag=tag):
                self.store.unlink(missing_ok=True)
                self.assertNotEqual(self.publish(STUB_INTERRUPT=tag).returncode, 0)
                result = self.publish()
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assert_public(self.TAG, self.files)
                self.assert_public("main-latest", {"manifest.json", "manifest.json.sig"})

    def test_draft_for_another_commit_stays_unpublished(self):
        self.publish(STUB_INTERRUPT=self.TAG)
        result = self.publish(GITHUB_SHA="f" * 40)
        self.assert_latest_not_moved(result)
        self.assertTrue(json.loads(self.store.read_text())[self.TAG]["isDraft"])

    def test_draft_with_a_missing_file_stays_unpublished(self):
        self.publish(STUB_INTERRUPT=self.TAG)
        result = self.publish(STUB_DROP="manifest.json.sig")
        self.assert_latest_not_moved(result)
        self.assertTrue(json.loads(self.store.read_text())[self.TAG]["isDraft"])

    def test_latest_waits_until_the_release_is_public(self):
        self.publish(STUB_INTERRUPT=self.TAG)
        self.assert_latest_not_moved(self.publish(STUB_STUCK="1"))

if __name__ == "__main__":
    unittest.main()
