import unittest

from source_compat_gate import consumer_task, matches


class ConsumerTckTest(unittest.TestCase):
    task = consumer_task("macosArm64")
    error = "e: file:///work/cases/internal/Consumer.kt:2:53 This is an internal Neton API"

    def test_requires_executed_task(self):
        marker = "> Task " + self.task
        self.assertTrue(matches(self.task, "stable", 0, marker))
        for suffix in (" UP-TO-DATE", " SKIPPED", " FROM-CACHE", " NO-SOURCE"):
            self.assertFalse(matches(self.task, "stable", 0, marker + suffix))

    def test_rejects_other_stage_or_unrelated_error(self):
        log = f"> Task {self.task} FAILED\n{self.error}"
        self.assertTrue(matches(self.task, "internal", 1, log))
        self.assertFalse(matches(self.task, "internal", 0, log))
        for wrong in (log.replace(self.task, ":neton-core:compileKotlinMacosArm64"),
                      log.replace("internal/Consumer", "stable/Consumer"),
                      log.replace("e: ", "w: "), log + "\ne: unrelated failure"):
            self.assertFalse(matches(self.task, "internal", 1, wrong))


class HttpTckTest(unittest.TestCase):
    def test_negative_control_cannot_be_missing_or_skipped(self):
        from http_tck import verified
        suite = "neton.http.conformance.BufferedEngineIsRejectedTest"
        xml = (f'<testsuite name="linuxX64Test.{suite}" tests="1" errors="0" skipped="0" failures="0">'
               '<testcase name="bufferingEngineFailsTheStreamingCheck[linuxX64]"/></testsuite>')
        self.assertTrue(verified(xml, "linuxX64", suite))
        for wrong in (xml.replace("linuxX64", "macosArm64"), xml.replace("buffering", "other"),
                      xml.replace("/>", "><skipped/></testcase>"), xml.replace('tests="1"', 'tests="2"')):
            self.assertFalse(verified(wrong, "linuxX64", suite))

    def test_lifecycle_requires_each_case_once(self):
        from http_tck import CASES, verified
        suite = "neton.http.engine.default.LifecycleSafetyTest"
        names = CASES[suite]
        def valid(methods):
            xml = (f'<testsuite name="linuxX64Test.{suite}" tests="{len(methods)}" errors="0" skipped="0" failures="0">'
                   + ''.join(f'<testcase name="{m}[linuxX64]"/>' for m in methods) + '</testsuite>')
            return verified(xml, "linuxX64", suite)
        self.assertTrue(valid(names))
        for name in names:
            self.assertFalse(valid(tuple(m for m in names if m != name)))
            self.assertFalse(valid((*names, name)))
