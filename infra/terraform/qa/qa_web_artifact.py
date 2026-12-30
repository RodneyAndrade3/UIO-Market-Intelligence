"""Verify the protected QA web release and fetch exactly its successful Service CI artifact."""
import hashlib
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import tempfile
import zipfile

from qa_release_gate import REPOSITORY, github, successful_build

LIMIT = 64 * 1024 * 1024


def public_config(env):
    url = env.get("VITE_SUPABASE_URL", "")
    key = env.get("VITE_SUPABASE_PUBLISHABLE_KEY", "")
    if not (re.fullmatch(r"https://[a-z0-9]{20}\.supabase\.co", url)
            and re.fullmatch(r"sb_publishable_[a-zA-Z0-9_-]{16,200}", key)):
        raise ValueError("Expected a QA Supabase project URL and browser publishable key.")
    return url, key


def approve(env, api=github):
    sha = env.get("GITHUB_SHA", "")
    if not (env.get("GITHUB_EVENT_NAME") == "workflow_dispatch"
            and env.get("GITHUB_REPOSITORY") == REPOSITORY
            and env.get("GITHUB_REF") == "refs/heads/qa"
            and re.fullmatch(r"[a-f0-9]{40}", sha)
            and sha == env.get("REQUESTED_QA_SHA") == env.get("UIO_QA_WEB_RELEASE_SHA")
            and env.get("UIO_QA_WEB_ENABLED") == "true"
            and env.get("UIO_QA_TEN_ENABLED", "").lower() != "true"
            and env.get("UIO_QA_BASELINE_AUTODEPLOY", "").lower() != "true"):
        raise ValueError("Explicit approval of the current QA-only web release is required.")
    if api("git/ref/heads/qa")["object"]["sha"] != sha:
        raise ValueError("QA advanced after the release was requested.")
    run = successful_build(sha, api)
    result = api(f"actions/runs/{run}/artifacts?name=web-dist&per_page=100")
    if result["total_count"] != 1 or len(result["artifacts"]) != 1:
        raise ValueError("Expected one web-dist artifact in the latest passing CI run.")
    artifact = result["artifacts"][0]
    if not (artifact["name"] == "web-dist" and artifact["expired"] is False
            and type(artifact["id"]) is int and artifact["id"] > 0
            and 0 < artifact["size_in_bytes"] <= LIMIT
            and re.fullmatch(r"sha256:[0-9a-f]{64}", artifact["digest"])):
        raise ValueError("Invalid, expired or unverifiable QA web artifact.")
    return run, artifact["id"], artifact["digest"]


def unpack(archive, dest, digest, config):
    if archive.stat().st_size > LIMIT or "sha256:" + hashlib.sha256(archive.read_bytes()).hexdigest() != digest:
        raise ValueError("Web artifact checksum mismatch.")
    with zipfile.ZipFile(archive) as bundle:
        entries = bundle.infolist()
        if not entries or len(entries) > 1000 or sum(i.file_size for i in entries) > LIMIT:
            raise ValueError("Unexpected archive size.")
        names = set()
        for entry in entries:
            name = entry.filename
            path = PurePosixPath(name)
            if (path.is_absolute() or ".." in path.parts or name != str(path)
                    or not re.fullmatch(r"[A-Za-z0-9_./-]+", name)
                    or stat.S_ISLNK(entry.external_attr >> 16) or name in names):
                raise ValueError("Unsafe or duplicate web asset.")
            names.add(name)
        dest.mkdir()
        bundle.extractall(dest)
    if not any(all(value.encode() in content for value in config)
               for content in (f.read_bytes() for f in (dest / "assets").glob("*.js"))):
        raise ValueError("Rebuild on QA with the approved browser configuration.")


def main(env):
    config = public_config(env)
    run, artifact, digest = approve(env)
    with tempfile.TemporaryDirectory() as tmp:
        archive = Path(tmp) / "web.zip"
        with archive.open("xb") as stream:
            subprocess.run(["gh", "api", f"repos/{REPOSITORY}/actions/artifacts/{artifact}/zip"],
                           stdout=stream, check=True, timeout=120)
        unpack(archive, Path(env["RUNNER_TEMP"]) / "qa-web-dist", digest, config)
    if (run, artifact, digest) != approve(env):
        raise ValueError("Build changed while downloading. Review the new artifact.")
    print(f"Verified QA Service CI run {run}, web-dist {artifact}, {digest}")


if __name__ == "__main__":
    main(os.environ)
