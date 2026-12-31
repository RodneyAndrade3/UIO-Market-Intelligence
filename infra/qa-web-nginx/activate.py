"""Activate a downloaded QA web release on Linux using a trusted manifest digest."""

import argparse
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import re
import sys
import tarfile
from tempfile import TemporaryDirectory
import zlib

LIMIT = 70 * 1024 * 1024
SHA = re.compile("[0-9a-f]{64}")
OCR = {"ocr/worker.min.js", "ocr/tesseract-core-lstm.wasm.js", "ocr/spa.traineddata.gz"}
ASSET = re.compile(r"assets/[A-Za-z0-9_-]{1,180}\.(css|js|png|svg|jpg|jpeg|webp|woff2|wasm)")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def unique_keys(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "Duplicate manifest key")
    return result


def parse_manifest(data, expected):
    require(digest(data) == expected, "Manifest checksum mismatch")
    manifest = json.loads(data.decode("utf-8"), object_pairs_hook=unique_keys)
    require(isinstance(manifest, dict) and set(manifest) == {"version", "bundle_sha256", "files"},
            "Invalid manifest schema")
    require(type(manifest["version"]) is int and manifest["version"] == 1, "Invalid version")
    require(isinstance(manifest["bundle_sha256"], str) and SHA.fullmatch(manifest["bundle_sha256"]),
            "Invalid bundle checksum")
    files = manifest["files"]
    require(isinstance(files, dict) and "index.html" in files and len(files) <= 500, "Invalid file set")
    require(not OCR.intersection(files) or OCR.issubset(files), "Partial OCR bundle")
    for name, checksum in files.items():
        require((name == "index.html" or name in OCR or ASSET.fullmatch(name))
                and isinstance(checksum, str) and SHA.fullmatch(checksum), "Invalid file entry")
    return manifest


def read_limited(path, limit):
    with path.open("rb") as stream:
        data = stream.read(limit + 1)
    require(len(data) <= limit, "Input too large")
    return data


def unpack(bundle, manifest, destination):
    data = read_limited(bundle, LIMIT)
    require(digest(data) == manifest["bundle_sha256"], "Bundle checksum mismatch")
    with gzip.GzipFile(fileobj=io.BytesIO(data)) as compressed:
        raw = compressed.read(LIMIT + 1)
    require(len(raw) <= LIMIT, "Archive too large")
    remaining = set(manifest["files"])
    with tarfile.open(fileobj=io.BytesIO(raw), mode="r:") as archive:
        for member in archive:
            require(member.name in remaining and member.type in (tarfile.REGTYPE, tarfile.AREGTYPE)
                    and member.sparse is None and 0 < member.size <= LIMIT, "Unexpected archive entry")
            remaining.remove(member.name)
            target = destination / member.name
            target.parent.mkdir(exist_ok=True)
            with target.open("xb") as output:
                output.write(archive.extractfile(member).read())
            target.chmod(0o444)
    require(not remaining, "Missing archive entry")


def verify(directory, manifest):
    require(directory.is_dir() and not directory.is_symlink(), "Missing release")
    files = {}
    total = 0
    for path in directory.rglob("*"):
        name = path.relative_to(directory).as_posix()
        require(not path.is_symlink(), "Unexpected link")
        if path.is_dir():
            require(name in {"assets", "ocr"}, "Invalid asset directory")
            continue
        require(name in manifest["files"] and path.is_file() and path.stat().st_nlink == 1,
                "Unexpected local file")
        data = read_limited(path, 64 * 1024 * 1024 - total)
        require(data, "Empty asset")
        total += len(data)
        files[name] = digest(data)
    require(files == manifest["files"], "Release checksum mismatch")


def switch(root, sha256, manifest=None, bundle=None):
    import fcntl

    require(SHA.fullmatch(sha256), "Invalid manifest digest")
    root.mkdir(parents=True, exist_ok=True, mode=0o755)
    with (root / ".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        release = root / "releases" / sha256
        receipt = release / "manifest.json"
        if manifest is None:
            manifest = receipt
        data = read_limited(manifest, 128 * 1024)
        parsed = parse_manifest(data, sha256)
        release.parent.mkdir(exist_ok=True, mode=0o755)
        with TemporaryDirectory(dir=root) as temporary:
            stage = Path(temporary)
            if bundle is not None:
                content = stage / "dist"
                content.mkdir()
                unpack(bundle, parsed, content)
                verify(content, parsed)
                (stage / "manifest.json").write_bytes(data)
                if not release.exists():
                    stage.chmod(0o755)
                    stage.rename(release)
            require(not release.is_symlink() and not receipt.is_symlink() and receipt.read_bytes() == data,
                    "Invalid local receipt")
            verify(release / "dist", parsed)
            # Create the link on the same filesystem so rename is atomic.
            with TemporaryDirectory(dir=root) as links:
                link = Path(links) / "next"
                link.symlink_to(release.relative_to(root) / "dist")
                link.replace(root / "current")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path("/srv/qa-web"))
    commands = parser.add_subparsers(required=True)
    activate = commands.add_parser("activate")
    activate.add_argument("manifest", type=Path)
    activate.add_argument("bundle", type=Path)
    rollback = commands.add_parser("rollback")
    for command in (activate, rollback):
        command.add_argument("--sha256", required=True)
    args = parser.parse_args()
    os.umask(0o022)
    try:
        switch(**vars(args))
    except (ValueError, OSError, EOFError, tarfile.TarError, zlib.error, RecursionError):
        sys.exit("Release refused. Check inputs, trusted digest and local storage.")
    print(args.sha256)


if __name__ == "__main__":
    main()
