import hashlib
import json
import os
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path

from ksp_incremental_gate import CleanThrottle, isolated_builds, build_command, check_build, inspect_generated, snapshot


class GeneratedContractTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        (self.root / "AnchorTable.kt").write_text("object AnchorTable")
        self.manifest([])

    def manifest(self, dependencies, suffix=None):
        routes = [{"method": "GET", "pattern": f"/billing/{suffix}",
                   "permission": f"invoice:{suffix}", "capabilities": []}] if suffix else []
        payload = json.dumps({"modules": [{"declaredDependencies": dependencies, "routes": routes}]})
        digest = hashlib.sha256(payload.encode()).hexdigest()
        (self.root / "GeneratedApplicationModules.kt").write_text(
            f"const val manifestJson = {json.dumps(payload)}\nconst val manifestSha256 = \"{digest}\"\n"
        )

    def test_generated_text_ignores_windows_default_charset(self):
        read = Path.read_text
        for file in self.root.glob("*.kt"):
            file.write_bytes("// 提示 — 路由\n".encode("utf-8") + file.read_bytes())

        def windows_read(file, encoding=None):
            return read(file, encoding=encoding or "cp1252")

        with patch.object(Path, "read_text", windows_read):
            inspect_generated(self.root, "clean")

    def test_missing_anchor_fails(self):
        (self.root / "AnchorTable.kt").unlink()
        with self.assertRaises(RuntimeError):
            inspect_generated(self.root, "clean")

    def test_missing_added_table_fails(self):
        self.manifest(["catalog"], "before")
        with self.assertRaises(RuntimeError):
            inspect_generated(self.root, "add")

    def test_stale_dependency_edge_fails(self):
        self.manifest(["catalog"])
        with self.assertRaisesRegex(RuntimeError, "dependency edges"):
            inspect_generated(self.root, "delete")

    def test_stale_column_fails(self):
        self.manifest([], "after")
        (self.root / "TransientTable.kt").write_text("gate_after gate_before")
        with self.assertRaises(RuntimeError):
            inspect_generated(self.root, "modify")

    def test_stale_route_fails(self):
        self.manifest([], "before")
        with self.assertRaisesRegex(RuntimeError, "current route and permission"):
            inspect_generated(self.root, "modify")
        with self.assertRaisesRegex(RuntimeError, "absent route"):
            inspect_generated(self.root, "delete")

    def test_deleted_entity_in_aggregate_fails(self):
        (self.root / "Registry.kt").write_text("Transient")
        with self.assertRaises(RuntimeError):
            inspect_generated(self.root, "delete")

    def test_driver_import_fails(self):
        (self.root / "AnchorTable.kt").write_text("import sqlx4k.Query")
        with self.assertRaises(RuntimeError):
            inspect_generated(self.root, "clean")

    def test_snapshot_detects_content_and_deletion(self):
        first = snapshot(self.root)
        (self.root / "AnchorTable.kt").write_text("changed")
        self.assertNotEqual(first, snapshot(self.root))
        (self.root / "AnchorTable.kt").unlink()
        self.assertNotEqual(first, snapshot(self.root))

    def test_successful_stages(self):
        inspect_generated(self.root, "clean")
        inspect_generated(self.root, "no-op")
        file = self.root / "TransientTable.kt"
        file.write_text("gate_before")
        self.manifest(["catalog"], "before")
        inspect_generated(self.root, "add")
        file.write_text("gate_after")
        self.manifest([], "after")
        inspect_generated(self.root, "modify")
        file.unlink()
        self.manifest([])
        inspect_generated(self.root, "delete")


