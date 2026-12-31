"""Standard-library checks using synthetic, local release bundles."""

import io
import json
import os
from pathlib import Path
import sys
import tarfile
import tempfile
import unittest

import activate

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
import qa_web_stage


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.root = self.base / "web"
        self.bundle = self.base / "bundle.tar.gz"
        self.manifest = self.base / "manifest.json"

    def build(self, index=b"one", extra=None):
        files = {"index.html": index, "assets/app.js": b"module"}
        with tarfile.open(self.bundle, "w:gz") as tar:
            for name, data in files.items():
                member = tarfile.TarInfo(name)
                member.size = len(data)
                tar.addfile(member, io.BytesIO(data))
            if extra:
                tar.addfile(extra)
        self.manifest.write_text(json.dumps({
            "version": 1,
            "bundle_sha256": activate.digest(self.bundle.read_bytes()),
            "files": {name: activate.digest(data) for name, data in files.items()},
        }), encoding="utf-8")
        return activate.digest(self.manifest.read_bytes())

    def test_publisher_bundle(self):
        source = self.base / "source"
        (source / "assets").mkdir(parents=True)
        script = "assets/" + "a" * (50 if os.name == "nt" else 110) + ".js"
        (source / script).write_bytes(b"export default 1")
        (source / "index.html").write_text(f'<script type="module" src="/{script}"></script>')
        package = qa_web_stage.package(source)
        self.bundle.write_bytes(package["bundle.tar.gz"])
        data = package["manifest.json"]
        parsed = activate.parse_manifest(data, activate.digest(data))
        self.root.mkdir()
        activate.unpack(self.bundle, parsed, self.root)
        activate.verify(self.root, parsed)
        (self.root / script).chmod(0o644)
        (self.root / "index.html").chmod(0o644)

    def test_untrusted_inputs(self):
        sha = self.build()
        data = self.manifest.read_bytes()
        parsed = activate.parse_manifest(data, sha)
        with self.assertRaises(ValueError):
            activate.parse_manifest(data, "0" * 64)
        for name in ("../index.html", "/etc/passwd", ".env", "assets/file.map", "assets/../key"):
            parsed["files"][name] = sha
            bad = json.dumps(parsed).encode()
            with self.assertRaises(ValueError):
                activate.parse_manifest(bad, activate.digest(bad))
            del parsed["files"][name]
        self.bundle.write_bytes(b"tampered")
        with self.assertRaises(ValueError):
            activate.unpack(self.bundle, parsed, self.base)

    def test_unsafe_members(self):
        for name in ("../escaped", "index.html", "assets/app.js"):
            extra = tarfile.TarInfo(name)
            if name == "assets/app.js":
                extra.type = tarfile.SYMTYPE
                extra.linkname = "/etc/passwd"
            sha = self.build(extra=extra)
            parsed = activate.parse_manifest(self.manifest.read_bytes(), sha)
            with tempfile.TemporaryDirectory(dir=self.base) as directory, self.assertRaises(ValueError):
                activate.unpack(self.bundle, parsed, Path(directory))
        self.assertFalse((self.base / "escaped").exists())

    @unittest.skipUnless(os.name == "posix", "Linux release switching")
    def test_switch_and_rollback(self):
        first = self.build()
        activate.switch(self.root, first, self.manifest, self.bundle)
        index = self.root / "current" / "index.html"
        self.assertEqual(index.read_bytes(), b"one")
        second = self.build(b"two")
        for _ in range(2):
            activate.switch(self.root, second, self.manifest, self.bundle)
        self.assertEqual(index.read_bytes(), b"two")
        activate.switch(self.root, first)
        self.assertEqual(index.read_bytes(), b"one")
        stale = self.root / "releases" / second / "dist" / "index.html"
        stale.chmod(0o644)
        stale.write_bytes(b"corrupt")
        with self.assertRaises(ValueError):
            activate.switch(self.root, second)
        self.assertEqual(index.read_bytes(), b"one")


if __name__ == "__main__":
    unittest.main()
