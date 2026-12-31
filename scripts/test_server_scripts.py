"""Exercise server maintenance control flow with isolated directories and no services."""
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


class ServerScripts(unittest.TestCase):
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
