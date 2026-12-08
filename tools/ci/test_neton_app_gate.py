import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from neton_app_gate import run_candidate_build


PLUGIN_429 = (
    "Failed to get resource: GET. [HTTP HTTP/1.1 429 Too Many Requests: "
    "https://repo.maven.apache.org/maven2/plugin/2.3.14/plugin-2.3.14.pom)]\n"
    "- Plugin Repositories (could not resolve plugin artifact 'plugin:2.3.14')\n"
)
DEPENDENCY_429 = (
    "Could not resolve all files for configuration ':compileClasspath'.\n"
    "Could not GET 'https://repo.maven.apache.org/maven2/lib/lib.pom'. Received status code 429 from server\n"
)


class CandidateBuildRetryTest(unittest.TestCase):
    def run_case(self, failed_output, fail_count):
        with tempfile.TemporaryDirectory() as tmp:
            scratch = Path(tmp)
            log = scratch / "build-1.log"
            counter = scratch / "calls"
            code = """
from pathlib import Path
import sys
count = Path(sys.argv[1])
n = (int(count.read_text()) if count.exists() else 0) + 1
count.write_text(str(n))
if n <= int(sys.argv[2]):
    print(sys.argv[3])
    raise SystemExit(19)
print('BUILD SUCCESSFUL')
"""
            command = [sys.executable, "-c", code, str(counter), str(fail_count), failed_output]
            with patch("neton_app_gate.retry_sleep") as sleep:
                try:
                    run_candidate_build(command, log, cwd=scratch, timeout=5)
                    status = 0
                except subprocess.CalledProcessError as exc:
                    status = exc.returncode
                return status, int(counter.read_text()), sorted(p.name for p in scratch.glob("*.log")), sleep.call_count

    def test_retries_real_plugin_and_dependency_formats(self):
        for output in (PLUGIN_429, DEPENDENCY_429):
            with self.subTest(output=output):
                self.assertEqual(self.run_case(output, 1), (0, 2, ["build-1-throttled-1.log", "build-1.log"], 1))

    def test_retry_budget_stops_on_third_failure(self):
        self.assertEqual(self.run_case(PLUGIN_429, 4),
                         (19, 3, ["build-1-throttled-1.log", "build-1-throttled-2.log", "build-1.log"], 2))

    def test_never_retries_tasks_wrong_repository_or_other_status(self):
        for output in ("> Task :test FAILED\n" + PLUGIN_429,
                       "Tasks to be executed: [task ':test']\n" + PLUGIN_429,
                       PLUGIN_429.replace("repo.maven.apache.org", "plugins.gradle.org"),
                       DEPENDENCY_429.replace("429", "404"), "normal compilation failure"):
            with self.subTest(output=output):
                self.assertEqual(self.run_case(output, 1), (19, 1, ["build-1.log"], 0))
