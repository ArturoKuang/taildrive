"""Run the storage migration against a temporary home with every external command stubbed."""
import os
import plistlib
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
GARAGE, SERVER = "com.local.garage", "com.local.taildrive-server"
# The script finds nothing but these stubs and a few harmless tools, so a command without a stub
# fails instead of reaching the real services. $STATE holds a file with the process ID for every
# loaded service, and in proc a file with the parent ID for every process.
# Fake process IDs are higher than any real one. $FAIL is a list of what goes wrong.
STUBS = {
    "launchctl": r"""
label=${2##*/}; [ $# -lt 3 ] || label=$(basename "$3" .plist)
[ "$1" = print ] || echo "$1 $label" >> "$STATE/calls"
broken() { ! fails unknown || touch "$STATE/unknown"; echo "Input/output error" >&2; exit 5; }
if fails "$1 $label"; then broken; fi
case "$1" in
print) [ ! -f "$STATE/unknown" ] || broken
       ! fails "no domain" || { echo "Could not find domain"; exit 113; }
       [ -f "$STATE/$label" ] || { echo "Could not find service \"$label\""; exit 113; }
       ! fails "no pid" || { printf 'x = {\n\tstate = %s\n' "$PIDLESS"; exit 0; }
       printf 'x = {\n\tstate = running\n\tpid = %s\n' "$(cat "$STATE/$label")" ;;
bootout) [ -f "$STATE/$label" ] || exit 3
         pid=$(cat "$STATE/$label"); rm "$STATE/$label"
         fails "hang $label" || echo "$pid $((pid + 1))" > "$STATE/dying"
         ! fails "empty ps" || touch "$STATE/empty ps"
         ! fails "partial ps" || touch "$STATE/partial ps"
         ! fails "slow bootout" || exit 36 ;;
bootstrap) pid=$(($(cat "$STATE/next") + 10)); echo "$pid" > "$STATE/next"; echo "$pid" > "$STATE/$label"
           echo 1 > "$STATE/proc/$pid"; echo "$pid" > "$STATE/proc/$((pid + 1))"
           cp "$HOME/.taildrive/garage/config.toml" "$STATE/$label.config"
           ! fails "late bootstrap $label" || exit 5 ;;
esac""",
    # Services need some time to exit. The child goes last.
    "sleep": r"""
[ -f "$STATE/dying" ] || exit 0
read -r first second < "$STATE/dying"
rm -f "$STATE/proc/$first"
if [ -n "$second" ]; then echo "$second" > "$STATE/dying"; else rm "$STATE/dying"; fi""",
    "ps": r"""
[ ! -f "$STATE/empty ps" ] || exit 0
/bin/ps "$@"
[ ! -f "$STATE/partial ps" ] || exit 1
for file in "$STATE"/proc/*; do [ ! -f "$file" ] || echo "${file##*/} $(cat "$file")"; done""",
    # It always finds the process that asks. The exit status is 1 even then.
    "lsof": r"""fails lsof || echo "$PPID"; [ -z "$USERS" ] || echo "$USERS"; exit 1""",
    "curl": r"""
echo health >> "$STATE/calls"
if fails "slow health"; then
    if [ ! -f "$STATE/starting" ]; then touch "$STATE/starting"; exit 7; fi
    if [ ! -f "$STATE/ready" ]; then touch "$STATE/ready"; exit 28; fi
fi
! fails health""",
    "rsync": r"""
for path; do from=$to; to=$path; done
echo "copy $(ls "$STATE/proc" | wc -l | tr -d ' ')" >> "$STATE/calls"
/usr/bin/rsync --rsync-path=/usr/bin/rsync "$@" || exit
case "$to" in
*/meta/) if fails copy; then ! fails unknown || touch "$STATE/unknown"; exit 23; fi
         ! fails signal || kill -TERM "$PPID" ;;
*/data/) ! fails login || cp "$STATE/next" "$STATE/com.local.garage" ;;
esac""",
}
TOOLS = ("awk", "basename", "cat", "cp", "id", "ls", "mkdir", "mktemp", "rm", "touch", "tr", "wc")


