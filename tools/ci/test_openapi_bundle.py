import json
from pathlib import Path
import tempfile
import unittest
from zipfile import ZipFile

from openapi_bundle import create, digest, verify


class OpenApiBundleTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.bundle = Path(self.directory.name) / "contract.zip"
        self.document = b'{"openapi":"3.2.1","info":{"title":"Test","version":"1"},"paths":{}}'
        self.inventory = {
            "version": 2, "target": "macosArm64", "configuration": "macosArm64CompileKlibraries",
            "components": [{"component": "billing", "variant": "native", "bytes": {"sha256": "a" * 64}}],
            "libraries": [{"sha256": "b" * 64}], "executable": {"sha256": "c" * 64},
        }
        create(self.bundle, self.document, self.inventory_bytes())
        self.sha = digest(self.bundle.read_bytes())

    def inventory_bytes(self):
        return json.dumps(self.inventory).encode()

    def test_reproducible_bundle(self):
        create(self.bundle, self.document, self.inventory_bytes())
        self.assertEqual(digest(self.bundle.read_bytes()), self.sha)
        self.assertEqual(verify(self.bundle, self.inventory_bytes(), self.sha), self.document)

    def test_rejects_foreign_component_variant_and_changed_bytes(self):
        for field, value in (("component", "foreign"), ("variant", "other"),
                             ("bytes", {"sha256": "d" * 64})):
            with self.subTest(field=field):
                original = self.inventory["components"][0].copy()
                self.inventory["components"][0][field] = value
                with self.assertRaisesRegex(ValueError, "inventory mismatch"):
                    verify(self.bundle, self.inventory_bytes(), self.sha)
                self.inventory["components"][0] = original
        self.inventory["executable"]["sha256"] = "d" * 64
        with self.assertRaisesRegex(ValueError, "inventory mismatch"):
            verify(self.bundle, self.inventory_bytes(), self.sha)

    def test_rejects_swapped_openapi_even_if_outer_digest_is_fresh(self):
        with ZipFile(self.bundle) as original:
            binding = original.read("binding.json")
        with ZipFile(self.bundle, "w") as swapped:
            swapped.writestr("binding.json", binding)
            swapped.writestr("openapi.json", self.document.replace(b"Test", b"Other"))
        with self.assertRaisesRegex(ValueError, "bundle SHA-256 mismatch"):
            verify(self.bundle, self.inventory_bytes(), self.sha)
        with self.assertRaisesRegex(ValueError, "document or current resolved"):
            verify(self.bundle, self.inventory_bytes(), digest(self.bundle.read_bytes()))

    def test_interrupted_replace_preserves_previous_generation(self):
        from unittest.mock import patch
        with patch("openapi_bundle.os.replace", side_effect=OSError("interrupted")):
            with self.assertRaisesRegex(OSError, "interrupted"):
                create(self.bundle, self.document.replace(b"Test", b"Next"), self.inventory_bytes())
        self.assertEqual(list(self.bundle.parent.iterdir()), [self.bundle])
        self.assertEqual(verify(self.bundle, self.inventory_bytes(), self.sha), self.document)

    def test_missing_corrupt_and_incomplete_bundle(self):
        self.bundle.unlink()
        with self.assertRaises(FileNotFoundError):
            verify(self.bundle, self.inventory_bytes(), self.sha)
        self.bundle.write_bytes(b"truncated")
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            verify(self.bundle, self.inventory_bytes(), self.sha)
        with ZipFile(self.bundle, "w") as partial:
            partial.writestr("openapi.json", self.document)
        with self.assertRaisesRegex(ValueError, "member set"):
            verify(self.bundle, self.inventory_bytes(), digest(self.bundle.read_bytes()))

    def test_reject_reselected_target_configuration_and_transitive_library(self):
        for key, value in (("target", "mingwX64"), ("configuration", "other"),
                           ("libraries", [{"sha256": "9" * 64}])):
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "inventory mismatch"):
                verify(self.bundle, json.dumps({**self.inventory, key: value}).encode(), self.sha)

    def test_rejected_input_never_replaces_valid_bundle(self):
        from openapi_bundle import LIMIT
        base = json.loads(self.document)
        for bad in (self.document.replace(b"3.2.1", b"3.1.0"),
                    self.document.replace(b'"paths":{}', b'"paths":{},"paths":{}'),
                    self.document.replace(b"Test", b"<script>"),
                    b" " * LIMIT + self.document,
                    json.dumps({**base, "webhooks": {}}).encode(),
                    json.dumps({**base, "paths": {"/": {"get": {"callbacks": {}}}}}).encode()):
            with self.assertRaises(ValueError):
                create(self.bundle, bad, self.inventory_bytes())
        self.assertEqual(verify(self.bundle, self.inventory_bytes(), self.sha), self.document)

    def test_local_recursion_is_not_expanded_and_property_names_are_data(self):
        base = json.loads(self.document)
        node = {"type": "object", "properties": {"description": {"$ref": "#/components/schemas/Node"}}}
        base["components"] = {"schemas": {"Node": node}}
        create(self.bundle, json.dumps(base).encode(), self.inventory_bytes())
        for invalid in ({"$ref": "https://example.org/a"}, {"$ref": "#/components/schemas/Missing"},
                        {"$dynamicRef": "#x"}, {"$id": "urn:other"}, {"unknown": True}):
            node["properties"]["description"] = invalid
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                create(self.bundle, json.dumps(base).encode(), self.inventory_bytes())
