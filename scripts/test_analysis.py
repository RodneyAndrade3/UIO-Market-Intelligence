"""Run MS-08 journal tests with disposable PostgreSQL."""
import argparse
import os
from pathlib import Path
import secrets
import subprocess
import time

from xml.etree import ElementTree

import ci_retry

ROOT = Path(__file__).resolve().parents[1]


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], check=True, cwd=ROOT, **kwargs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    env = dict(os.environ, POSTGRES_PASSWORD=secrets.token_hex(20))
    cid = docker("run", "--rm", "-d", "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_DB=analysis_db",
                 "-p", "127.0.0.1::5432", "postgres:17.7-alpine", env=env, text=True,
                 stdout=subprocess.PIPE).stdout.strip()
    try:
        for _ in range(60):
            if subprocess.run(["docker", "exec", cid, "pg_isready", "-h", "127.0.0.1",
                               "-d", "analysis_db", "-U", "postgres"], capture_output=True).returncode == 0:
                break
            time.sleep(0.5)
        else:
            raise RuntimeError("Test database did not become ready")
        host, port = docker("port", cid, "5432/tcp", text=True, stdout=subprocess.PIPE).stdout.strip().split(":")
        if host != "127.0.0.1" or not port.isdigit():
            raise RuntimeError("Expected a disposable loopback database")
        env["ANALYSIS_TEST_PORT"] = port
        gradle = str(ROOT / "services" / "studies" / ("gradlew.bat" if os.name == "nt" else "gradlew"))
        ci_retry.run([gradle, "-p", "services/analysis", "--console=plain", "--max-workers=1",
                      *(["--offline"] if args.offline else []), "check", "postgresTest"], cwd=ROOT, env=env)
        verify("postgresTest", "AnalysisJournalTest")
    finally:
        docker("stop", "-t", "2", cid, stdout=subprocess.DEVNULL)


def verify(suite, name):
    path = ROOT / "services/analysis/build/test-results" / suite / f"TEST-ec.uio.analysis.{name}.xml"
    report = ElementTree.parse(path).getroot()
    if not report.findall("testcase") or any(int(report.get(key)) for key in ("errors", "failures", "skipped")):
        raise RuntimeError(f"Incomplete PostgreSQL tests in {suite}/{name}")


if __name__ == "__main__":
    main()
