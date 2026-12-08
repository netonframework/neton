"""Run pinned public neton-app against this workflow's signed candidate artifacts."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
from time import sleep as retry_sleep
from zipfile import ZipFile

from openapi_bundle import digest, verify
from reference_gate import require, run_logged


CENTRAL_429 = re.compile(
    r"Could not (?:GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/[^']+'\. Received status code 429 from server"
    r"|Failed to get resource: (?:GET|HEAD)\. \[HTTP HTTP/[\d.]+ 429 Too Many Requests: "
    r"https://repo\.maven\.apache\.org/maven2/[^\]\s]+\]"
)
RESOLUTION_FAILURE = re.compile(r"Could not resolve (?:all |plugin )?(?:artifacts?|dependencies|files)|Repository MavenRepo is disabled", re.I)
TASK_STARTED = re.compile(r"^(?:> Task\s|Task ':.*' started\.|Tasks to be executed:)", re.M)


def run_candidate_build(command, log, **kwargs):
    """Retry only a pre-task Maven Central throttle, retaining the diagnostic logs."""
    for attempt in range(3):
        try:
            run_logged(command, log, **kwargs)
            return
        except subprocess.CalledProcessError:
            if attempt == 2:
                raise
            output = log.read_text(encoding="utf-8", errors="replace")
            if TASK_STARTED.search(output) or not (CENTRAL_429.search(output) and RESOLUTION_FAILURE.search(output)):
                raise
            log.rename(log.with_stem(f"{log.stem}-throttled-{attempt + 1}"))
            delay = (attempt + 1) * 30
            print(f"Maven Central throttled candidate configuration; retrying in {delay}s", flush=True)
            retry_sleep(delay)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--candidate", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--target", required=True, choices=["macosArm64", "linuxX64", "mingwX64"])
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
    pin = (root / "tools/ci/neton-app.lock").read_text().strip()
    require(re.fullmatch(r"[0-9a-f]{40}", pin), "Invalid reference application pin")
    candidate = args.candidate.resolve()
    manifest = json.loads((candidate / "evidence.json").read_text())
    require(manifest["passed"] and manifest["revision"] == revision, "Candidate gate failed or revision mismatch")
    repository = candidate / "repository"
    for item in manifest["repository"]["files"]:
        file = (repository / item["path"]).resolve()
        require(file.is_relative_to(repository.resolve()) and file.is_file(), "Missing/escaping candidate file")
        require(file.stat().st_size == item["size"] and hashlib.sha256(file.read_bytes()).hexdigest() == item["sha256"], "Candidate payload changed after signature verification")
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    app = output / "app"
    env = {k: v for k, v in os.environ.items() if not k.startswith("ORG_GRADLE_PROJECT_")}
    env["GRADLE_USER_HOME"] = str(output / "gradle-home")
    run_logged(["git", "clone", "--no-checkout", "https://github.com/netonframework/neton-app.git", str(app)],
               output / "checkout.log", cwd=root, env=env, timeout=120)
    run_logged(["git", "checkout", "--detach", pin], output / "pin.log", cwd=app, env=env, timeout=60)
    require(subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=app, text=True).strip() == pin, "Application pin mismatch")
    wrapper = app / ("gradlew.bat" if os.name == "nt" else "gradlew")
    # Retain repository-resolution diagnostics for the Linux candidate's isolated Gradle home.
    diagnostics = ["--info"] if args.target == "linuxX64" else []
    command = [str(wrapper), "--no-daemon", "--console=plain", "--max-workers=2", *diagnostics, f"-PnetonVersion={manifest['version']}",
               f"-Pneton.repository={repository}", "linkReleaseExecutable" + args.target[0].upper() + args.target[1:]]
    for attempt in (1, 2):
        run_candidate_build(command, output / f"build-{attempt}.log", cwd=app, env=env, timeout=2400)
    binary = app / f"build/bin/{args.target}/releaseExecutable/neton-app.{'exe' if os.name == 'nt' else 'kexe'}"
    run_logged([os.sys.executable, str(app / "scripts/runtime_smoke.py"), "--binary", str(binary),
                "--candidate", manifest["version"], "--output", str(output / "runtime")],
               output / "runtime.log", cwd=app, env=env, timeout=300)
    evidence = json.loads((output / "runtime/evidence.json").read_text())
    require(evidence["passed"], "Application runtime failed")
    env["NETON_OPENAPI_PYTHON"] = os.sys.executable
    contract_log = output / "openapi-release.log"
    contract_command = [
        *command[:-1], "-Pneton.openApi=true", "-Pneton.openapiEnvironment=production",
        f"-Pneton.contractTools={root}", "--warning-mode=fail", "stageOpenApiRelease",
    ]
    run_candidate_build(contract_command, contract_log, cwd=app, env=env, timeout=2400)
    release = output / "openapi"
    release.mkdir()
    archive_name = f"neton-app-openapi-{args.target}.zip"
    distribution = app / "build/distributions" / archive_name
    shutil.copyfile(distribution, release / archive_name)
    with ZipFile(distribution) as archive:
        expected = {binary.name, "contract.zip", "contract.sha256", "link-inventory.json"}
        require(set(archive.namelist()) == expected and len(archive.namelist()) == len(expected),
                "Incomplete OpenAPI release archive")
        inventory = archive.read("link-inventory.json")
        checksum = archive.read("contract.sha256").decode().strip()
        bundle = release / "contract.zip"
        bundle.write_bytes(archive.read("contract.zip"))
        require(digest(archive.read(binary.name)) == json.loads(inventory)["executable"]["sha256"]
                == digest(binary.read_bytes()), "Staged executable differs from the verified application")
        verify(bundle, inventory, checksum)
        require(f"NETON_PRODUCTION_OPENAPI_OK {checksum}" in contract_log.read_text(encoding="utf-8", errors="replace"),
                "External validator and generated client did not verify this bundle")
    evidence["openapi"] = {"version": "3.2.1", "bundleSha256": checksum, "archiveSha256": digest(distribution.read_bytes())}
    evidence.update(frameworkRevision=revision, applicationRevision=pin, target=args.target)
    (output / "evidence.json").write_text(json.dumps(evidence, indent=2))

if __name__ == "__main__":
    main()
