"""Run the storage migration against a temporary home with every external command stubbed."""
import os
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
STUB = """#!/bin/sh
echo "$(basename "$0") $1 ${3##*/}" >> "$CALLS"
case "$(basename "$0") $1" in "$FAIL"*) [ -z "$FAIL" ] ;; esac
"""
SERVICES = ["com.local.garage.plist", "com.local.taildrive-server.plist"]


class StorageMigration(unittest.TestCase):
    def migrate(self, env_file, fail=""):
        with tempfile.TemporaryDirectory() as temp:
            home, stubs, calls = Path(temp, "home"), Path(temp, "bin"), Path(temp, "calls")
            garage = home / ".taildrive/garage"
            garage.mkdir(parents=True)
            stubs.mkdir()
            for name in ("launchctl", "curl", "rsync", "sleep"):
                (stubs / name).write_text(STUB)
                (stubs / name).chmod(0o755)
            config, settings = garage / "config.toml", home / ".taildrive/taildrive.env"
            config.write_text('metadata_dir = "/old/meta"\ndata_dir = "/old/data"\n')
            settings.write_text(env_file)
            settings.chmod(0o600)
            result = subprocess.run(
                ["bash", str(ROOT / "deploy/switch-storage-root.sh"), "--target", temp + "/new", "--quota-gb", "2"],
                env={"HOME": str(home), "CALLS": str(calls), "FAIL": fail,
                     "PATH": os.pathsep.join((str(stubs), "/usr/bin", "/bin"))},
                capture_output=True, text=True, check=False)
            started = [line.split()[-1] for line in calls.read_text().splitlines() if " bootstrap " in line]
            mode = stat.S_IMODE(settings.stat().st_mode)
            return result, config.read_text(), settings.read_text(), started, mode

    def test_failed_copy_restarts_the_services_on_the_old_storage(self):
        result, config, settings, started, _ = self.migrate("TAILDRIVE_QUOTA_BYTES=1\n", fail="rsync")
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn("migration complete", result.stdout)
        self.assertIn("/old/data", config)
        self.assertEqual(settings, "TAILDRIVE_QUOTA_BYTES=1\n")
        self.assertEqual(started, SERVICES)

    def test_failure_on_the_new_storage_does_not_switch_back(self):
        result, config, _, _, _ = self.migrate("TAILDRIVE_QUOTA_BYTES=1\n", fail="launchctl bootstrap")
        self.assertIn("/new/garage/data", config)
        self.assertNotEqual(result.returncode, 0)

    def test_sets_the_quota_when_the_env_file_has_none(self):
        for before in ("TAILDRIVE_API_TOKENS=a\n", "TAILDRIVE_API_TOKENS=a", "TAILDRIVE_QUOTA_BYTES=1\n"):
            result, config, settings, started, mode = self.migrate(before)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("/new/garage/data", config)
            self.assertEqual(settings.splitlines()[-1], f"TAILDRIVE_QUOTA_BYTES={2 * 1024**3}")
            self.assertEqual("API_TOKENS=a" in settings.splitlines()[0], "API" in before)
            self.assertEqual(started, SERVICES)
            self.assertEqual(mode, 0o600)


if __name__ == "__main__":
    unittest.main()
