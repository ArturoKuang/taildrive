"""Exercise server maintenance control flow with isolated directories and no services."""
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


class ServerScripts(unittest.TestCase):
    def migration(self, fail):
        source = (ROOT / "deploy/switch-storage-root.sh").read_text()
        # Replace external operations in memory. Never run a service manager, network
        # request, or data migration, even on a machine with the services installed.
        source = source.replace("launchctl ", "service_stub ").replace("curl ", "health_stub ")
        source = source.replace("rsync -aH ", "copy_stub ").replace("sleep 2", ":")
        stubs = """
service_stub() { [[ "$1" != "$fail" ]]; }
health_stub() { [[ "$fail" != "health" ]]; }
copy_stub() { echo copying; }
"""
        with tempfile.TemporaryDirectory() as home:
            config = Path(home) / ".taildrive"
            (config / "garage").mkdir(parents=True)
            (config / "garage/config.toml").write_text('metadata_dir = "meta"\ndata_dir = "data"\n')
            (config / "taildrive.env").write_text("TAILDRIVE_QUOTA_BYTES=1\n")
            return subprocess.run(
                ["bash", "-c", stubs + source, "migration", "--target", home + "/dest", "--quota-gb", "1"],
                env={"HOME": home, "fail": fail, "PATH": "/usr/bin:/bin"},
                capture_output=True, text=True, check=False,
            )

    def test_stop_failure_prevents_copy(self):
        result = self.migration("bootout")
        self.assertNotIn("copying", result.stdout)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.migration("none").returncode, 0)

    def test_health_failure_prevents_success(self):
        result = self.migration("health")
        self.assertNotIn("migration complete", result.stdout)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.migration("none").returncode, 0)

    def test_installs_optional_media_helper(self):
        source = (ROOT / "scripts/install-server.sh").read_text()
        # Run only the copy step with a synthetic, already extracted archive.
        copy = source[source.index('mkdir -p "$bin_dir"'):source.index('if [ -n "$web_dir"')]
        with tempfile.TemporaryDirectory() as temp:
            extracted = Path(temp) / "extracted"
            extracted.mkdir()
            dest = Path(temp) / "bin"
            env = {"tmp_dir": temp, "bin_dir": str(dest), "PATH": "/usr/bin:/bin"}
            (extracted / "taildrive-server").write_bytes(b"server")
            subprocess.run(["sh", "-ec", copy], env=env, check=True)
            self.assertEqual((dest / "taildrive-server").read_bytes(), b"server")
            helper = "taildrive-media-thumb"
            (extracted / helper).write_bytes(b"updated helper")
            subprocess.run(["sh", "-ec", copy], env=env, check=True)
            self.assertEqual((dest / helper).read_bytes(), b"updated helper")
            self.assertTrue((dest / helper).stat().st_mode & 0o111)


if __name__ == "__main__":
    unittest.main()
