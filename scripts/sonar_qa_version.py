"""Print the stable SonarQube version of an annotated release at the current QA commit."""

import argparse
import re
import subprocess
import sys

NUMBER = r"(0|[1-9][0-9]*)"
TAG = re.compile(rf"qa-v{NUMBER}\.{NUMBER}\.{NUMBER}")
HISTORICAL_VERSION = (1, 0, 0)  # Course version 1.0 predates release tags.


def git(*args):
    return subprocess.run(
        ["git", "--no-replace-objects", *args],
        check=True, capture_output=True, encoding="utf-8", errors="replace", timeout=30,
    ).stdout.rstrip("\r\n")


def release_version(tag, sha):
    match = TAG.fullmatch(tag)
    if not match or not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise ValueError("Expected qa-vMAJOR.MINOR.PATCH and a full lowercase commit SHA.")
    version = tuple(map(int, match.groups()))
    if version <= HISTORICAL_VERSION:
        raise ValueError("The release must be newer than the historical SonarQube version 1.0.")
    if git("rev-parse", "--is-shallow-repository") != "false":
        raise ValueError("Checking QA release order requires full Git history and tags.")
    if git("rev-parse", "--verify", "HEAD") != sha or git("rev-parse", "--verify", "refs/remotes/origin/qa") != sha:
        raise ValueError("HEAD, origin/qa and the requested commit must match.")

    # Check both the ref and the name stored inside the annotation. A second ref
    # pointing to an existing tag object must not count as a new delivery.
    refs = git("for-each-ref", "--merged=" + sha,
               "--format=%(refname)%09%(tag)%09%(*objecttype)%09%(*objectname)", "refs/tags/qa-v*")
    found = False
    for row in refs.splitlines():
        ref, annotation, target_type, target = row.split("\t")
        other = TAG.fullmatch(annotation)
        if not other or ref != "refs/tags/" + annotation or target_type != "commit":
            continue
        if tuple(map(int, other.groups())) > version:
            raise ValueError("A later QA delivery version already exists in this commit's history.")
        if annotation == tag and target == sha:
            found = True
    if not found:
        raise ValueError("Expected an exact annotated QA release tag directly on the requested commit.")
    return tag.removeprefix("qa-v")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--sha", required=True)
    args = parser.parse_args(argv)
    try:
        print(release_version(args.tag, args.sha))
    except ValueError as error:
        print(error, file=sys.stderr)
        return 1
    except (OSError, subprocess.SubprocessError):
        print("Could not verify the local QA ref, release tags and history.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
