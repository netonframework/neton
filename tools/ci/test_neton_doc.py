import json
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path

from neton_doc import assets, package_doc, signature


class DocPackagingTest(unittest.TestCase):
    def test_description_changes_only_document(self):
        schema = {"properties": {"description": {"type": "string", "example": "A"}}}
        doc = {"paths": {"/": {"get": {"description": "first", "responses": {"200": schema}}}}}
        before = signature(doc)
        doc["paths"]["/"]["get"]["description"] = "second"
        schema["properties"]["description"]["example"] = "B"
        self.assertEqual(before, signature(doc))
        schema["properties"]["description"]["type"] = "boolean"
        self.assertNotEqual(before, signature(doc))

    def test_verify_asset_before_extracting(self):
        with tempfile.TemporaryDirectory() as work:
            archive = Path(work) / "bad"
            archive.write_bytes(b"unverified")
            with self.assertRaisesRegex(ValueError, "digest"):
                assets(Path(work) / "public", archive)
            self.assertFalse((Path(work) / "public").exists())

    def test_incomplete_coverage_rejected_before_fetch(self):
        with tempfile.TemporaryDirectory() as work:
            source = Path(work) / "source"
            doc = {"openapi": "3.2.1", "paths": {"/": {"get": {}}}}
            source.write_text(json.dumps(doc) + "\n[]")
            with self.assertRaisesRegex(ValueError, "coverage"):
                package_doc(source, Path(work))

    def test_windows_pack_uses_resolved_npm_and_checks_archive(self):
        with tempfile.TemporaryDirectory() as work:
            source = Path(work) / "source"
            source.write_text('{"openapi":"3.2.1","paths":{}}\n[]')
            npm = r"C:\Program Files\nodejs\npm.cmd"

            def pack(command, cwd, text):
                self.assertEqual(command[:2], [npm, "pack"])
                (Path(cwd) / "bad.tgz").write_bytes(b"unverified")
                return "bad.tgz\r\n"

            with patch("neton_doc.shutil.which", return_value=npm), patch(
                "neton_doc.subprocess.check_output", side_effect=pack
            ), self.assertRaisesRegex(ValueError, "digest"):
                package_doc(source, Path(work))
