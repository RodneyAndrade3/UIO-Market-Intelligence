"""Link the tests and their downloadable reports in the Actions run summary."""

import json
import os
from urllib.error import URLError
from urllib.request import Request, urlopen


def pages(path, key):
    root = f"{os.environ['GITHUB_API_URL']}/repos/{os.environ['GITHUB_REPOSITORY']}"
    for page in range(1, 21):
        request = Request(
            f"{root}/{path}?per_page=100&page={page}",
            headers={"Authorization": f"Bearer {os.environ['GH_TOKEN']}",
                     "Accept": "application/vnd.github+json"},
        )
        with urlopen(request, timeout=8) as response:
            items = json.load(response)[key]
        yield from items
        if len(items) < 100:
            return


def main():
    run_id = os.environ["GITHUB_RUN_ID"]
    repo = os.environ["GITHUB_REPOSITORY"]
    run_url = f"{os.environ['GITHUB_SERVER_URL']}/{repo}/actions/runs/{run_id}"
    lines = ["## Test evidence", "", f"[All jobs and artifacts]({run_url})", ""]
    try:
        jobs = pages(f"actions/runs/{run_id}/jobs", "jobs")
        lines += ["| Job | Result |", "| --- | --- |"]
        for job in jobs:
            if job["name"] != "CI result":
                result = job.get("conclusion") or job["status"]
                name = job["name"].replace("|", "\\|")
                lines.append(f"| [{name}]({run_url}/job/{job['id']}) | {result} |")
        artifacts = pages(f"actions/runs/{run_id}/artifacts", "artifacts")
        reports = [
            artifact for artifact in artifacts
            if not artifact["expired"] and (
                artifact["name"].endswith(("-results", "-evidence"))
                or artifact["name"].startswith("java-results-")
            )
        ]
        if reports:
            lines += ["", "### Downloadable test reports", ""]
            for artifact in sorted(reports, key=lambda item: item["name"]):
                lines.append(f"- [{artifact['name']}]({run_url}/artifacts/{artifact['id']})")
    except (URLError, TimeoutError, ValueError, KeyError):
        lines += ["", "Open the run to see the jobs and available reports."]
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        summary.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
