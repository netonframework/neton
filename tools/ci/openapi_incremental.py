"""Compare real generated files across independent project roots and incremental histories."""
import argparse
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
MODULE = ":examples:ksp-incremental:billing"


def controller(folder, name, path):
    (folder / f"{name}.kt").write_text(f'''package fixture.billing
import neton.core.annotations.Controller
import neton.core.annotations.Get
@Controller("/billing")
class {name} {{
    @Get("/{path}")
    fun read(): String = "ok"
}}
''')


def checkout(destination):
    # Copy tracked working files, including local changes, without build outputs or project caches.
    files = subprocess.check_output(["git", "ls-files", "-z", "--cached"], cwd=ROOT).decode().split("\0")
    for name in filter(None, files):
        source = ROOT / name
        if source.is_file():
            (destination / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, destination / name)


def exercise(target):
    task = MODULE + ":kspKotlin" + target[0].upper() + target[1:]
    wrapper = "gradlew.bat" if target == "mingwX64" else "gradlew"

    def check(stage, folder, paths, clean=False, cache=False, late=False):
        project = folder.parent
        output = project / "gate-output/generated/ksp" / target
        result = subprocess.run([
            project / wrapper, f"-Pgate.nativeClasspath={classpath}",
            f"-Pgate.contractOutput={project / 'gate-output'}",
            "--console=plain", "--max-workers=2", "-Pnetonstream.local=false",
            f"-Pgate.target={target}", f"-Pgate.billingSources={folder}", "-Pksp.incremental=true",
            *(["-Pgate.lateProcessor=true"] if late else []),
            "--build-cache" if cache else "--no-build-cache",
            *([MODULE + ":clean"] if clean else []), task,
        ], cwd=project, text=True, errors="replace", stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=600)
        if result.returncode or (stage == "restore" and f"{task} FROM-CACHE" not in result.stdout):
            raise RuntimeError(result.stdout[-3000:])
        files = {p.relative_to(output): p.read_text(encoding="utf-8") for p in output.rglob("*.kt")}
        code = "\n".join(files.values())
        expected = sorted("/billing/" + path for path in paths)
        manifest = sorted(re.findall(r'ModuleRouteDeclaration\("GET", "([^"]+)"', code))
        routes = sorted(re.findall(r'pattern = "([^"]+)"', code))
        if (not any(p.name == "BillingModuleManifest.kt" for p in files)
                or manifest != expected or routes != expected or code.count("override fun wireMetadata()") != len(expected)):
            raise AssertionError((stage, expected, manifest, routes, list(files), result.stdout[-1200:]))
        if expected and "控制器路由" not in code:
            raise AssertionError("KSP output lost non-ASCII text")
        if late and ("BillingRouteInitializer.registerRoutes(engine, null)" not in code
                     or "BillingRouteInitializer.initialize(ctx)" not in code
                     or "LateReply.serializer()" not in code):
            raise AssertionError("late DTO or registration missing")
        print(stage, expected, flush=True)
        return files

    with tempfile.TemporaryDirectory() as work:
        first = Path(work) / "seed" / "inputs"
        second = Path(work) / "relocated" / "inputs"
        classpath = Path(work) / "native-inputs.txt"
        producer = Path(work) / "producer"
        checkout(producer)
        subprocess.run([
            producer / wrapper, "--console=plain", "--max-workers=2", "-Pnetonstream.local=false",
            f"-Pgate.target={target}", f"-Pgate.snapshotClasspath={classpath}",
            MODULE + ":snapshotBillingClasspath",
        ], cwd=producer, check=True, timeout=600)
        checkout(first.parent)
        checkout(second.parent)
        first.mkdir()
        (first / "Billing.kt").write_text('''package fixture.billing
import neton.core.annotations.Module
@Module(id = "billing", dependsOn = [])
object Billing
''')
        controller(first, "A", "alpha")
        controller(first, "B", "beta")
        original = check("seed", first, ["alpha", "beta"], clean=True, cache=True)
        shutil.copytree(first, second)
        if check("restore", second, ["alpha", "beta"], clean=True, cache=True) != original:
            raise AssertionError("relocated output differs")
        def compare(stage, paths, late=False):
            actual = check(stage, second, paths, late=late)
            shutil.rmtree(first)
            shutil.copytree(second, first)
            expected = check("clean " + stage, first, paths, clean=True, late=late)
            if actual != expected:
                raise AssertionError(f"{stage}: generated sources differ from clean build")

        changed = "changed-" + target.lower()
        controller(second, "A", changed)
        compare("edit", [changed, "beta"])
        (second / "B.kt").unlink()
        compare("remove sibling", [changed])
        (second / "A.kt").unlink()
        compare("remove last", [])
        controller(second, "Generated", "restored")
        compare("reintroduce", ["restored"])

        (first / "Generated.kt").unlink()
        controller(first, "A", "alpha")
        source = first / "A.kt"
        source.write_text(source.read_text().replace('String = "ok"', 'LateReply = LateReply(1)'))
        late = check("late seed", first, ["alpha", "late"], clean=True, cache=True, late=True)
        shutil.rmtree(second)
        shutil.copytree(first, second)
        if check("restore", second, ["alpha", "late"], clean=True, cache=True, late=True) != late:
            raise AssertionError("late-round outputs differ after cache restoration")
        (second / "A.kt").unlink()
        compare("generated only", ["late"], late=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", required=True, choices=["macosArm64", "linuxX64", "linuxArm64", "mingwX64"])
    exercise(parser.parse_args().target)