FAILS = 'fails() { case ",$FAIL," in *",$1,"*) ;; *) return 1 ;; esac; }'


def tree(folder):
    return {str(p.relative_to(folder)): p.read_bytes() for p in Path(folder).rglob("*") if p.is_file()}


class StorageMigration(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.temp = Path(temp.name).resolve()
        self.home, self.bin, self.state = (self.temp / name for name in ("home", "bin", "state"))
        self.new = self.temp / "new"
        for folder in (self.home / ".taildrive/garage", self.home / "Library/LaunchAgents", self.bin, self.state / "proc"):
            folder.mkdir(parents=True)
        for name, stub in STUBS.items():
            self.tool(name, stub)
        self.tool("python3", f'exec "{sys.executable}" -B "$@"')
        for name in TOOLS:
            (self.bin / name).symlink_to(shutil.which(name, path="/usr/bin:/bin"))
        self.config, self.settings = self.home / ".taildrive/garage/config.toml", self.home / ".taildrive/taildrive.env"
        self.agent(self.config)
        self.settings.write_text("TAILDRIVE_QUOTA_BYTES=1\n")
        self.settings.chmod(0o600)
        # The storage in use is not at the place where the first installation put it.
        self.old = self.storage("old volume")
        self.storage("home/.taildrive/garage", "outdated")
        self.configure(f'metadata_dir = "{self.old}/meta"\ndata_dir = "{self.old}/data"')
        (self.state / "next").write_text("1000000")
        self.load(GARAGE, SERVER)

    def tool(self, name, script):
        (self.bin / name).write_text(f"#!/bin/sh\n{FAILS}\n{script}\n")
        (self.bin / name).chmod(0o755)

    def agent(self, config):
        (self.home / "Library/LaunchAgents" / f"{GARAGE}.plist").write_bytes(
            plistlib.dumps({"ProgramArguments": ["garage", "-c", str(config), "server"]}))

    def storage(self, name, content="current"):
        for folder, file in (("meta", "db.sqlite"), ("data", "block")):
            (self.temp / name / folder).mkdir(parents=True, exist_ok=True)
            (self.temp / name / folder / file).write_text(content)
        return self.temp / name

    def configure(self, folders):
        self.config.write_text(f'{folders}\nrpc_secret = "s"\n\n[s3_api]\ns3_region = "garage"\n')

    def load(self, *labels):
        for label in (GARAGE, SERVER):
            (self.state / label).unlink(missing_ok=True)
        for file in (self.state / "proc").iterdir():
            file.unlink()
        for label in labels:
            self.run_tool("launchctl", "bootstrap", "gui/1", f"{label}.plist")
        for failure in ("unknown", "empty ps", "partial ps"):
            (self.state / failure).unlink(missing_ok=True)
        (self.state / "calls").write_text("")

    def env(self, **stubs):
        return {"HOME": str(self.home), "STATE": str(self.state), "PATH": str(self.bin),
                "FAIL": "", "PIDLESS": "", "USERS": "", "STOP_SECONDS": "5", **stubs}

    def run_tool(self, *command):
        subprocess.run([str(self.bin / command[0]), *command[1:]], env=self.env(), check=True)

    def migrate(self, target=None, *options, **stubs):
        old, before = tree(self.old), self.calls()
        result = subprocess.run(
            ["/bin/bash", str(ROOT / "deploy/switch-storage-root.sh"),
             "--target", str(target or self.new), "--quota-gb", "2", *options],
            cwd=self.temp, env=self.env(**stubs), capture_output=True, text=True, check=False)
        self.assertEqual(tree(self.old), old, "the old storage must not change")
        self.assertEqual(result.returncode == 0, "migration complete" in result.stdout or "--dry-run" in options, result.stderr)
        result.calls = self.calls()[len(before):]
        return result

    def calls(self):
        return (self.state / "calls").read_text().splitlines()

    def loaded(self):
        return {label for label in (GARAGE, SERVER) if (self.state / label).exists()}

    def assert_on_old_storage(self, services=(GARAGE, SERVER)):
        self.assertIn(f'data_dir = "{self.old}/data"', self.config.read_text())
        self.assertEqual(self.settings.read_text(), "TAILDRIVE_QUOTA_BYTES=1\n")
        self.assertEqual(self.loaded(), set(services))
        self.assertEqual(list(self.home.glob(".taildrive/migration-backup.*")), [])

    def assert_refused(self, target=None, **stubs):
        before = {path: tree(path) for path in self.temp.iterdir() if path != self.state}
        result = self.migrate(target, **stubs)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.calls, [], "nothing may be stopped or copied")
        self.assertEqual({path: tree(path) for path in self.temp.iterdir() if path != self.state}, before)
        self.assertEqual(self.loaded(), {GARAGE, SERVER})
        return result

    def test_copies_the_storage_that_garage_uses_now(self):
        for old in (f'metadata_dir = "{self.old}/meta" # fast\n  data_dir=\'{self.old}/data\'',
                    f'data_dir = "{self.old}/data"\nmetadata_dir = "{self.old}/meta"'):
            self.configure(old)
            result = self.migrate()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(tree(self.new / "garage"), tree(self.old))
            config = self.config.read_text()
            self.assertIn(f'metadata_dir = "{self.new}/garage/meta"', config)
            self.assertIn('\nrpc_secret = "s"\n\n[s3_api]\n', config)
            # The services run on the new storage. A second migration must copy that one.
            self.assertEqual((self.state / f"{GARAGE}.config").read_text(), config)
            self.old = self.storage("new/garage", "written after the first migration")
            self.new = self.temp / "newer"
            result = self.migrate()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(tree(self.new / "garage"), tree(self.old))
            shutil.rmtree(self.temp / "new")
            shutil.rmtree(self.new)
            self.old, self.new = self.temp / "old volume", self.temp / "new"

    def test_stops_if_the_current_storage_is_not_certain(self):
        meta, data = f'metadata_dir = "{self.old}/meta"', f'data_dir = "{self.old}/data"'
        (self.temp / "empty").mkdir()
        for folders in (data, f"{meta}\n#{data}", f"{meta}\n{data}\n{data}", f"{meta}\n[other]\n{data}",
                        f'{meta}\ndata_dir = [{{ path = "{self.old}/data", capacity = "1T" }}]',
                        f"{meta}\n{data}\nnote = '''\n{data}\n'''", f'{meta}\n"data_dir" = "{self.old}/data"',
                        f'{meta}\ndata_dir = "data"', f'{meta}\ndata_dir = "{self.old}\\u002fdata"',
                        f'{meta}\ndata_dir = "{self.temp}/missing"', f'{meta}\ndata_dir = "{self.temp}/empty"'):
            with self.subTest(folders):
                self.configure(folders)
                self.assert_refused()
        self.configure(f"{meta}\n{data}")
        self.agent(self.temp / "another.toml")
        self.assert_refused()

    def test_refuses_a_target_that_is_the_current_storage(self):
        self.migrate()
        self.old = self.new / "garage"
        self.load(GARAGE, SERVER)
        link = self.temp / "link"
        link.symlink_to(self.new)
        for target in (self.new, link, self.new / "garage/data", "new", f'{self.new}"'):
            with self.subTest(target):
                self.assert_refused(target)

    def test_a_retry_replaces_its_own_unfinished_copy(self):
        result = self.migrate(FAIL="copy")
        self.assertNotEqual(result.returncode, 0)
        self.assert_on_old_storage()
        # The drive stays in use. A file can change without changing its size or date.
        database, copy = self.old / "meta/db.sqlite", self.new / "garage/meta/db.sqlite"
        self.assertEqual(copy.read_text(), "current")
        database.write_text("changed")
        os.utime(database, ns=(copy.stat().st_atime_ns, copy.stat().st_mtime_ns))
        (copy.parent / "db.sqlite-wal").write_text("no longer in the source")
        result = self.migrate()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(tree(self.new / "garage"), tree(self.old))

    def test_refuses_a_target_with_other_files(self):
        folder = self.new / "garage"
        (folder / "data").mkdir(parents=True)
        (folder / "data/photo.jpg").write_text("mine")
        self.assert_refused()
        shutil.rmtree(folder)
        folder.symlink_to(self.storage("elsewhere"))
        self.assert_refused()
        folder.unlink()
        # An unfinished copy of another storage, or one with something else in it.
        self.migrate(FAIL="copy")
        (folder / "photo.jpg").write_text("mine")
        self.load(GARAGE, SERVER)
        self.assert_refused()
        (folder / "photo.jpg").unlink()
        other = self.storage("other")
        self.configure(f'metadata_dir = "{other}/meta"\ndata_dir = "{other}/data"')
        self.assert_refused()

    def test_storage_that_was_in_use_is_never_an_unfinished_copy(self):
        self.assertEqual(self.migrate().returncode, 0)
        (self.new / "garage/data/block").write_text("written on the new storage")
        self.configure(f'metadata_dir = "{self.old}/meta"\ndata_dir = "{self.old}/data"')
        self.load(GARAGE, SERVER)
        self.assert_refused()

    def test_waits_until_the_services_are_gone(self):
        for fail in ("", "slow bootout"):
            with self.subTest(fail):
                self.load(GARAGE, SERVER)
                result = self.migrate(FAIL=fail)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.calls, [
                    f"bootout {SERVER}", f"bootout {GARAGE}", "copy 0", "copy 0",
                    f"bootstrap {GARAGE}", f"bootstrap {SERVER}", "health"])
                self.configure(f'metadata_dir = "{self.old}/meta"\ndata_dir = "{self.old}/data"')
                shutil.rmtree(self.new)

    def test_stops_if_a_service_does_not_exit(self):
        for label, others in ((SERVER, {GARAGE}), (GARAGE, {SERVER})):
            with self.subTest(label):
                self.load(GARAGE, SERVER)
                result = self.migrate(FAIL=f"hang {label}")
                self.assertNotIn("copy", "".join(result.calls))
                # A second process on the same storage would do harm, so this one stays off.
                self.assert_on_old_storage(others)
                self.assertIn(f"Could not restart {label}", result.stderr)
                self.load(GARAGE, SERVER)
                result = self.migrate(FAIL=f"bootout {label}")
                self.assertNotIn("copy", "".join(result.calls))
                self.assert_on_old_storage()

    def test_stops_if_garage_was_started_by_hand(self):
        self.load(SERVER)
        result = self.migrate(USERS="4711")
        self.assertIn("4711", result.stderr)
        self.assertNotIn("copy", "".join(result.calls))
        self.assert_on_old_storage([SERVER])

    def test_stops_if_garage_starts_during_the_copy(self):
        self.assertNotEqual(self.migrate(FAIL="login").returncode, 0)
        self.assert_on_old_storage()

    def test_leaves_services_off_that_were_off(self):
        for services in ([], [GARAGE], [SERVER]):
            for fail in ("copy", ""):
                with self.subTest(services=services, fail=fail):
                    self.load(*services)
                    result = self.migrate(FAIL=fail)
                    self.assertEqual({call.split()[1] for call in result.calls if "boot" in call}, set(services))
                    self.assertNotIn("health", result.calls)
                    if fail:
                        self.assert_on_old_storage(services)
                    else:
                        self.assertEqual(result.returncode, 0, result.stderr)
                        self.assertEqual(self.loaded(), set(services))
            self.configure(f'metadata_dir = "{self.old}/meta"\ndata_dir = "{self.old}/data"')
            self.settings.write_text("TAILDRIVE_QUOTA_BYTES=1\n")
            shutil.rmtree(self.new)

    def test_changes_nothing_if_the_state_of_a_service_is_unknown(self):
        for fail in (f"print {GARAGE}", f"print {SERVER}", "no domain"):
            with self.subTest(fail):
                self.assertIn("Cannot tell", self.assert_refused(FAIL=fail).stderr)
        for state in ("running", "stopping", ""):
            with self.subTest(state):
                self.assertIn("Cannot tell", self.assert_refused(FAIL="no pid", PIDLESS=state).stderr)
        self.assertEqual(self.migrate(FAIL="no pid", PIDLESS="spawn scheduled").returncode, 0)

    def test_does_not_copy_if_it_cannot_tell_whether_the_services_are_gone(self):
        for fail, off in (("empty ps", {SERVER}), ("partial ps", {SERVER}), ("lsof", set())):
            with self.subTest(fail):
                self.load(GARAGE, SERVER)
                result = self.migrate(FAIL=fail)
                self.assertNotIn("copy", "".join(result.calls))
                self.assert_on_old_storage({GARAGE, SERVER} - off)

    def test_does_not_start_a_service_of_unknown_state(self):
        result = self.migrate(FAIL="copy,unknown")
        self.assertNotIn("bootstrap", "".join(result.calls))
        self.assert_on_old_storage([])
        for label in (GARAGE, SERVER):
            self.assertIn(f"Could not restart {label}. Start it by hand.", result.stderr)

    def test_an_interrupted_copy_restarts_the_services_on_the_old_storage(self):
        self.assertEqual(self.migrate(FAIL="signal").returncode, 143)
        self.assert_on_old_storage()

    def test_goes_back_if_garage_never_ran_on_the_new_storage(self):
        result = self.migrate(FAIL=f"bootstrap {GARAGE}")
        self.assertNotEqual(result.returncode, 0)
        self.assert_on_old_storage([SERVER])
        self.assertIn(f"Could not restart {GARAGE}", result.stderr)
        # The copy is still unused, so the next attempt may replace it.
        self.load(GARAGE, SERVER)
        self.assertEqual(self.migrate().returncode, 0)

    def test_waits_for_a_slow_server(self):
        result = self.migrate(FAIL="slow health")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.calls[-3:], ["health"] * 3)
        self.assertIn(f"{self.new}/garage/data", self.config.read_text())

    def test_does_not_go_back_once_garage_may_have_written(self):
        for fail in (f"late bootstrap {GARAGE}", f"bootstrap {GARAGE},unknown", f"bootstrap {SERVER}", "health"):
            with self.subTest(fail):
                self.load(GARAGE, SERVER)
                result = self.migrate(FAIL=fail)
                self.assertNotEqual(result.returncode, 0)
                if fail == "health":
                    self.assertIn("/v1/health", result.stderr)
                    self.assertGreater(result.calls.count("health"), 1)
                    self.assertLessEqual(result.calls.count("health"), 60)
                self.assertIn(f"{self.new}/garage/data", self.config.read_text())
                backup, = self.home.glob(".taildrive/migration-backup.*")
                self.assertIn(str(backup), result.stderr)
                self.assertEqual(stat.S_IMODE(backup.stat().st_mode), 0o700)
                shutil.copy(backup / "config.toml", self.config)
                shutil.rmtree(backup)
                # Neither may a later run take it for an unfinished copy.
                self.load(GARAGE, SERVER)
                self.assert_refused()
                shutil.rmtree(self.new)

    def test_sets_the_quota_when_the_env_file_has_none(self):
        for before in ("TAILDRIVE_API_TOKENS=a\n", "TAILDRIVE_API_TOKENS=a", "TAILDRIVE_QUOTA_BYTES=1\n"):
            self.settings.write_text(before)
            result = self.migrate()
            self.assertEqual(result.returncode, 0, result.stderr)
            settings = self.settings.read_text().splitlines()
            self.assertEqual(settings[-1], f"TAILDRIVE_QUOTA_BYTES={2 * 1024**3}")
            self.assertEqual("API_TOKENS=a" in settings[0], "API" in before)
            self.assertEqual(stat.S_IMODE(self.settings.stat().st_mode), 0o600)
            self.configure(f'metadata_dir = "{self.old}/meta"\ndata_dir = "{self.old}/data"')
            shutil.rmtree(self.new)

    def test_a_dry_run_changes_nothing(self):
        before = tree(self.temp)
        result = self.migrate(None, "--dry-run")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"rsync {self.old}/meta -> {self.new}/garage/meta", result.stdout)
        self.assertEqual(tree(self.temp), before)


if __name__ == "__main__":
    unittest.main()
