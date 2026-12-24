import unittest
from discovery_tck import require_group, require_members, require_redacted


class NegativeControls(unittest.TestCase):
    def test_redaction_failure_does_not_echo_values(self):
        with self.assertRaises(AssertionError) as failure:
            require_redacted(["first", "value=private-marker"], ["private-marker"])
        self.assertNotIn("private-marker", str(failure.exception))

    def test_mixed_group(self):
        with self.assertRaisesRegex(AssertionError, "mixed"):
            require_group(["C", "c", "b", "cold0"], "C", "c", "cold0")

    def test_retired_address(self):
        with self.assertRaisesRegex(AssertionError, "membership"):
            require_members(["new", "retired"], ["new"])
