"""Run the web test hook and report real JUnit results, or explicit missing suites."""

import json
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET


def summarize(reports, has_suite):
    cases = []
    for report in reports:
        cases.extend(ET.parse(report).getroot().iter("testcase"))
    failed = sum(case.find("failure") is not None or case.find("error") is not None for case in cases)
    skipped = sum(case.find("skipped") is not None for case in cases)
    executed = len(cases) - skipped
    if failed or (has_suite and executed == 0):
        status = "failed"
    elif executed:
        status = "passed"
    else:
        status = "unavailable"
    return {"status": status, "tests": len(cases), "executed": executed, "skipped": skipped, "failed": failed}


def main():
    kind, directory = sys.argv[1:]
    root = Path(directory).resolve()
    output = Path(".local/ci") / root.name
    output.mkdir(parents=True, exist_ok=True)
    returncode = 0
    if kind == "java":
        has_suite = any(root.glob("src/test/**/*.java"))
        reports = sorted(root.glob("build/test-results/**/TEST-*.xml"))
    elif kind == "web":
        scripts = json.loads((root / "package.json").read_text(encoding="utf-8"))["scripts"]
        has_suite = bool(scripts.get("test") or scripts.get("test:ci")) or any(
            ".test." in path.name or ".spec." in path.name or "__tests__" in path.parts
            for path in (root / "src").rglob("*") if path.is_file()
        )
        junit = output.resolve() / "junit"
        if scripts.get("test:ci"):
            junit.mkdir(parents=True, exist_ok=True)
            for previous in junit.glob("*.xml"):
                previous.unlink()
            env = {**os.environ, "CI": "true", "CI_JUNIT_DIR": str(junit)}
            returncode = subprocess.run(
                ["npm.cmd" if os.name == "nt" else "npm", "run", "test:ci"],
                cwd=root, env=env, check=False,
            ).returncode
        elif has_suite:
            print("Web tests exist: add test:ci with JUnit output under CI_JUNIT_DIR.")
            returncode = 1
        reports = sorted(junit.glob("*.xml"))
    else:
        raise SystemExit("Expected java or web")
    try:
        result = summarize(reports, has_suite)
    except (ET.ParseError, OSError):
        result = {"status": "failed", "reason": "Invalid or unreadable JUnit report"}
    if returncode:
        result["status"] = "failed"
    if result["status"] == "unavailable":
        result["reason"] = "No executable suite integrated; SCRUM-21/SCRUM-22 tests remain pending."
    text = json.dumps(result, indent=2) + "\n"
    (output / "test-status.json").write_text(text, encoding="utf-8")
    print(root.name + " tests: " + text)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            summary.write(f"### {root.name} tests\n\n```json\n{text}```\n")
    return 1 if result["status"] == "failed" else 0


if __name__ == "__main__":
    sys.exit(main())
