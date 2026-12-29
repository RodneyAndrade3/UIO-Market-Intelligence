"""Deliver MS-05 through MS-07 only after protected MS-01 through MS-04 acceptance."""

import deploy_qa_ten as release
from deploy_qa_expansion import require
from qa_release_gate import REPOSITORY, github, require_approved_head

FOUR_WORKFLOW = "qa-four-service-release.yml"
FOUR_JOB = "Approved four-service QA release and synthetic acceptance"


def successful_four(sha, api=github):
    # Four writes its readiness manifest before running the authenticated checks.
    # A green workflow with a skipped release job is insufficient.
    runs = api(f"actions/workflows/{FOUR_WORKFLOW}/runs?branch=qa&event=workflow_dispatch&head_sha={sha}")
    latest = max(runs["workflow_runs"], key=lambda run: run["id"], default=None)
    require(latest and latest["head_sha"] == sha and latest["head_branch"] == "qa"
            and latest["path"] == ".github/workflows/" + FOUR_WORKFLOW
            and latest["event"] == "workflow_dispatch" and latest["head_repository"]["full_name"] == REPOSITORY
            and latest["status"] == "completed" and latest["conclusion"] == "success",
            "The latest four-service release must have passed on the approved QA commit.")
    jobs = api(f"actions/runs/{latest['id']}/jobs")["jobs"]
    require(any(job["name"] == FOUR_JOB and job["conclusion"] == "success" for job in jobs),
            "The protected four-service acceptance job did not pass.")


def approved_head(env):
    require(env.get("UIO_QA_SEVEN_ENABLED") == "true" and env.get("UIO_QA_TEN_ENABLED", "").lower() != "true",
            "Seven-service mode requires an exclusive opt-in.")
    sha = require_approved_head(env, seven=True)
    successful_four(sha)
    return sha


SEVEN = release.ReleaseScope("seven", (release.PRICES, release.SUPPLIERS, release.SURVEYS), approved_head)


if __name__ == "__main__":
    release.main(SEVEN, __doc__)
