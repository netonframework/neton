"""Run the route inventory and controller wire comparison on an idle KSP fixture."""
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


def exercise(target):
    task = MODULE + ":kspKotlin" + target[0].upper() + target[1:]
    wrapper = ROOT / ("gradlew.bat" if target == "mingwX64" else "gradlew")

    def check(stage, folder, paths, clean=False, cache=False, late=False):
        result = subprocess.run([
            wrapper, "--project-cache-dir", Path(work) / "gradle",
            f"-Pgate.contractOutput={Path(work) / 'build'}",
            "--console=plain", "--max-workers=2", "-Pnetonstream.local=false",
            f"-Pgate.target={target}", f"-Pgate.billingSources={folder}", "-Pksp.incremental=true",
            *(["-Pgate.lateProcessor=true"] if late else []),
            "--build-cache" if cache else "--no-build-cache",
            *([MODULE + ":clean"] if clean else []), task,
        ], cwd=ROOT, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=600)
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
        if late and ("BillingRouteInitializer.registerRoutes(engine, null)" not in code
                     or "BillingRouteInitializer.initialize(ctx)" not in code
                     or "LateReply.serializer()" not in code):
            raise AssertionError("late DTO or registration missing")
        print(stage, expected, flush=True)
        return files

    with tempfile.TemporaryDirectory() as work:
        # Isolate the billing module from the normal Native wire fixture and its caches.
        output = Path(work) / "build/generated/ksp" / target
        first = Path(work) / "first"
        first.mkdir()
        (first / "Billing.kt").write_text('''package fixture.billing
import neton.core.annotations.Module
@Module(id = "billing", dependsOn = [])
object Billing
''')
        controller(first, "A", "alpha")
        controller(first, "B", "beta")
        original = check("seed", first, ["alpha", "beta"], clean=True, cache=True)
        second = Path(work) / "second"
        shutil.copytree(first, second)
        if check("restore", second, ["alpha", "beta"], clean=True, cache=True) != original:
            raise AssertionError("relocated output differs")
        controller(second, "A", "changed")
        check("edit", second, ["changed", "beta"])
        (second / "B.kt").unlink()
        check("remove sibling", second, ["changed"])
        (second / "A.kt").unlink()
        empty = check("remove last", second, [])
        if check("clean empty", second, [], clean=True) != empty:
            raise AssertionError("stale output after last route removal")
        controller(second, "Generated", "restored")
        restored = check("reintroduce", second, ["restored"])
        if check("clean restored", second, ["restored"], clean=True) != restored:
            raise AssertionError("restored output differs from clean")

        source = first / "A.kt"
        (first / "B.kt").unlink()
        source.write_text(source.read_text().replace('String = "ok"', 'LateReply = LateReply(1)'))
        late = check("late seed", first, ["alpha", "late"], clean=True, cache=True, late=True)
        third = Path(work) / "third"
        shutil.copytree(first, third)
        if check("restore", third, ["alpha", "late"], clean=True, cache=True, late=True) != late:
            raise AssertionError("late-round outputs differ after cache restoration")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", required=True, choices=["macosArm64", "linuxX64", "mingwX64"])
    exercise(parser.parse_args().target)
