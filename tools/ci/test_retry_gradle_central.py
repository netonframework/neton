import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("retry-gradle-central.sh")
FAKE_GRADLE = r"""
sleep() { printf '%s\n' "$1" >> "$CASE_DIR/delays"; }
gradle() {
    printf '%s\n' attempt >> "$CASE_DIR/calls"
    if [[ "$MODE" == recovered ]] && (( $(wc -l < "$CASE_DIR/calls") == 2 )); then
        return 0
    fi
    if [[ "$MODE" == recovered_late ]] && (( $(wc -l < "$CASE_DIR/calls") == 5 )); then
        return 0
    fi
    if [[ "$MODE" == baseline* ]]; then
        echo '> Task :neton-http:verifyPublishedTransportBaseline'
        echo '> Task :neton-websocket:verifyPublishedTransportBaseline FAILED'
    fi
    if [[ "$MODE" == task_failure || "$MODE" == baseline_then_test ]]; then
        echo '> Task :neton-redis:linuxX64Test FAILED'
    fi
    case "$MODE" in
        files) echo 'Could not resolve all files for configuration' ;;
        coordinate) echo 'Could not resolve org.example:module:1.0.' ;;
        download) echo 'Could not download module.jar' ;;
        unrelated) echo 'unrelated build error' ;;
        *) echo 'Could not resolve all dependencies for configuration' ;;
    esac
    if [[ "$MODE" == foreign_throttle ]]; then
        echo "Could not GET 'https://example.invalid/maven2/example.pom'. Received status code 429 from server"
    elif [[ "$MODE" != other_failure ]]; then
        echo "Could not GET 'https://repo.maven.apache.org/maven2/example.pom'. Received status code 429 from server"
    fi
    return 7
}
source "$1" "$CASE_DIR/gradle" gradle
"""


class GradleCentralRetryTest(unittest.TestCase):
    def test_retry_only_before_mutating_tasks_and_preserve_exit_status(self):
        for mode, limit, status, calls, delays in (
            ("baseline", "2", 7, 2, ["30"]),
            ("baseline_then_test", "2", 7, 1, []),
            ("files", "2", 7, 2, ["30"]),
            ("coordinate", "2", 7, 2, ["30"]),
            ("download", "2", 7, 2, ["30"]),
            ("unrelated", "2", 7, 1, []),
            ("recovered", "", 0, 2, ["30"]),
            ("throttled", "", 7, 3, ["30", "60"]),
            ("recovered_late", "6", 0, 5, ["30", "60", "90", "120"]),
            ("throttled", "6", 7, 6, ["30", "60", "90", "120", "150"]),
            ("task_failure", "6", 7, 1, []),
            ("foreign_throttle", "6", 7, 1, []),
            ("other_failure", "6", 7, 1, []),
            ("throttled", "7", 2, 0, []),
        ):
            with self.subTest(mode=mode, limit=limit), tempfile.TemporaryDirectory() as path:
                env = dict(os.environ, MODE=mode, CASE_DIR=path, NETON_CENTRAL_MAX_ATTEMPTS=limit)
                result = subprocess.run(["bash", "-c", FAKE_GRADLE, "fixture", str(SCRIPT)],
                                        env=env, capture_output=True, text=True, timeout=5)
                self.assertEqual(result.returncode, status, result.stderr)
                case = Path(path)
                invocations = case / "calls"
                self.assertEqual(len(invocations.read_text().splitlines()) if invocations.exists() else 0, calls)
                self.assertEqual(len(list(case.glob("gradle-*.log"))), calls)
                slept = case / "delays"
                self.assertEqual(slept.read_text().splitlines() if slept.exists() else [], delays)

    def test_link_retry_never_replays_tests(self):
        for flag, task in (("--durable-link-only", ":neton-durable:linkDebugTestLinuxX64"),
                           ("--redis-link-only", ":neton-redis:linkDebugTestLinuxX64"),
                           ("--release-link-only", ":examples:durable-dc03:linkReleaseExecutableLinuxX64")):
            with self.subTest(flag=flag):
                self.check_link_only(flag, task)

    def check_link_only(self, flag, task):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            wrapper = root / "gradlew"
            wrapper.write_text("""#!/bin/sh
echo "$*" >> calls
test -f second && exit 0
touch second
echo '> Task :neton-core:compileKotlinLinuxX64 FAILED'
echo 'Could not resolve all files for configuration'
echo "Could not GET 'https://repo.maven.apache.org/maven2/example.pom'. Received status code 429 from server"
exit 7
""")
            wrapper.chmod(0o700)
            command = ["bash", "-c", 'sleep() { :; }; source "$1" link "${@:2}"',
                       "fixture", str(SCRIPT.resolve()), flag]
            env = dict(os.environ, NETON_CENTRAL_MAX_ATTEMPTS="2")
            subprocess.run(command, cwd=root, env=env, check=True, capture_output=True, timeout=5)
            denied = subprocess.run(command + [":neton-saga:linuxX64Test"], cwd=root, env=env, capture_output=True)
            self.assertEqual(denied.returncode, 2)
            calls = (root / "calls").read_text().splitlines()
            self.assertEqual(len(calls), 2)
            self.assertEqual(calls[0], calls[1])
            self.assertIn(task, calls[0])
            self.assertNotIn(":linuxX64Test", calls[0])
