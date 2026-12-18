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
            doc = {"openapi": "3.2.1", "info": {"title": "Test", "version": "1"}, "paths": {"/": {"get": {"operationId": "read", "responses": {"200": {"description": "OK"}}}}}}
            source.write_text(json.dumps(doc) + "\n[]")
            with self.assertRaisesRegex(ValueError, "coverage"):
                package_doc(source, Path(work))

    def test_windows_pack_uses_resolved_npm_and_checks_archive(self):
        with tempfile.TemporaryDirectory() as work:
            source = Path(work) / "source"
            source.write_text('{"openapi":"3.2.1","info":{"title":"Test","version":"1"},"paths":{}}\n[]')
            npm = r"C:\Program Files\nodejs\npm.cmd"

            def pack(command, cwd, text):
                self.assertEqual(command[:2], [npm, "pack"])
                (Path(cwd) / "bad.tgz").write_bytes(b"unverified")
                return "bad.tgz\r\n"

            with patch("neton_doc.shutil.which", return_value=npm), patch(
                "neton_doc.subprocess.check_output", side_effect=pack
            ), self.assertRaisesRegex(ValueError, "digest"):
                package_doc(source, Path(work))

    def test_directional_diff_ignores_prose_but_keeps_parameter_and_response_changes(self):
        from copy import deepcopy
        from neton_doc import changed_surfaces
        op = {"operationId": "read", "parameters": [{"name": "ref_id", "required": False}],
              "responses": {"200": {"description": "ok"}}}
        old = {"paths": {"/read": {"get": op}}}
        new = deepcopy(old)
        get = new["paths"]["/read"]["get"]
        get["responses"]["200"]["description"] = "changed"
        self.assertEqual(changed_surfaces(old, new), [])
        get["parameters"][0]["required"] = True
        get["responses"]["400"] = {"description": "invalid"}
        self.assertEqual(changed_surfaces(old, new), [
            {"path": "/read", "method": "GET", "surface": "request"},
            {"path": "/read", "method": "GET", "surface": "response"},
        ])

    def test_invalid_reference_rejected_before_packaging(self):
        with tempfile.TemporaryDirectory() as work:
            source = Path(work) / "source"
            doc = {"openapi": "3.2.1", "info": {"title": "Test", "version": "1"}, "paths": {},
                   "components": {"schemas": {"A": {"$ref": "https://example.org/schema"}}}}
            source.write_text(json.dumps(doc) + "\n[]")
            with self.assertRaisesRegex(ValueError, "external"):
                package_doc(source, Path(work))
            self.assertFalse((Path(work) / "public").exists())
