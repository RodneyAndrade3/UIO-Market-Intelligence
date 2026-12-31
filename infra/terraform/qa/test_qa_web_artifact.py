import hashlib
from pathlib import Path
import tempfile
import unittest
import zipfile
from unittest.mock import Mock

import qa_web_artifact as web


class ArtifactTest(unittest.TestCase):
    def setUp(self):
        self.sha = "a" * 40
        self.env = dict(GITHUB_EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/qa",
                        GITHUB_SHA=self.sha, GITHUB_REPOSITORY=web.REPOSITORY,
                        REQUESTED_QA_SHA=self.sha, UIO_QA_WEB_RELEASE_SHA=self.sha,
                        UIO_QA_WEB_ENABLED="true", VITE_SUPABASE_URL="https://" + "a" * 20 + ".supabase.co",
                        VITE_SUPABASE_PUBLISHABLE_KEY="sb_publishable_" + "a" * 30)
        self.config = web.public_config(self.env)
        self.run = dict(id=72, head_sha=self.sha, event="push", status="completed", conclusion="success",
                        head_branch="qa", head_repository={"full_name": web.REPOSITORY})
        self.artifact = dict(name="web-dist", expired=False, id=345, size_in_bytes=1234,
                             digest="sha256:" + "f" * 64)

    def api(self, path):
        if path == "git/ref/heads/qa":
            return {"object": {"sha": self.sha}}
        if path.startswith("actions/workflows/service-ci.yml/runs?"):
            return {"workflow_runs": [self.run]}
        self.assertEqual(path, "actions/runs/72/artifacts?name=web-dist&per_page=100")
        return {"artifacts": [self.artifact], "total_count": 1}

    def test_approved_source(self):
        self.assertEqual(web.approve(self.env, self.api), (72, 345, self.artifact["digest"]))

    def test_wrong_context_or_approval(self):
        for k, v in dict(GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/main", GITHUB_SHA="",
                         GITHUB_REPOSITORY="someone/fork", REQUESTED_QA_SHA="b" * 40,
                         UIO_QA_WEB_RELEASE_SHA="", UIO_QA_WEB_ENABLED="false",
                         UIO_QA_TEN_ENABLED="True", UIO_QA_BASELINE_AUTODEPLOY="true").items():
            with self.subTest(k=k), self.assertRaises(ValueError):
                web.approve({**self.env, k: v}, Mock(side_effect=AssertionError))
        with self.assertRaises(ValueError):
            web.approve(self.env, lambda _: {"object": {"sha": "b" * 40}})

    def test_failed_or_foreign_run(self):
        for k, v in dict(event="pull_request", status="queued", conclusion="failure", head_branch="dev",
                         head_sha="b" * 40, head_repository={"full_name": "someone/fork"}).items():
            with self.subTest(k=k), self.assertRaises(ValueError):
                saved = self.run[k]
                self.run[k] = v
                try:
                    web.approve(self.env, self.api)
                finally:
                    self.run[k] = saved

    def test_artifact_metadata(self):
        for k, v in dict(expired=True, digest="", name="web-test-results", id=-1, size_in_bytes=web.LIMIT+1).items():
            with self.subTest(k=k), self.assertRaises(ValueError):
                web.approve(self.env, lambda path: {"artifacts": [{**self.artifact, k: v}], "total_count": 1}
                            if "/artifacts?" in path else self.api(path))
        with self.assertRaises(ValueError):
            web.approve(self.env, lambda path: {"artifacts": [self.artifact] * 2, "total_count": 2}
                        if "/artifacts?" in path else self.api(path))

    def test_browser_keys_only(self):
        for env in [dict(VITE_SUPABASE_URL="http://localhost"),
                    dict(VITE_SUPABASE_URL="https://x@invalid.test"),
                    dict(VITE_SUPABASE_PUBLISHABLE_KEY="sb_secret_fake"),
                    dict(VITE_SUPABASE_PUBLISHABLE_KEY="")]:
            with self.assertRaises(ValueError):
                web.public_config({**self.env, **env})

    def test_download_integrity(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            archive = root / "web.zip"
            with zipfile.ZipFile(archive, "w") as z:
                z.writestr("index.html", "test")
                z.writestr("assets/index-12345678.js", " ".join(self.config))
            digest = "sha256:" + hashlib.sha256(archive.read_bytes()).hexdigest()
            with self.assertRaises(ValueError):
                web.unpack(archive, root/"bad", "sha256:" + "a"*64, self.config)
            with self.assertRaises(ValueError):
                web.unpack(archive, root/"wrong", digest, ("wrong",))
            web.unpack(archive, root/"valid", digest, self.config)
            self.assertTrue((root/"valid/index.html").is_file())

    def test_unsafe_zip_paths(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            archive = root / "web.zip"
            for name in ["../outside", "/absolute", "x/../file", "C:\\index.html", "assets//foo"]:
                with zipfile.ZipFile(archive, "w") as z:
                    z.writestr(name, "bad")
                digest = "sha256:" + hashlib.sha256(archive.read_bytes()).hexdigest()
                with self.subTest(name=name), self.assertRaises(ValueError):
                    web.unpack(archive, root/"unsafe", digest, self.config)
                self.assertFalse((root/"unsafe").exists())
