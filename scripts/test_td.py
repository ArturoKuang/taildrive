import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import td
from td_plan import MANIFEST, ROOT, SYNC, verification
from td_topics import TOPICS


def names(*files, **kwargs):
    return [s.name for s in verification(files, **kwargs)]


class RoutingTests(unittest.TestCase):
    def test_topics_are_live(self):
        for name, topic in TOPICS.items():
            self.assertTrue(topic["checks"], name)
            for path, symbol in topic["sources"].items():
                self.assertIn(symbol, (ROOT / path).read_text(), name + " " + path)
            for step in topic["checks"]:
                self.assertTrue((ROOT / step.cwd).is_dir())
                if step.argv[0].startswith("./scripts/"):
                    self.assertTrue(os.access(ROOT / step.argv[0], os.X_OK))
            self.assertTrue(td.topic_map([name])["delivery"])

    def test_worktree_isolation(self):
        env = dict(os.environ, CARGO_TARGET_DIR="/tmp/another-worktree", CI="false")
        out = subprocess.check_output(["./td", "doctor", "--json"], cwd=ROOT, env=env)
        self.assertEqual(json.loads(out)["target"], str(ROOT / "target"))

    def test_bad_ref_is_an_error(self):
        out = subprocess.run(["./td", "verify", "--base", "not a ref", "--dry-run"],
                             cwd=ROOT, capture_output=True)
        self.assertNotEqual(out.returncode, 0)

    def test_paths_and_metadata(self):
        with patch.object(td, "git", side_effect=[b"a name\0", b"x\ny\0", b"paseo.json\0"]):
            self.assertEqual(td.changes(), ["a name", "x\ny"])
        self.assertEqual(names("paseo.json"), [])

    def test_ffi_and_shared_cases(self):
        for path in ("crates/taildrive-ffi/src/lib.rs", SYNC):
            checks = names(path)
            for name in ("Swift prerequisites", "Swift tests", "Android JVM tests", "Android APK", "Rust tests"):
                self.assertIn(name, checks)
        self.assertIn("Android native library", names("crates/taildrive-ffi/src/lib.rs"))
        self.assertIn("TLC + canary TailDriveSync3Way", names(SYNC))

    def test_web_once_and_setup_before_static(self):
        plan = verification(["web/src/App.tsx"])
        self.assertEqual(plan[0].name, "Web dependencies")
        self.assertIn("--web-build", plan[1].argv)
        self.assertEqual(plan[-1].name, "Web fixtures")
        self.assertFalse(any("typecheck" in step.argv for step in plan))
        self.assertNotIn("Rust tests", names("web/src/App.tsx"))

    def test_covered_files_and_formal_inputs(self):
        everything = names(all_checks=True)
        for model in MANIFEST["models"]:
            gate = "TLC + canary " + model["name"]
            self.assertIn(gate, everything)
            for path in [*model["covered_files"], *(model[k] for k in ("spec", "config", "deep_config", "canary_config"))]:
                self.assertIn(gate, names(path))
                self.assertIn("Formal drift", names(path))
            self.assertIn("deep", verification([model["deep_config"]])[-1].argv)
        for proof in MANIFEST["kani_proofs"]:
            for path in [proof["path"], *proof["covered_files"]]:
                self.assertIn("Kani " + proof["package"], names(path))
            self.assertIn("Kani " + proof["package"], everything)
        for harness in MANIFEST["code_harnesses"]:
            for path in harness["covered_files"]:
                self.assertIn("Rust tests", names(path))
                self.assertIn("Formal drift", names(path))

    def test_missing_dependencies_and_empty_filters_fail(self):
        with patch("shutil.which", return_value=None):
            self.assertEqual(td.unavailable(td.Step("Android", ("gradle",))), "gradle")
        for platform in ("rust", "swift", "web"):
            self.assertEqual(td.count_tests(platform, "0 tests"), 0)
        self.assertEqual(td.count_tests("rust", "test result: ok. 2 passed"), 2)
        self.assertEqual(td.count_tests("swift", "Executed 4 tests"), 4)

    def test_old_artifacts_do_not_cross_worktrees(self):
        with tempfile.TemporaryDirectory() as tmp:
            trees = [Path(tmp) / name for name in ("one", "two")]
            for tree in trees:
                (tree / "src").mkdir(parents=True)
                (tree / "Cargo.toml").write_text('[package]\nname="probe"\nversion="0.1.0"\nedition="2021"\n')
                (tree / "src/lib.rs").write_text("#[test] fn marker_" + tree.name + "() {}")
            for tree in [*trees, trees[0]]:
                output = subprocess.check_output(
                    ["sh", "-ec", '. "$1" && cargo test --offline --quiet -- --list', "test",
                     str(ROOT / "scripts/build-env.sh")],
                    env=dict(os.environ, CI="false", CARGO_TARGET_DIR=tmp), cwd=tree, text=True)
                self.assertIn("marker_" + tree.name + ": test", output)

    def test_working_scan_includes_ignored_local_files_and_tracked_build_paths(self):
        import runpy
        scanner = runpy.run_path(str(ROOT / "scripts/scan-worktree.py"))
        with tempfile.TemporaryDirectory() as folder:
            tree = Path(folder)
            (tree / "target").mkdir()
            (tree / "target/output").write_text("generated")
            (tree / "target/tracked").write_text("tracked")
            (tree / ".gitignore").write_text("/target/\n.env\n")
            (tree / ".env").write_text("local")
            # A parent git hook may have exported its own index and worktree.
            env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
            subprocess.run(["git", "init", "--quiet"], cwd=tree, env=env, check=True)
            subprocess.run(["git", "add", "-f", "target/tracked"], cwd=tree, env=env, check=True)

            def inspect(argv):
                snapshot = Path(argv[argv.index("--source") + 1])
                self.assertTrue((snapshot / ".env").is_file())
                self.assertTrue((snapshot / "target/tracked").is_file())
                self.assertFalse((snapshot / "target/output").exists())
                return 0

            previous = Path.cwd()
            try:
                os.chdir(tree)
                with patch.dict(os.environ, env, clear=True), patch("subprocess.call", side_effect=inspect):
                    self.assertEqual(scanner["scan"](), 0)
            finally:
                os.chdir(previous)

    def test_single_formal_release_gate(self):
        release = (ROOT / ".github/workflows/release-main.yml").read_text()
        self.assertIn("uses: ./.github/workflows/formal-verify.yml", release)
        self.assertIn("needs: formal-verify", release)
        self.assertIn("needs.formal-verify.outputs.publish == 'true'", release)
        self.assertNotIn("./scripts/formal-verify.sh --mode", release)
