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
