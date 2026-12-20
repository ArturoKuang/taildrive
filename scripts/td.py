"""TailDrive developer entrypoint. All paths and subprocesses are repository-relative."""
import argparse
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from dataclasses import asdict, replace
from pathlib import Path

from td_plan import ANDROID, ROOT, Step, UI, WEB_SETUP, client_checks, verification
from td_topics import TOPICS, TRIALS, owner


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT)


def changes(staged=False, base=None):
    def diff(*args):
        # Both sides of a rename matter. Preserve whitespace and non-ASCII paths.
        return git("diff", "--name-only", "--no-renames", "-z", *args, "--")
    data = diff("--cached")
    if not staged:
        if base:
            ref = git("rev-parse", "--verify", "--end-of-options", base + "^{commit}").decode().strip()
            data += diff(ref + "...HEAD")
        data += diff() + git("ls-files", "--others", "--exclude-standard", "-z")
    return sorted({os.fsdecode(f) for f in data.split(b"\0") if f and f != b"paseo.json"})


def setup(topic):
    if not topic:
        return [WEB_SETUP, UI[0], Step("Warm Rust tests", ("cargo", "test", "--workspace", "--locked", "--no-run"))]
    steps = []
    for check in TOPICS[topic]["checks"]:
        if check.counter == "rust":
            steps.append(Step("Warm Rust tests", (*check.argv, "--no-run")))
        elif check.counter == "android":
            steps.append(Step("Warm Android", ("gradle", "compileDebugUnitTestKotlin", "--no-daemon"), ANDROID))
        elif check == WEB_SETUP or check == UI[0] or check.name == "Swift prerequisites":
            steps.append(check)
    return steps


def topic_map(names):
    files = set()
    owners = {}
    topics = {}
    for name in names:
        data = TOPICS[name]
        for path, symbol in data["sources"].items():
            files.add(path)
            owners.setdefault(owner(path), {})[path] = symbol
        topics[name] = {"invariant": data["invariant"], "checks": [asdict(s) for s in data["checks"]]}
    return {"topics": topics, "owners": owners, "delivery": [s.name for s in verification(files)]}


def doctor():
    tools = ["git", "cargo", "rustfmt", "cargo-clippy", "cargo-audit", "cargo-kani", "swift",
             "node", "npm", "gradle", "java", "gitleaks", "actionlint", "shellcheck"]
    paths = {tool: shutil.which(tool) for tool in tools}
    paths["TLC"] = os.environ.get("TLA2TOOLS_JAR", str(Path.home() / "ci/tools/tla2tools.jar"))
    paths["NDK"] = os.environ.get("ANDROID_NDK_HOME", os.environ["ANDROID_HOME"] + "/ndk/28.2.13676358")
    paths["web"] = str(ROOT / "web/node_modules/.bin/tsc")
    return {"target": os.environ.get("CARGO_TARGET_DIR", str(ROOT / "target")),
            "available": {k: bool(v and Path(v).exists()) for k, v in paths.items()},
            "branch": git("branch", "--show-current").decode().strip()}


def count_tests(kind, output):
    if kind == "android":
        reports = ROOT / ANDROID / "app/build/test-results/testDebugUnitTest"
        suites = [ET.parse(p).getroot() for p in reports.glob("TEST-*.xml")]
        return sum(int(s.get("tests", 0)) - int(s.get("skipped", 0)) for s in suites)
    if kind == "swift":
        return max([0, *map(int, re.findall(r"Executed (\d+) tests?", output))])
    if kind == "rust":
        return sum(map(int, re.findall(r"test result: \w+\. (\d+) passed", output)))
    if kind == "web":
        return sum(map(int, re.findall(r"UI cases passed: (\d+)", output)))
    return None


def unavailable(step):
    if "/" not in step.argv[0] and not shutil.which(step.argv[0]):
        return step.argv[0]
    if step.name.startswith("Static") and "--staged" not in step.argv:
        tools = ["cargo", "cargo-clippy", "cargo-audit", "rustfmt", "gitleaks", "shellcheck", "actionlint"]
        if sys.platform == "darwin":
            tools.append("swiftc")
        missing = [tool for tool in tools if not shutil.which(tool)]
        if missing:
            return ", ".join(missing)
    if step.name.startswith("Kani") and not shutil.which("cargo-kani"):
        return "cargo-kani"
    if step.name.startswith("TLC") and not Path(
            os.environ.get("TLA2TOOLS_JAR", Path.home() / "ci/tools/tla2tools.jar")).is_file():
        return "tla2tools.jar"
    if (step.cwd == "clients/macos" or "Swift" in step.name) and (sys.platform != "darwin" or not shutil.which("swiftc")):
        return "macOS with Swift"
    return None


