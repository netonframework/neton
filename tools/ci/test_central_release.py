import argparse
import datetime
import json
import os
import runpy
from unittest.mock import patch
import contextlib
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest
import zipfile


SPEC = importlib.util.spec_from_file_location(
    "central_release", Path(__file__).resolve().parents[2] / "scripts/central-release.py")
central = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(central)


class CentralBundleTest(unittest.TestCase):
    def test_signed_android_payload_is_included(self):
        with tempfile.TemporaryDirectory() as directory:
            repository = Path(directory) / "repository"
            payload = repository / "com/netonstream/pulsekit-android/0.3.1/pulsekit-android-0.3.1.aar"
            payload.parent.mkdir(parents=True)
            payload.write_bytes(b"fixture")
            Path(str(payload) + ".asc").write_bytes(b"fixture-signature")
            args = argparse.Namespace(repo=repository, version="0.3.1", modules="pulsekit", name="test")
            with contextlib.redirect_stdout(io.StringIO()):
                bundle = central.bundle(args)
            with zipfile.ZipFile(bundle) as archive:
                name = payload.relative_to(repository).as_posix()
                self.assertEqual(archive.read(name), b"fixture")
                self.assertEqual(len(archive.namelist()), 6)
                self.assertIn(name + ".asc", archive.namelist())
                self.assertIn(name + ".sha256", archive.namelist())

    def test_quota(self):
        check = runpy.run_path(str(Path(central.__file__).with_name("central_quota.py")))["check"]
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {}, clear=True):
            root = Path(directory)
            paths = []
            for module in ("one", "two"):
                payload = root / "repo/com/netonstream" / module / "1" / "a.jar"
                payload.parent.mkdir(parents=True)
                payload.write_bytes(b"a" * 8192)
                Path(str(payload) + ".asc").write_bytes(b"signature")
                paths.append(central.bundle(argparse.Namespace(
                    repo=root / "repo", modules=module, name=module, version="1")))
            check(paths, required=False)
            with self.assertRaises(SystemExit):
                check(paths)
            q = dict(month=datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m"),
                     group="com.netonstream", used=dict(files=1, releases=1, bytes=0),
                     limit=dict(files=13, releases=3, bytes=20000))
            for change in [dict(month="2000-01"), dict(group="other"),
                           *[dict(limit={**q["limit"], k: v}) for k, v in
                             (("files", 12), ("releases", 2), ("bytes", 16000), ("files", True))]]:
                os.environ["CENTRAL_QUOTA_JSON"] = json.dumps({**q, **change})
                with self.assertRaises(SystemExit):
                    check(paths)
            os.environ["CENTRAL_QUOTA_JSON"] = json.dumps(q)
            check(paths)
            with self.assertRaises(SystemExit):
                check(paths * 2)
            with zipfile.ZipFile(paths[0], "a") as archive:
                archive.writestr("a.jar.asc.md5", "bad")
            with self.assertRaises(SystemExit):
                check(paths)

    def test_unsigned_android_payload_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            repository = Path(directory) / "repository"
            payload = repository / "com/netonstream/pulsekit-android/0.3.1/pulsekit-android-0.3.1.aar"
            payload.parent.mkdir(parents=True)
            payload.write_bytes(b"fixture")
            args = argparse.Namespace(repo=repository, version="0.3.1", modules="pulsekit", name="test")
            with self.assertRaisesRegex(SystemExit, "Unsigned artifact"):
                central.bundle(args)


if __name__ == "__main__":
    unittest.main()
