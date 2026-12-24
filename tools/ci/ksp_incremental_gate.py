#!/usr/bin/env python3
"""Native compiler/linker acceptance of KSP clean/no-op/add/modify/delete.

Only writes generated test inputs in a newly-created output directory. Never
edits tracked sources. Run on a fresh checkout; retain logs on failure.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import random
import re
import shutil
import subprocess
import tempfile
import time


def require(value, message):
    if not value:
        raise RuntimeError(message)


def snapshot(directory):
    return {str(p.relative_to(directory)): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted(directory.rglob("*.kt"))}


def build_command(command, root, out, stage):
    # Never replay a stage whose output must be compared to the immediately preceding state.
    if os.name != "nt" and stage == "clean":
        return ["bash", str(root / "tools/ci/retry-gradle-central.sh"), str(out / "clean-central"), *command]
    return command


class CleanThrottle(RuntimeError):
    """Only a clean Maven Central throttle can start a new acceptance run."""


def check_build(log_path, stage, returncode):
    if not returncode:
        return
    log = log_path.read_text(errors="replace")
    if re.search(r"https://(?:repo\.maven\.apache\.org|repo1\.maven\.org)/maven2/[^\n ]+[^\n]*Received status code 429\b", log):
        reason = "Maven Central throttled dependency resolution"
        # Gradle can mark the consuming task FAILED before the compiler runs.
        failed_task = re.search(r"^> Task .* FAILED$", log, re.M)
        resolution = re.search(r"Could not (?:resolve|download|get resource)|Could not determine the dependencies", log)
        compilation = re.search(r"Compilation (?:failed|error)|^e: file:|Linker command failed", log, re.M)
        if stage == "clean" and not compilation and (not failed_task or resolution):
            raise CleanThrottle(f"{stage}: {reason} (exit {returncode})")
    elif "Could not resolve" in log:
        reason = "dependency resolution failed"
    elif "Compilation failed" in log or "Compilation error" in log:
        reason = "compiler failure"
    else:
        reason = "Native build failed"
    message = f"{stage}: {reason} (exit {returncode}), see {stage}.log"
    raise RuntimeError(message)


def inspect_generated(directory, stage):
    files = list(directory.rglob("*.kt"))
    require(any(p.name == "AnchorTable.kt" for p in files), "Anchor table was not generated")
    text = "\n".join(p.read_text(encoding="utf-8") for p in files)
    require("import sqlx4k" not in text, "Generated sources expose the SQL driver")
    manifests = [p for p in files if p.name == "GeneratedApplicationModules.kt"]
    require(len(manifests) == 1, "Expected exactly one generated application registry")
    manifest = manifests[0].read_text(encoding="utf-8")
    manifest_literal = next(line.split(" = ", 1)[1] for line in manifest.splitlines()
                            if "const val manifestJson" in line)
    payload = json.loads(manifest_literal)
    dependencies = ["catalog"] if stage == "add" else []
    module = json.loads(payload)["modules"][0]
    require(module["declaredDependencies"] == dependencies,
            "Application Manifest did not track the current dependency edges")
    routes = module["routes"]
    if stage in ("add", "modify"):
        suffix = "before" if stage == "add" else "after"
        require([(route["method"], route["pattern"], route["permission"], route["capabilities"])
                 for route in routes] == [("GET", f"/billing/{suffix}", f"invoice:{suffix}", [])],
                "Application Manifest did not track the current route and permission")
    else:
        require(routes == [], "Deleted or absent route survived in the Application Manifest")
    require(hashlib.sha256(payload.encode()).hexdigest() in manifest, "Application Manifest digest mismatch")
    if stage in ("add", "modify"):
        require(any(p.name == "TransientTable.kt" for p in files), "Added table missing")
        require(("gate_before" if stage == "add" else "gate_after") in text,
                "Column change absent from generated code")
    if stage == "modify":
        require("gate_before" not in text, "Old column survived modification")
    if stage == "delete":
        require("Transient" not in text and "gate_after" not in text,
                "Deleted entity remains in generated sources")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", required=True,
                        choices=["macosArm64", "linuxX64", "linuxArm64", "mingwX64"])
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--defer-native-execution", action="store_true")
    parser.add_argument("--run-artifact", type=Path)
    args = parser.parse_args()
    hosts = {"macosArm64": ("Darwin", {"arm64", "aarch64"}),
             "linuxX64": ("Linux", {"x86_64", "amd64"}),
             "linuxArm64": ("Linux", {"arm64", "aarch64"}),
             "mingwX64": ("Windows", {"amd64", "x86_64"})}
    system, arches = hosts[args.target]
    native_host = platform.system() == system and platform.machine().lower() in arches
    cross_arm = (args.defer_native_execution and args.target == "linuxArm64"
                 and platform.system() == "Linux" and platform.machine().lower() == "x86_64")
    require(native_host or cross_arm, "Build on a supported compiler host; execute on the target's native host")
    root = Path(__file__).resolve().parents[2]
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    if args.run_artifact:
        require(native_host and not args.defer_native_execution, "Artifact execution must be native")
        evidence = json.loads((args.run_artifact / "evidence.json").read_text())
        require(evidence.get("target") == args.target and evidence.get("buildPassed") is True
                and evidence.get("sourceClean") is True and evidence.get("passed") is False,
                "Wrong target or incomplete build evidence")
        require(evidence.get("revision") == os.environ.get("GITHUB_SHA"), "Artifact candidate mismatch")
        require([s["stage"] for s in evidence["stages"]] == ["clean", "no-op", "add", "modify", "delete"],
                "Missing incremental stages")
        try:
            for stage in evidence["stages"]:
                binary = args.run_artifact / "binaries" / (stage["stage"] + ".kexe")
                require(hashlib.sha256(binary.read_bytes()).hexdigest() == stage["binarySha256"],
                        "Artifact checksum mismatch")
                binary.chmod(0o700)
                run = subprocess.run([str(binary.resolve())], capture_output=True, text=True, timeout=30)
                (out / (stage["stage"] + ".log")).write_text(run.stdout + run.stderr)
                require(run.returncode == 0 and "NETON_KSP_INCREMENTAL_OK" in run.stdout,
                        "Native artifact execution failed")
                stage["exitCode"] = run.returncode
            evidence["executionHost"] = platform.platform()
            evidence["passed"] = True
        finally:
            (out / "evidence.json").write_text(json.dumps(evidence, indent=2) + "\n")
        return
    if platform.system() == "Linux" and os.environ.get("GITHUB_ACTIONS") == "true":
        isolated_builds(root, out, args)
    else:
        run_stages(root, out, args)


def isolated_builds(root, out, args):
    # A failed configuration can leave project state even before KSP starts.
    # Each subsequent attempt gets a separate checkout of the same commit.
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
    require(revision == os.environ["GITHUB_SHA"], "Wrong incremental candidate")
    for attempt in range(1, 5):
        try:
            if attempt == 1:
                return run_stages(root, out, args)
            with tempfile.TemporaryDirectory() as tmp:
                fresh = Path(tmp) / "candidate"
                subprocess.run(["git", "clone", "--quiet", "--no-local", "--depth=1", "--no-checkout", str(root), str(fresh)], check=True)
                subprocess.run(["git", "checkout", "--quiet", "--detach", revision], cwd=fresh, check=True)
                return run_stages(fresh, out, args, alternate_central=attempt % 2 == 0)
        except CleanThrottle:
            if attempt == 4:
                raise
            archive = out / f"throttled-{attempt}"
            archive.mkdir()
            for name in ("sources", "billing-sources", "evidence.json", "clean.log", "clean-central-1.log"):
                (out / name).rename(archive / name)
            print(f"::warning::Clean build {attempt} hit Maven Central 429. Restarting in a fresh checkout.", flush=True)
            # Stagger simultaneous Linux jobs sharing the runner's egress IP.
            time.sleep(30 * 2 ** (attempt - 1) + random.uniform(0, 15))


def run_stages(root, out, args, *, alternate_central=False):
    sources = out / "sources"
    sources.mkdir()
    billing = out / "billing-sources"
    billing.mkdir()
    fixture = root / "examples/ksp-incremental"
    require(not (fixture / "build").exists(), "Use fresh fixture outputs")
    generated = fixture / f"build/generated/ksp/{args.target}/{args.target}Main/kotlin"
    evidence = {"passed": False, "buildPassed": False, "target": args.target, "stages": [],
                "buildHost": platform.platform(),
                "revision": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()}
    wrapper = "gradlew.bat" if os.name == "nt" else "./gradlew"
    capital = args.target[0].upper() + args.target[1:]
    command = [str(root / wrapper) if os.name == "nt" else wrapper,
               "--console=plain", "--warning-mode=fail", "--no-build-cache",
               "-Pnetonstream.local=false",
               f"-Pgate.target={args.target}", f"-Pgate.sources={sources}", f"-Pgate.billingSources={billing}",
               "-Pksp.incremental=true",
               f":examples:ksp-incremental:linkReleaseExecutable{capital}"]
    if alternate_central:
        command[1:1] = ["-I", "tools/ci/ksp-central-fallback.init.gradle"]
    binary = fixture / f"build/bin/{args.target}/releaseExecutable" / (
        "ksp-incremental.exe" if os.name == "nt" else "ksp-incremental.kexe")
    previous = initial = None
    try:
        require(not subprocess.check_output(["git", "status", "--porcelain"], cwd=root, text=True).strip(),
                "Incremental release evidence requires clean committed inputs")
        evidence["sourceClean"] = True
        for stage in ("clean", "no-op", "add", "modify", "delete"):
            entity = sources / "Transient.kt"
            controller = billing / "InvoiceController.kt"
            if stage in ("clean", "add", "modify"):
                deps = '"catalog"' if stage == "add" else ""
                (billing / "Billing.kt").write_text('''package fixture.billing
import neton.core.annotations.Module
@Module(id = "billing", dependsOn = [%s])
object Billing
''' % deps)
            if stage in ("add", "modify"):
                suffix = "before" if stage == "add" else "after"
                controller.write_text('''package fixture.billing
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.annotations.Permission

@Serializable
data class ReceiptView(@SerialName("receipt_id") val id: String, val count: Int = 0)

@Controller("/billing")
@Permission("invoice:class")
class InvoiceController {
    @Get("/%s")
    @Permission("invoice:%s")
    fun read(): ReceiptView = ReceiptView("gate")
}
''' % (suffix, suffix))
                column = "gate_before" if stage == "add" else "gate_after"
                entity.write_text('''package fixture
import neton.database.annotations.Id
import neton.database.annotations.Table
import neton.database.annotations.Column
@Table("gate_transient")
data class Transient(@Id val id: Long = 0,
    @Column(name = "%s") val value: String = "")
fun compiledTransient() = TransientTable.toString()
''' % column)
            elif stage == "delete":
                entity.unlink()
                controller.unlink()
            with (out / f"{stage}.log").open("w") as log:
                result = subprocess.run(build_command(command, root, out, stage), cwd=root,
                                        stdout=log, stderr=subprocess.STDOUT, timeout=1800)
            check_build(out / f"{stage}.log", stage, result.returncode)
            inspect_generated(generated, stage)
            current = snapshot(generated)
            if stage == "clean":
                initial = current
            if stage == "no-op":
                require(current == previous, "No-op build changed generated code")
            if stage == "delete":
                require(current == initial, "Deleting the transient input did not restore clean output")
            exit_code = None
            if args.defer_native_execution:
                (out / "binaries").mkdir(exist_ok=True)
                shutil.copy2(binary, out / "binaries" / (stage + ".kexe"))
            else:
                result = subprocess.run([str(binary)], capture_output=True, text=True, timeout=30)
                require(result.returncode == 0 and "NETON_KSP_INCREMENTAL_OK" in result.stdout,
                        f"{stage}: Native executable failed: {result.stderr}")
                exit_code = result.returncode
            evidence["stages"].append({"stage": stage, "generated": current,
                                      "binarySha256": hashlib.sha256(binary.read_bytes()).hexdigest(),
                                      "exitCode": exit_code, "command": command})
            previous = current
        require(subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
                == evidence["revision"], "Candidate revision changed during acceptance")
        require(not subprocess.check_output(["git", "status", "--porcelain"], cwd=root, text=True).strip(),
                "Candidate sources changed during acceptance")
        evidence["buildPassed"] = True
        evidence["passed"] = not args.defer_native_execution
    except Exception as error:
        evidence["failure"] = f"{type(error).__name__}: {error}"
        raise
    finally:
        (out / "evidence.json").write_text(json.dumps(evidence, indent=2) + "\n")


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as error:
        if os.environ.get("GITHUB_ACTIONS") == "true":
            message = str(error).splitlines()[0].replace("%", "%25")
            print(f"::error::{message}", flush=True)
        raise