def run(steps, args):
    records = []
    failed = False
    for step in steps:
        row = asdict(step)
        records.append(row)
        if not args.json:
            print(f"[{step.cwd}] {shlex.join(step.argv)}", flush=True)
        if args.dry_run:
            row["status"] = "planned"
            continue
        if failed:
            row["status"] = "not run"
            continue
        missing = unavailable(step)
        start = time.monotonic()
        if missing:
            row.update(status="unavailable", reason=missing)
        else:
            env = os.environ.copy()
            if step.name.startswith("Kani"):
                env["CARGO_TARGET_DIR"] = env.get("KANI_TARGET_DIR", str(ROOT / "target/kani"))
            try:
                with subprocess.Popen(step.argv, cwd=ROOT / step.cwd, env=env, text=True,
                                      errors="replace", stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as proc:
                    lines = []
                    for line in proc.stdout:
                        print(line, end="", file=sys.stderr if args.json else sys.stdout, flush=True)
                        if step.counter and ("test result:" in line or "Executed " in line or "UI cases passed:" in line):
                            lines.append(line)
                row["status"] = "failed" if proc.returncode else "passed"
                if step.counter:
                    row["tests"] = count_tests(step.counter, "".join(lines))
                    if not proc.returncode and not row["tests"]:
                        row.update(status="failed", reason="no matching tests")
            except (OSError, ET.ParseError) as error:
                row.update(status="failed", reason=str(error))
        row["seconds"] = round(time.monotonic() - start, 3)
        failed = row["status"] != "passed"
        if not args.json:
            print(f"{row['status']} {step.name} ({row['seconds']}s) {row.get('reason', '')}", flush=True)
    if args.json:
        print(json.dumps(records, indent=2))
    elif not steps:
        print("No applicable checks.")
    elif failed:
        print("Stopped. Remaining checks were not run.", file=sys.stderr)
    return int(failed)


def main():
    os.chdir(ROOT)
    os.environ.setdefault("ANDROID_HOME", os.environ.get("ANDROID_SDK_ROOT", "/opt/homebrew/share/android-commandlinetools"))
    if sys.platform == "darwin":
        os.environ.setdefault("JAVA_HOME", "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home")
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    for command in ("setup", "map", "test", "verify", "doctor", "bench"):
        cmd = sub.add_parser(command)
        cmd.add_argument("--json", action="store_true")
        if command in ("setup", "test", "verify", "bench"):
            cmd.add_argument("--dry-run", action="store_true")
        if command in ("setup", "test"):
            cmd.add_argument("topic", choices=sorted(TOPICS), nargs="?" if command == "setup" else None)
        if command == "map":
            cmd.add_argument("topics", nargs="*", help="one or more topics, omit to list all")
        if command == "verify":
            cmd.add_argument("--working", action="store_true", help="exclude already committed changes")
            mode = cmd.add_mutually_exclusive_group()
            mode.add_argument("--staged", action="store_true")
            mode.add_argument("--all", action="store_true")
            mode.add_argument("--clients", action="store_true", help="client tests after the formal gate in CI")
            mode.add_argument("--base", help="include commits since merge base, default origin/main")
    args = parser.parse_args()
    if args.command == "doctor":
        result = doctor()
        if args.json:
            print(json.dumps(result, indent=2))
        else:
            print("Branch", result["branch"], "\nTarget", result["target"])
            for k, v in result["available"].items():
                print("ok" if v else "missing", k)
        return 0
    if args.command == "map":
        for topic in args.topics:
            if topic not in TOPICS:
                parser.error("Unknown topic. Choose " + ", ".join(TOPICS))
        data = topic_map(args.topics or TOPICS.keys())
        if args.json:
            print(json.dumps(data, indent=2))
        else:
            for name, info in data["topics"].items():
                print(f"./td test {name}   {info['invariant']}")
            if args.topics:
                for group, paths in data["owners"].items():
                    print(group)
                    for path, symbol in paths.items():
                        print(" ", path, symbol)
                print("Affected checks", ", ".join(data["delivery"]))
        return 0
    if args.command == "bench":
        steps = [replace(s, name=f"{ref} {topic} / {s.name}") for ref, topic in TRIALS.items()
                 for s in TOPICS[topic]["checks"]]
        return run(steps, args)
    if args.command == "setup":
        return run(setup(args.topic), args)
    if args.command == "test":
        return run(TOPICS[args.topic]["checks"], args)
    if args.clients:
        return run(client_checks(), args)
    base = args.base or (None if args.working or args.staged else "origin/main")
    files = [] if args.all else changes(args.staged, base)
    return run(verification(files, all_checks=args.all, staged=args.staged), args)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except subprocess.CalledProcessError as error:
        sys.exit(f"Could not determine changed files ({error}).")
