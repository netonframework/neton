"""Check the native multipart runner without starting external services."""
from contextlib import nullcontext
import subprocess
import unittest
from unittest.mock import Mock, patch

import durable_payload_multipart as gate


class MultipartRunnerTest(unittest.TestCase):
    def invoke(self, stdout):
        store = Mock(credentials=("fixture", "fixture"), port=1234)
        with patch("builtins.print"), patch.object(gate, "database", return_value=nullcontext(("test", Mock()))), \
             patch.object(gate, "Minio", return_value=store), \
             patch.object(gate.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, stdout)) as execute, \
             patch.object(gate, "crash_recovery") as recover:
            gate.run("linuxX64Test", ["--prebuilt"])
            execute.assert_called_once()
            args = execute.call_args.args[0]
            self.assertTrue(args[0].replace("\\", "/").endswith("linuxX64/debugTest/test.kexe"))
            self.assertEqual(args[1], "--ktest_gradle_filter=neton.durable.PayloadMultipartMinioTest.realMultipartDrainClosureAndOwnerBinding")
            self.assertTrue(execute.call_args.kwargs["check"])
            recover.assert_called_once()

    def test_skipped_fixture_cannot_pass_on_exit_zero(self):
        with self.assertRaisesRegex(RuntimeError, "did not execute"):
            self.invoke("[ PASSED ] 1 test")

    def test_marker_allows_crash_phase(self):
        self.invoke("NETON_PAYLOAD_MULTIPART_MINIO_EXECUTED\n")
