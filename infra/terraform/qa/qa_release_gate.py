"""Bind an explicitly approved manual release to the passing build of the live QA SHA."""

import json
import os
import re
from urllib.request import Request, urlopen

from deploy_qa import REPOSITORY
from qa_acceptance import AcceptanceError, checked_fixture
from qa_four_acceptance import checked_outsider


def github(path):
    request = Request(
        f"https://api.github.com/repos/{REPOSITORY}/{path}",
        headers={"Authorization": "Bearer " + os.environ["GH_TOKEN"],
                 "Accept": "application/vnd.github+json",
                 "X-GitHub-Api-Version": "2022-11-28"},
    )
    with urlopen(request, timeout=10) as response:
        return json.load(response)


def require_approved_head(env, api=github, *, ten=False, seven=False):
    if seven and ten:
        raise ValueError("Select one QA release scope.")
    scope = "seven" if seven else "ten" if ten else "four"
    approval = "UIO_QA_EXPANSION_RELEASE_SHA" if scope == "four" else f"UIO_QA_{scope.upper()}_RELEASE_SHA"
    if env.get("QA_RELEASE_SCOPE", "four") != scope:
        raise ValueError("QA dispatch scope mismatch.")
    if scope != "four" and env.get(f"ALLOW_SYNTHETIC_{scope.upper()}_ACCEPTANCE") != "true":
        raise ValueError(f"The {scope}-service dispatch requires explicit acceptance approval.")
    if seven and (env.get("UIO_QA_SEVEN_ENABLED") != "true" or env.get("UIO_QA_TEN_ENABLED", "").lower() == "true"):
        raise ValueError("Seven-service QA must be enabled exclusively.")
    if ten and env.get("UIO_QA_SEVEN_ENABLED", "").lower() == "true":
        raise ValueError("Ten-service dispatch is disabled during seven-service QA.")
    sha = env.get("GITHUB_SHA", "")
    if (env.get("GITHUB_EVENT_NAME") != "workflow_dispatch"
            or env.get("GITHUB_REF") != "refs/heads/qa"
            or env.get("GITHUB_REPOSITORY") != REPOSITORY
            or not re.fullmatch("[0-9a-f]{40}", sha)
            or env.get("REQUESTED_QA_SHA") != sha
            or env.get(approval) != sha):
        raise ValueError("Explicit manual QA dispatch and protected approval for this exact commit are required.")
    if api("git/ref/heads/qa")["object"]["sha"] != sha:
        raise ValueError("The approved QA commit is no longer the current qa head.")
    return sha


def successful_build(sha, api=github):
    path = f"actions/workflows/service-ci.yml/runs?branch=qa&event=push&head_sha={sha}"
    matches = [
        run for run in api(path)["workflow_runs"]
        if run.get("head_sha") == sha and run.get("head_branch") == "qa"
        and run.get("event") == "push" and run.get("head_repository", {}).get("full_name") == REPOSITORY
    ]
    if not matches:
        raise ValueError("Service CI has no trusted QA push build for this commit.")
    newest = max(matches, key=lambda run: run["id"])
    if newest.get("status") != "completed" or newest.get("conclusion") != "success":
        raise ValueError("The latest Service CI push run for this QA commit has not passed.")
    return newest["id"]


def main(env):
    sha = require_approved_head(env)
    try:
        fixture = checked_fixture(env["UIO_QA_ACCEPTANCE_FIXTURE"])
        checked_outsider(env["UIO_QA_FOUR_SERVICE_FIXTURE"], fixture)
    except (AcceptanceError, ValueError, KeyError, TypeError, AttributeError):
        raise ValueError("The protected synthetic QA fixtures must specify the approved study and distinct owners.") from None
    run_id = successful_build(sha)
    with open(env["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write(f"approved=true\nci-run-id={run_id}\n")


if __name__ == "__main__":
    try:
        main(os.environ)
    except (ValueError, KeyError, OSError) as error:
        message = str(error) if isinstance(error, ValueError) else "The trusted QA GitHub check failed."
        raise SystemExit(message) from None
