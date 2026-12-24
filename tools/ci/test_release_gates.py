import re
import unittest
from pathlib import Path

from verify_release_gates import REQUIRED, verify


class ReleaseGatesTest(unittest.TestCase):
    def setUp(self):
        self.results = {job: {"result": "success"} for job in REQUIRED}

    def test_backend_workflow_and_policy_agree(self):
        workflow = Path(__file__).resolve().parents[2] / ".github/workflows/backend-ci.yml"
        gate = workflow.read_text().split("\n  release-gates:\n", 1)[1]
        needs = re.match(r"(?s).*?\n    needs: \[([^\]]+)\]", gate)
        self.assertCountEqual([job.strip() for job in needs[1].split(",")], REQUIRED)
        verify(self.results)

    def test_durable_coverage(self):
        # The aggregate result stays green if someone removes a suite from the matrix.
        workflow = Path(__file__).resolve().parents[2] / ".github/workflows/backend-ci.yml"
        shards = workflow.read_text().split("\n  durable-contract-shards:\n", 1)[1]
        suites = re.search(r"(?m)^        suite: \[([^\]]+)\]", shards)
        self.assertIsNotNone(suites)
        self.assertCountEqual([item.strip() for item in suites[1].split(",")],
                              ["delivery", "result", "saga", "objects", "uploads"])
        for job in ("durable-http-contracts", "durable-contract-shards", "durable-release-cost"):
            self.assertIn(job, REQUIRED)

    def test_missing_or_replaced_job(self):
        del self.results["ksp-arm64-runtime"]
        with self.assertRaises(ValueError):
            verify(self.results)
        self.results["other"] = {"result": "success"}
        with self.assertRaises(ValueError):
            verify(self.results)

    def test_every_job_must_succeed(self):
        for status in ("failure", "cancelled", "skipped", None):
            for job in REQUIRED:
                with self.subTest(job=job, status=status), self.assertRaises(ValueError):
                    verify({**self.results, job: {"result": status}})

    def test_macos_transport_still_gates_release(self):
        workflow = Path(__file__).resolve().parents[2] / ".github/workflows/backend-ci.yml"
        mac = workflow.read_text().split("\n  api-abi:\n", 1)[1].split("\n  ksp-incremental:", 1)[0]
        self.assertIn("api-abi", REQUIRED)
        for marker in ("runs-on: macos-26", "-Pbaseline.target=macosArm64", "verifyReleaseDependencyBaseline",
                       ":neton-doc:macosArm64Test", ":neton-http:macosArm64Test", ":neton-websocket:macosArm64Test",
                       "verify-integration-report.py neton-websocket/build/test-results/macosArm64Test websocket",
                       "name: transport-stability-macosArm64-", "checkKotlinAbi"):
            self.assertIn(marker, mac)
        self.assertNotIn("continue-on-error", mac)
