"""Offline checks for the QA coverage preparation. No scanner or package manager is started."""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import sonar_qa_coverage as coverage


class CoverageTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(patch.object(coverage, "ROOT", self.root))
        self.enterContext(patch.object(coverage, "OUTPUT", self.root / ".local/sonar"))

    def file(self, name, data):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data.encode() if isinstance(data, str) else data)
        return path

    def test_every_service_gets_its_own_jacoco_session(self):
        projects = [self.file(f"services/{name}/build.gradle", "").parent for name in ("analysis", "studies")]
        work = self.root / "work"
        with patch.object(coverage.jacoco_runner, "prepare") as prepare, patch.object(coverage, "gradle") as build, \
                patch.object(coverage.jacoco_runner, "report") as report, patch.object(coverage, "validate_java") as check:
            coverage.java(work)
            for project in projects:
                init = work / (project.name + ".gradle")
                prepare.assert_any_call(project, work / project.name, init)
                build.assert_any_call(project.name, "--init-script", str(init), "test")
                report.assert_any_call(project, work / project.name, init)
                check.assert_any_call(project)

    def test_java_requires_bytecode_and_all_handwritten_sources(self):
        self.file("src/main/java/p/Demo.java", "package p; class Demo {}")
        self.file("src/main/java/p/Port.java", "package p; interface Port { void run(); }")
        self.file("build/reports/jacoco/jacoco.xml", '<report><package name="p"><sourcefile name="Demo.java">'
                  '<line nr="1" mi="0" ci="1" mb="0" cb="0"/></sourcefile></package></report>')
        self.file("build/classes/java/test/p/DemoTest.class", b"\xca\xfe\xba\xbe")
        with self.assertRaises(FileNotFoundError):
            coverage.validate_java(self.root)
        self.file("build/classes/java/main/p/Demo.class", b"\xca\xfe\xba\xbe")
        coverage.validate_java(self.root)
        self.file("src/main/java/p/Another.java", "package p; class Another {}")
        with self.assertRaisesRegex(ValueError, "Missing JaCoCo source"):
            coverage.validate_java(self.root)

    def test_web_paths_are_repository_relative_and_include_uncovered_modules(self):
        web = self.root / "web"
        self.file("web/src/main.jsx", "export default 1")
        model = self.file("web/src/model.js", "export default 2")
        self.file("web/src/model.test.js", "")
        self.file("web/src/testSetup.js", "")
        report = self.file("web/lcov.info", "SF:src/main.jsx\nLH:1\nend_of_record\n")
        target = self.root / "out/lcov.info"
        with self.assertRaisesRegex(ValueError, "Missing web coverage"):
            coverage.normalize_lcov(web, report, target)
        with report.open("a", encoding="utf-8") as stream:
            stream.write(f"SF:{model}\nLH:0\nend_of_record\n")
        coverage.normalize_lcov(web, report, target)
        self.assertEqual(target.read_text(), "SF:clients/web/src/main.jsx\nLH:1\nend_of_record\n"
                         "SF:clients/web/src/model.js\nLH:0\nend_of_record\n")

    def test_baseline_always_runs_acceptance_and_release_checks_without_empty_discovery(self):
        self.assertEqual(list(coverage.python_suites({"scripts/ci_scope_test.py"})), [
            ("scripts", "ci_*_test.py"),
            ("infra/terraform/qa", "test_qa*acceptance.py"),
            ("infra/terraform/qa", "test_qa_release_*.py"),
        ])

    def test_each_installed_probe_gets_a_nonempty_discovery_command(self):
        files = {"scripts/test_seven_qa.py", "scripts/test_seven_qa_offline.py",
                 "scripts/test_extra_qa_offline.py"}
        suites = list(coverage.python_suites(files))
        self.assertIn(("scripts", "test_seven_qa_offline.py"), suites)
        self.assertIn(("scripts", "test_extra_qa_offline.py"), suites)
        with self.assertRaisesRegex(ValueError, "test_seven_qa_offline"):
            list(coverage.python_suites(files - {"scripts/test_seven_qa_offline.py"}))

    def test_python_requires_all_tracked_files_and_a_portable_source_root(self):
        document = ('<coverage lines-covered="1"><sources><source>/previous</source></sources>'
                    '<class filename="scripts/unit.py"/></coverage>')
        self.file("coverage.xml", document)
        with patch.object(coverage, "tracked", return_value={"scripts/unit.py", "infra/runtime.py"}) as files, \
                patch.object(coverage.subprocess, "run"):
            with self.assertRaisesRegex(ValueError, "tracked paths missing"):
                coverage.python(self.root)
            files.return_value = {"scripts/unit.py"}
            coverage.python(self.root)
        result = (coverage.OUTPUT / "python/coverage.xml").read_text()
        self.assertIn("<source>.</source>", result)
        self.assertNotIn("/previous", result)


if __name__ == "__main__":
    unittest.main()