class DependencyThrottleTest(unittest.TestCase):
    def test_failure_retains_stage_and_does_not_publish_raw_logs(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        log = Path(temp.name) / "clean.log"
        log.write_text("Could not GET 'https://repo.maven.apache.org/maven2/probe'. Received status code 429")
        with self.assertRaisesRegex(RuntimeError, "clean: Maven Central") as failure:
            check_build(log, "clean", 1)
        self.assertNotIn("probe", str(failure.exception))
        log.write_text("Compilation error")
        with self.assertRaisesRegex(RuntimeError, "modify: compiler failure"):
            check_build(log, "modify", 1)
        check_build(log, "clean", 0)

    def test_only_clean_central_throttle_can_start_fresh(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "stage.log"
            message = "Could not GET 'https://repo.maven.apache.org/maven2/a'. Received status code 429 from server"
            log.write_text(message)
            with self.assertRaises(CleanThrottle):
                check_build(log, "clean", 1)
            blocked = "> Task :compile FAILED\nCould not resolve all files for configuration\n" + message
            for host in ("repo.maven.apache.org", "repo1.maven.org"):
                log.write_text(blocked.replace("repo.maven.apache.org", host))
                with self.assertRaises(CleanThrottle):
                    check_build(log, "clean", 1)
            for stage, text in (("modify", message), ("clean", blocked + "\nCompilation failed"), ("clean", message.replace("repo.maven.apache.org", "other.invalid")),
                                ("clean", "> Task :compile FAILED\n" + message)):
                log.write_text(text)
                with self.assertRaises(RuntimeError) as failure:
                    check_build(log, stage, 1)
                self.assertNotIsInstance(failure.exception, CleanThrottle)

    def test_retry_uses_clean_clone_and_preserves_failed_log(self):
        root = Path(__file__).resolve().parents[2]
        sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()

        hosts = []
        def attempt(repo, out, args, *, alternate_central=False):
            hosts.append(alternate_central)
            if len(hosts) > 1:
                self.assertNotEqual(repo, root)
            if len(hosts) < 4:
                for name in ("sources", "billing-sources", "evidence.json", "clean.log", "clean-central-1.log"):
                    (out / name).write_text("first")
                raise CleanThrottle("throttled")
            self.assertTrue(alternate_central)
            self.assertEqual(subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip(), sha)
            self.assertFalse((repo / "examples/ksp-incremental/build").exists())
            self.assertFalse((out / "sources").exists())
            self.assertEqual((out / "throttled-1/clean.log").read_text(), "first")

        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, GITHUB_SHA=sha), \
             patch("ksp_incremental_gate.run_stages", side_effect=attempt) as run, \
             patch("ksp_incremental_gate.time.sleep") as pause, patch("builtins.print"):
            isolated_builds(root, Path(tmp), None)
            self.assertEqual(run.call_count, 4)
            self.assertEqual(hosts, [False, True, False, True])
            self.assertEqual(len(pause.call_args_list), 3)
            for call, base in zip(pause.call_args_list, [30, 60, 120]):
                self.assertTrue(base <= call.args[0] <= base + 15)

    def test_incremental_stages_do_not_invoke_retry(self):
        command = ["gradle"]
        for stage in ("no-op", "add", "modify", "delete"):
            self.assertIs(build_command(command, Path("source"), Path("out"), stage), command)

    @unittest.skipIf(os.name == "nt", "POSIX shell retry")
    def test_only_pre_task_central_throttling_retries_clean(self):
        root = Path(__file__).resolve().parents[2]
        with tempfile.TemporaryDirectory() as temporary:
            out = Path(temporary)
            sleep = out / "sleep"
            sleep.write_text("#!/bin/sh\nexit 0\n")
            sleep.chmod(0o700)
            env = dict(os.environ, PATH=str(out) + os.pathsep + os.environ["PATH"], NETON_CENTRAL_MAX_ATTEMPTS="2")
            retryable = "Could not resolve all dependencies\nCould not GET 'https://repo.maven.apache.org/maven2/probe.pom'. Received status code 429 from server"
            for suffix in ("", "\n> Task :examples:ksp-incremental:kspKotlinLinuxArm64", "\nwrong repository"):
                with self.subTest(suffix=suffix):
                    counter = out / "attempts"
                    counter.unlink(missing_ok=True)
                    message = retryable if not suffix.endswith("repository") else retryable.replace("repo.maven.apache.org", "other.example")
                    code = ("from pathlib import Path\nimport sys\n"
                            "counter = Path(sys.argv[1])\n"
                            "if not counter.exists():\n"
                            "    counter.touch()\n"
                            "    print(sys.argv[2])\n"
                            "    sys.exit(7)\n"
                            "print('second invocation')\n")
                    command = [sys.executable, "-c", code, str(counter), message + suffix]
                    result = subprocess.run(build_command(command, root, out, "clean"),
                                            capture_output=True, text=True, env=env, timeout=10)
                    self.assertEqual(result.returncode, 7 if suffix else 0, result.stdout + result.stderr)
                    self.assertEqual("second invocation" in result.stdout, not suffix)


if __name__ == "__main__":
    unittest.main()
