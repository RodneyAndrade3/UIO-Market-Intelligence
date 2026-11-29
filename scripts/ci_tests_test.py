"""Regression checks for missing, skipped, failing and successful JUnit evidence."""

from pathlib import Path
import tempfile
import unittest

from ci_tests import summarize


class TestEvidence(unittest.TestCase):
    def report(self, xml, has_suite=True):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "TEST-example.xml"
            path.write_text(xml, encoding="utf-8")
            return summarize([path], has_suite)

    def test_absent_suite_is_unavailable(self):
        self.assertEqual(summarize([], False)["status"], "unavailable")

    def test_existing_suite_without_reports_fails(self):
        self.assertEqual(summarize([], True)["status"], "failed")

    def test_zero_tests_fail(self):
        self.assertEqual(self.report('<testsuite tests="0"/>')["status"], "failed")

    def test_skipped_only_suite_fails(self):
        self.assertEqual(self.report('<testsuite><testcase><skipped/></testcase></testsuite>')["status"], "failed")

    def test_assertion_failure_and_error_fail(self):
        for node in ("failure", "error"):
            with self.subTest(node=node):
                self.assertEqual(self.report(f'<testsuite><testcase><{node}/></testcase></testsuite>')["failed"], 1)

    def test_executed_suite_passes(self):
        result = self.report('<testsuites><testsuite><testcase name="real"/></testsuite></testsuites>')
        self.assertEqual(result["status"], "passed")
        self.assertEqual(result["executed"], 1)


if __name__ == "__main__":
    unittest.main()
