import unittest
from discovery_tck import require_group, require_members


class NegativeControls(unittest.TestCase):
    def test_mixed_group(self):
        with self.assertRaisesRegex(AssertionError, "mixed"):
            require_group(["C", "c", "b", "cold0"], "C", "c", "cold0")

    def test_retired_address(self):
        with self.assertRaisesRegex(AssertionError, "membership"):
            require_members(["new", "retired"], ["new"])
