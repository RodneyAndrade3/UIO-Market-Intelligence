"""Exercise QA version validation using only temporary, offline Git repositories."""

from contextlib import chdir, redirect_stderr, redirect_stdout
import io
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from sonar_qa_version import main


class VersionTests(unittest.TestCase):
    def setUp(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.enterContext(chdir(folder))
        # Do not inherit a checkout's Git directory, config or index in tests.
        env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
        env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull, GIT_DIR=str(folder / ".git"),
                   GIT_WORK_TREE=str(folder),
                   GIT_AUTHOR_NAME="Fixture", GIT_COMMITTER_NAME="Fixture",
                   GIT_AUTHOR_EMAIL="fixture@example.invalid", GIT_COMMITTER_EMAIL="fixture@example.invalid")
        self.enterContext(patch.dict(os.environ, env, clear=True))
        self.git("init", "--quiet", "--initial-branch=qa")
        self.sha = self.commit()
        self.git("update-ref", "refs/remotes/origin/qa", self.sha)

    def git(self, *args):
        result = subprocess.run(["git", *args], capture_output=True, text=True, timeout=15)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout.strip()

    def commit(self):
        self.git("commit", "--allow-empty", "--quiet", "-m", "Synthetic changes")
        return self.git("rev-parse", "HEAD")

    def tag(self, tag="qa-v1.1.0"):
        self.git("tag", "-a", tag, "-m", "Synthetic delivery")

    def check(self, tag="qa-v1.1.0", sha=None, expected=None):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            result = main(["--tag", tag, "--sha", sha if sha is not None else self.sha])
        if expected is None:
            self.assertNotEqual(result, 0)
            self.assertEqual(out.getvalue(), "")
            self.assertTrue(err.getvalue())
        else:
            self.assertEqual(result, 0, err.getvalue())
            self.assertEqual(out.getvalue(), expected + "\n")
            self.assertEqual(err.getvalue(), "")

    def test_exact_annotated_release_on_detached_head(self):
        self.tag()
        self.git("switch", "--detach", self.sha)
        self.check(expected="1.1.0")

    def test_missing_lightweight_and_aliased_tags(self):
        self.check()
        self.git("tag", "qa-v1.1.0")
        self.check()
        self.tag("qa-v1.1.1")
        self.git("update-ref", "refs/tags/qa-v1.1.2", "refs/tags/qa-v1.1.1")
        self.check("qa-v1.1.2")

    def test_only_canonical_stable_versions_above_history(self):
        for tag in ("qa-v01.1.0", "qa-v1.01.0", "qa-v1.1.00", "qa-v1.1", "qa-v1.1.0-rc1",
                    "qa-v1.1.0+build", "QA-v1.1.0", "qa-v0.99.99", "qa-v1.0.0"):
            with self.subTest(tag=tag):
                self.tag(tag)
                self.check(tag)
        self.tag("qa-v1.0.1")
        self.check("qa-v1.0.1", expected="1.0.1")

    def test_head_qa_ref_tag_and_full_sha_must_agree(self):
        self.tag()
        for invalid in (self.sha[:10], self.sha + "^0", "0" * 40, "HEAD", ""):
            self.check(sha=invalid)
        next_sha = self.commit()
        self.check()  # HEAD advanced beyond the remote and tag.
        self.tag("qa-v1.2.0")
        self.check("qa-v1.2.0", next_sha)  # Remote QA is stale.
        self.git("update-ref", "refs/remotes/origin/qa", next_sha)
        self.check(sha=next_sha)  # Tag on ancestor.
        self.check("qa-v1.2.0", next_sha, expected="1.2.0")

    def test_numeric_version_order_on_ancestors_and_same_commit(self):
        self.tag("qa-v1.10.0")
        self.sha = self.commit()
        self.git("update-ref", "refs/remotes/origin/qa", self.sha)
        self.tag("qa-v1.9.9")
        self.check("qa-v1.9.9")
        self.tag("qa-v1.10.1")
        self.check("qa-v1.10.1", expected="1.10.1")
        self.tag("qa-v2.0.0")
        self.check("qa-v1.10.1")

    def test_unrelated_branches_and_non_delivery_tags_do_not_block_qa(self):
        self.git("switch", "-c", "unrelated")
        self.commit()
        self.tag("qa-v9.9.9")
        self.git("switch", "qa")
        self.tag("v9.9.9")
        self.tag()
        self.check(expected="1.1.0")

    def test_missing_remote_or_incomplete_history(self):
        self.tag()
        self.git("update-ref", "-d", "refs/remotes/origin/qa")
        self.check()
        self.git("update-ref", "refs/remotes/origin/qa", self.sha)
        (Path(".git") / "shallow").write_text(self.sha + "\n", encoding="ascii")
        self.check()


if __name__ == "__main__":
    unittest.main()
