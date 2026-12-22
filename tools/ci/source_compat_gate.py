"""Compile immutable consumer examples and assert opt-in boundaries fail closed."""
import argparse
import hashlib
import re
import json
import os
from pathlib import Path
import subprocess

CASES = {"stable": None, "opt-in": None, "internal": "internal Neton API",
         "http-internal": "internal Neton API",
         "websocket": "ExperimentalWebSocketEngineApi",
         "legacy-websocket": "Unresolved reference 'ws'",
         "global-identity": "Unresolved reference 'currentUser'"}

def consumer_task(target):
    return ":examples:api-compat:compileKotlin" + target[0].upper() + target[1:]


def matches(task, case, code, log):
    expected = CASES[case]
    lines = log.replace("\\", "/").splitlines()
    marker = "> Task " + task
    if expected is None:
        return code == 0 and marker in lines
    errors = [line for line in lines if line.startswith("e: ")]
    return (code != 0 and marker + " FAILED" in lines and bool(errors)
            and all(f"/cases/{case}/Consumer.kt:" in line and expected in line for line in errors))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", default="macosArm64", choices=["macosArm64", "linuxX64", "mingwX64"])
    target = parser.parse_args().target
    root = Path(__file__).resolve().parents[2]
    output = root / "build/source-compat" / target
    output.mkdir(parents=True, exist_ok=True)
    task = consumer_task(target)
    baseline = json.loads(Path(__file__).with_name("consumer-baseline.json").read_text())
    compiler = re.search(r'^kotlin = "([^"]+)"', (root / "gradle/libs.versions.toml").read_text(), re.M)[1]
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
    dirty = bool(subprocess.check_output(["git", "status", "--porcelain"], cwd=root))
    evidence = {case: dict(caseId="B1-01/" + case, baseline=baseline["revision"], candidate=revision,
                           dirty=dirty, target=target, kotlin=compiler, expected=diagnostic,
                           passed=False, status="BLOCKED") for case, diagnostic in CASES.items()}
    report = output / "evidence.json"
    report.write_text(json.dumps(evidence, indent=2))
    for case, row in evidence.items():
        source = root / "examples/api-compat/cases" / case / "Consumer.kt"
        row["inputSha256"] = hashlib.sha256(source.read_bytes().replace(b"\r\n", b"\n")).hexdigest()
        if row["inputSha256"] != baseline["consumers"][case]:
            raise RuntimeError(f"Changed compatibility consumer: {case}")
        result = subprocess.run([str(root / ("gradlew.bat" if os.name == "nt" else "gradlew")),
            "--no-daemon", "--console=plain", "--no-build-cache", "-Pnetonstream.local=false",
            f"-Pcompat.case={case}", task, "--rerun"], cwd=root, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, text=True, timeout=1200)
        log = output / (case + ".log")
        log.write_text(result.stdout)
        passed = matches(task, case, result.returncode, result.stdout)
        row.update(passed=passed, status="PASS" if passed else "FAIL", exitCode=result.returncode,
                   log=log.name, logSha256=hashlib.sha256(log.read_bytes()).hexdigest())
        report.write_text(json.dumps(evidence, indent=2))
        if not passed:
            raise RuntimeError(f"Source compatibility case {case} failed; see {log}")


if __name__ == "__main__":
    main()
