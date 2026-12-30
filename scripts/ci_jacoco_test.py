"""Offline JaCoCo gate checks with synthetic source reports and zero-context Git diffs."""
from contextlib import chdir, redirect_stdout
import io
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from ci_jacoco import main


def report(lines=4, branches=7):
    rows = "".join(
        f'<line nr="{n}" mi="1" ci="{int(n <= lines)}" '
        f'mb="{10 - branches if n == 1 else 0}" cb="{branches if n == 1 else 0}"/>'
        for n in range(1, 6))
    return f"""<report name="test"><package name="ec/demo">
        <sourcefile name="Counter.java">{rows}</sourcefile>
        <sourcefile name="Empty.java"/>
        <sourcefile name="Other.java"><line nr="1" mi="2" ci="0" mb="0" cb="0"/></sourcefile>
        </package><counter type="LINE" covered="{lines}" missed="{6-lines}"/>
        <counter type="BRANCH" covered="{branches}" missed="{10-branches}"/></report>"""


def diff(name="Counter.java", hunk="@@ -0,0 +1,5 @@\n+a\n+b\n+c\n+d\n+e\n"):
    path = f"ec/demo/{name}"
    return f"diff --git {path} {path}\n--- {path}\n+++ {path}\n{hunk}"


class CoverageTests(unittest.TestCase):
    def setUp(self):
        self.enterContext(chdir(self.enterContext(tempfile.TemporaryDirectory())))
        root = Path("services/demo")
        self.source = root / "src/main/java/ec/demo"
        self.source.mkdir(parents=True)
        self.xml = root / "build/reports/jacoco/jacoco.xml"
        self.xml.parent.mkdir(parents=True)
        self.xml.write_text(report())
        self.summary = Path("summary.md")
        # Keep the process environment intact, including empty Git settings on Windows.
        env = dict(os.environ, GITHUB_EVENT_NAME="pull_request",
                   JACOCO_BASE_SHA="a" * 40, GITHUB_STEP_SUMMARY=str(self.summary))
        self.enterContext(patch.object(os, "environ", env))
        self.enterContext(redirect_stdout(io.StringIO()))
        self.git = self.enterContext(patch("ci_jacoco.subprocess.run"))
        self.git.return_value.stdout = diff()

    def check(self, expected, *fragments):
        self.summary.write_text("Earlier step\n")
        self.assertEqual(main(["demo"]), expected)
        text = self.summary.read_text(encoding="utf-8")
        self.assertTrue(text.startswith("Earlier step\n### JaCoCo"))
        for fragment in fragments:
            self.assertIn(fragment, text)

    def test_exact_thresholds_and_unrelated_missed_lines(self):
        self.check(0, "Total | 4/6 (66.67%)", "Changed executable code | 4/5 (80.00%) | 7/10 (70.00%)")
        args = self.git.call_args.args[0]
        self.assertIn("-U0", args)
        self.assertEqual(args[-4:], ["a" * 40, "HEAD", "--", ":(glob)services/demo/src/main/java/**/*.java"])
        self.assertTrue(self.git.call_args.kwargs["check"])

    def test_above_thresholds(self):
        self.xml.write_text(report(5, 9))
        self.check(0, "5/5 (100.00%)", "9/10 (90.00%)")

    def test_zero_branches_are_not_a_percentage(self):
        self.xml.write_text(report().replace('mb="3" cb="7"', 'mb="0" cb="0"')
                            .replace('type="BRANCH" covered="7" missed="3"', 'type="BRANCH" covered="0" missed="0"'))
        self.check(0, "Changed executable code | 4/5 (80.00%) | N/A", "Total | 4/6 (66.67%) | N/A")

    def test_multiple_changed_files_are_combined_for_the_service(self):
        self.git.return_value.stdout += diff("Other.java", "@@ -1 +1 @@\n-old\n+new\n")
        self.check(1, "Changed executable code | 4/6 (66.67%)")

    def test_either_threshold_fails(self):
        for lines, branches in ((3, 10), (5, 6)):
            with self.subTest(lines=lines, branches=branches):
                self.xml.write_text(report(lines, branches))
                self.check(1, "**Failed**", "Changed executable code")

    def test_push_only_reports_totals(self):
        os.environ["GITHUB_EVENT_NAME"] = "push"
        self.xml.write_text(report(1, 0))
        self.check(0, "1/6 (16.67%)", "Totals only")
        self.git.assert_not_called()

    def test_no_base_outside_pr_only_reports_totals(self):
        del os.environ["GITHUB_EVENT_NAME"]
        del os.environ["JACOCO_BASE_SHA"]
        self.check(0, "Totals only")
        self.git.assert_not_called()

    def test_deleted_lines_and_non_executable_edits_have_no_denominator(self):
        for change in ("", diff(hunk="@@ -3,2 +2,0 @@\n-old\n-removed\n"),
                       diff(hunk="@@ -7 +7 @@\n-old\n+// comment\n"),
                       "diff --git Old.java New.java\nsimilarity index 100%\nrename from Old.java\nrename to New.java\n"):
            with self.subTest(change=change):
                self.git.return_value.stdout = change
                self.check(0, "Changed executable code | N/A | N/A")

    def test_renamed_path_uses_new_filename_and_multiple_hunks(self):
        self.git.return_value.stdout = (
            "diff --git old/Counter.java ec/demo/Counter.java\nsimilarity index 80%\n"
            "rename from old/Counter.java\nrename to ec/demo/Counter.java\n"
            "--- old/Counter.java\n+++ ec/demo/Counter.java\n"
            "@@ -2 +2 @@ function\n-before\n+after\n@@ -5 +5 @@\n-before\n+after\n")
        self.check(1, "Changed executable code | 1/2 (50.00%) | N/A")

    def test_missing_or_empty_source_file_fails_except_declarations(self):
        for name, content, expected in (
                ("Port.java", "package ec.demo; public interface Port { void run(); }", 0),
                ("Empty.java", "interface Empty {}", 0),
                ("package-info.java", "/** docs */ package ec.demo;", 0),
                ("Port.java", "interface Port { default int result() { return 1; } }", 1),
                ("Port.java", "interface Port { int VALUE = compute(); }", 1),
                ("Empty.java", "class Empty { int result() { return 1; } }", 1),
                ("New.java", "class New {}", 1)):
            with self.subTest(content=content):
                (self.source / name).write_text(content)
                self.git.return_value.stdout = diff(name)
                self.check(expected)

    def test_missing_invalid_and_empty_reports_fail(self):
        self.xml.unlink()
        self.check(1, "**Failed**")
        for xml in ("<report", "<report/>", report().replace('type="LINE" covered="4"', 'type="LINE" covered="3"')):
            with self.subTest(xml=xml):
                self.xml.write_text(xml)
                self.check(1, "**Failed**")
        self.git.assert_not_called()

    def test_missing_or_invalid_base_fails_before_git(self):
        for base in ("", "--help", "short"):
            with self.subTest(base=base):
                os.environ["JACOCO_BASE_SHA"] = base
                self.check(1, "**Failed**")
        self.git.assert_not_called()

    def test_invalid_git_comparison_fails(self):
        for content in ("error", "diff --git A.java A.java\nBinary files differ\n", diff(hunk="@@ invalid\n"),
                        diff(hunk="@@ -0,0 +1,3 @@\n+truncated\n")):
            with self.subTest(content=content):
                self.git.return_value.stdout = content
                self.check(1, "**Failed**")
        self.git.side_effect = subprocess.CalledProcessError(128, "git")
        self.check(1, "**Failed**")


if __name__ == "__main__":
    unittest.main()
