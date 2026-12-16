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

    def test_missing_or_replaced_job(self):
        del self.results["ksp-arm64-runtime"]
        with self.assertRaises(ValueError):
            verify(self.results)
        self.results["other"] = {"result": "success"}
        with self.assertRaises(ValueError):
            verify(self.results)

    def test_every_job_must_succeed(self):
        for status in ("failure", "cancelled", "skipped", None):
            with self.subTest(status=status), self.assertRaises(ValueError):
                verify({**self.results, "reference-release": {"result": status}})
