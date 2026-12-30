"""Exercise JaCoCo setup, isolation and report failure modes without Java or network access."""

import hashlib
import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import jacoco_runner as runner


class RunnerTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.project = self.root / "services/example"
        self.project.mkdir(parents=True)
        (self.project / "build.gradle").touch()
        self.work = self.root / "uio-jacoco-example"
        self.init = self.root / "gradle/init.d/uio-jacoco-example.gradle"
        # Keep the process environment intact, including empty Git settings on Windows.
        env = dict(os.environ, RUNNER_TEMP=str(self.root),
                   GRADLE_USER_HOME=str(self.root / "gradle"))
        self.enterContext(patch.object(os, "environ", env))
        self.enterContext(patch.object(runner, "ROOT", self.root))
        self.enterContext(patch.object(runner, "TOOLS", {
            name: (classifier, hashlib.sha256(name.encode()).hexdigest())
            for name, (classifier, _) in runner.TOOLS.items()
        }))
        self.fetch = self.enterContext(patch.object(runner, "urlopen",
            side_effect=[io.BytesIO(b"agent"), io.BytesIO(b"cli")]))
        self.java = self.enterContext(patch.object(runner.subprocess, "run"))

    def command(self, action):
        with patch("sys.argv", ["jacoco_runner.py", action, "example"]):
            runner.main()

    def inputs(self):
        self.command("prepare")
        for name in ("test-1", "postgresTest-2"):
            (self.work / (name + ".exec")).write_bytes(b"session")
        self.compiled = self.project / "build/classes/java/main"
        for name in ("db/migration/V1.class", "ec/uio/example/Owner.class", "ec/uio/contracts/Generated.class"):
            path = self.compiled / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()

    def test_agent_mismatch_never_installs(self):
        self.fetch.side_effect = [io.BytesIO(b"tampered")]
        with self.assertRaisesRegex(ValueError, "agent SHA-256"):
            self.command("prepare")
        self.assertFalse(self.init.exists())
        self.assertFalse((self.work / "agent.jar").exists())

    def test_retries_then_rejects_reuse_of_execution_directory(self):
        self.fetch.side_effect = [TimeoutError(), io.BytesIO(b"agent"), io.BytesIO(b"cli")]
        with patch.object(runner.time, "sleep"):
            self.command("prepare")
        self.assertEqual(3, self.fetch.call_count)
        self.assertIn(self.project.as_uri(), self.init.read_text())
        with self.assertRaises(FileExistsError):
            self.command("prepare")

    def test_missing_execution_data_cleans_up_and_never_runs_cli(self):
        self.command("prepare")
        with self.assertRaisesRegex(ValueError, "execution data"):
            self.command("report")
        self.java.assert_not_called()
        self.assertFalse(self.init.exists())

    def test_cli_mismatch_never_executes(self):
        self.inputs()
        (self.work / "cli.jar").write_bytes(b"tampered")
        with self.assertRaisesRegex(ValueError, "cli SHA-256"):
            self.command("report")
        self.java.assert_not_called()
        self.assertFalse(self.init.exists())

    def test_old_output_cannot_replace_missing_report(self):
        self.inputs()
        old = self.project / "build/reports/jacoco"
        old.mkdir(parents=True)
        (old / "jacoco.xml").write_text("<report/>")
        with self.assertRaises(FileNotFoundError):
            self.command("report")
        self.assertFalse(self.init.exists())

    def test_multiple_tasks_keep_migrations_and_skip_generated_classes(self):
        self.inputs()

        def render(command, **kwargs):
            self.assertTrue(kwargs["check"])
            self.assertEqual(set(command[4:command.index("--classfiles")]), set(self.work.glob("*.exec")))
            self.assertEqual(command[command.index("--sourcefiles") + 1], self.project / "src/main/java")
            classes = command[command.index("--classfiles") + 1]
            self.assertEqual({p.name for p in classes.rglob("*.class")}, {"Owner.class", "V1.class"})
            html = command[command.index("--html") + 1]
            html.mkdir()
            (html / "index.html").write_text("coverage")
            command[command.index("--xml") + 1].write_text('<report><counter type="LINE" covered="1"/></report>')

        self.java.side_effect = render
        self.command("report")
        output = self.project / "build/reports/jacoco"
        self.assertTrue((output / "html/index.html").is_file())
        self.assertTrue((output / "jacoco.xml").is_file())
        self.assertTrue((self.compiled / "ec/uio/contracts/Generated.class").is_file())
        self.assertFalse(self.init.exists())
