"""Exercise the checkout loop with a local Git remote and deterministic network faults."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


@unittest.skipIf(os.name == "nt", "POSIX shell fixtures")
class ProtocolCheckoutTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        tools = self.root / "tools/ci"
        tools.mkdir(parents=True)
        self.script = tools / "checkout-protocols.sh"
        shutil.copyfile(Path(__file__).with_name(self.script.name), self.script)
        self.repo = self.root / "source"
        subprocess.run(["git", "init", "-q", self.repo], check=True)
        self.commit()
        self.lock = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=self.repo, text=True).strip()
        (tools / "protocol-sources.lock").write_text(f"example {self.lock}\n")
        self.commit()
        self.bin = self.root / "bin"
        self.bin.mkdir()
        shim = self.bin / "git"
        shim.write_text("""#!/bin/sh
if [ "$3" = fetch ]; then
    echo "$6" >> "$ATTEMPTS"
    if [ "$(wc -l < "$ATTEMPTS")" -le "$FAILURES" ]; then exit 128; fi
    exec "$REAL_GIT" -C "$2" fetch --depth=1 "$FIXTURE" "$6"
fi
exec "$REAL_GIT" "$@"
""")
        shim.chmod(0o755)
        sleep = self.bin / "sleep"
        sleep.write_text("#!/bin/sh\nexit 0\n")
        sleep.chmod(0o755)

    def commit(self):
        subprocess.run(["git", "-c", "user.name=fixture", "-c", "user.email=test@example.invalid",
                        "commit", "-q", "--allow-empty", "-m", "fixture"], cwd=self.repo, check=True)

    def checkout(self, failures):
        env = dict(os.environ, PATH=f"{self.bin}:{os.environ['PATH']}", REAL_GIT=shutil.which("git"),
                   FIXTURE=self.repo.as_uri(), NETON_PROTOCOL_SOURCES_DIR=str(self.root),
                   ATTEMPTS=str(self.root / "attempts"), FAILURES=str(failures))
        return subprocess.run(["bash", self.script], env=env, capture_output=True, text=True, timeout=15)

    def test_recovers_without_following_head_or_overwriting_changes(self):
        result = self.checkout(2)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(self.lock, result.stdout)
        local = self.root / "example/local"
        local.write_text("keep")
        self.assertIn("dirty", self.checkout(0).stderr)
        self.assertEqual(local.read_text(), "keep")
        local.unlink()
        (self.script.parent / "protocol-sources.lock").write_text("example " + "0" * 40 + "\n")
        self.assertIn("expected", self.checkout(0).stderr)
        self.assertEqual((self.root / "attempts").read_text().splitlines(), [self.lock] * 3)

    def test_exhaustion_preserves_git_failure(self):
        self.assertEqual(self.checkout(3).returncode, 128)
        self.assertEqual((self.root / "attempts").read_text().splitlines(), [self.lock] * 3)
