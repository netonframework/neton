import json
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path

from neton_doc import PUBLIC_FILES, assets, package_doc, signature, verify_package


class DocPackagingTest(unittest.TestCase):
    def test_publication_requires_all_files_and_a_successful_generation(self):
        def fixture(path, _):
            path.mkdir(parents=True)
            (path / "scalar.js").write_bytes(b"js")
            (path / "LICENSE").write_bytes(b"license")

        with tempfile.TemporaryDirectory() as work, patch("neton_doc.assets", side_effect=fixture):
            target = Path(work)
            source = target / "source"
            source.write_text('{"openapi":"3.2.1","info":{"title":"Test","version":"1"},"paths":{}}\n[]')
            report = package_doc(source, target, source)
            self.assertEqual(report, verify_package(target))
            inventory = target / "independent.json"
            inventory.write_text("[]")
            checked = package_doc(source, target, source, inventory=inventory)
            self.assertEqual(len(checked["inventorySha256"]), 64)
            self.assertEqual(checked, verify_package(target))
            for name in PUBLIC_FILES:
                path = target / "public" / name
                original = path.read_bytes()
                path.unlink()
                with self.assertRaisesRegex(ValueError, "incomplete"):
                    verify_package(target)
                path.write_bytes(original + b"x")
                with self.assertRaisesRegex(ValueError, "mismatch"):
                    verify_package(target)
                path.write_bytes(original)
            source.write_text(source.read_text().replace("Test", "Revised"))
            revised = package_doc(source, target, source)
            self.assertEqual(report["runtimeSha256"], revised["runtimeSha256"])
            self.assertNotEqual(report["openapiSha256"], revised["openapiSha256"])
            with patch.object(Path, "replace", side_effect=OSError("interrupted")), self.assertRaises(OSError):
                package_doc(source, target, source)
            self.assertFalse((target / "report.json").exists())
            with self.assertRaises(FileNotFoundError):
                verify_package(target)

    def test_independent_inventory_detects_omissions_and_exposure_drift(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            inventory, source = root / "routes", root / "source"
            hidden = dict(method="GET", path="/internal", excluded="private")
            public = dict(method="GET", path="/orders")
            document = dict(openapi="3.2.1", info=dict(title="Test", version="1"), paths={})
            source.write_text(json.dumps(document) + "\n" + json.dumps([hidden]))
            for routes, error in [([hidden, public], "missing=.*orders"), ([], "extra=.*internal"),
                                  ([dict(hidden, excluded="other")], "changed=.*internal"),
                                  ([hidden, hidden], "duplicate"), ([dict(hidden, excluded=" ")], "invalid")]:
                inventory.write_text(json.dumps(routes))
                (root / "report.json").write_text("stale")
                with self.assertRaisesRegex(ValueError, error):
                    package_doc(source, root, inventory=inventory)
                self.assertFalse((root / "report.json").exists())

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
