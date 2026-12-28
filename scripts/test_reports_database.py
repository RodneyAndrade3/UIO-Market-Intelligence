"""Run MS-09 with disposable PostgreSQL and synthetic mTLS peers."""
import argparse
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import time
from xml.etree import ElementTree

import ci_retry
from study_tls import generate

ROOT = Path(__file__).resolve().parents[1]


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], check=True, cwd=ROOT, **kwargs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    for module, name in (("reports", "reports"), ("analysis", "analysis_snapshots"),
                         ("studies", "studies"), ("studies", "study_authorization")):
        canonical = ROOT / f"contracts/protobuf/uio/{module}/v1/{name}.proto"
        local = ROOT / f"services/reports/src/main/proto/{name}.proto"
        if canonical.read_text(encoding="utf-8") != local.read_text(encoding="utf-8"):
            raise RuntimeError(f"Outdated protobuf copy: {name}")
    with tempfile.TemporaryDirectory(prefix="reports-") as temp:
        tls = generate(Path(temp) / "tls")
        run(args.offline, tls)


def run(offline, tls):
    env = dict(os.environ, REPORTS_TEST_TLS=str(tls), POSTGRES_PASSWORD=secrets.token_hex(20))
    cid = docker("run", "--rm", "-d", "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_DB=reports_test",
                 "-e", "POSTGRES_USER=reports_tester",
                 "-p", "127.0.0.1::5432", "postgres:17.7-alpine", env=env, text=True,
                 stdout=subprocess.PIPE).stdout.strip()
    try:
        for _ in range(60):
            if subprocess.run(["docker", "exec", cid, "pg_isready", "-h", "127.0.0.1",
                               "-d", "reports_test", "-U", "reports_tester"], capture_output=True).returncode == 0:
                break
            time.sleep(0.5)
        else:
            raise RuntimeError("Test database did not become ready")
        host, port = docker("port", cid, "5432/tcp", text=True, stdout=subprocess.PIPE).stdout.strip().split(":")
        if host != "127.0.0.1" or not port.isdigit():
            raise RuntimeError("Expected a disposable loopback database")
        env["REPORTS_TEST_PORT"] = port
        env["REPORTS_TEST_PASSWORD"] = env["POSTGRES_PASSWORD"]
        gradle = str(ROOT / "services" / "studies" / ("gradlew.bat" if os.name == "nt" else "gradlew"))
        ci_retry.run([gradle, "-p", "services/reports", "--console=plain", "--max-workers=1",
                      *(["--offline"] if offline else []), "check", "bootJar", "postgresTest", "postgresLoad"],
                     cwd=ROOT, env=env)
        verify("postgresTest", "ReportStoreTest")
        verify("postgresTest", "ReadinessTest")
        verify("postgresTest", "ReportPostgresTest")
        verify("postgresLoad", "ReportPostgresTest")
    finally:
        docker("stop", "-t", "2", cid, stdout=subprocess.DEVNULL)


def verify(suite, name):
    path = ROOT / "services/reports/build/test-results" / suite / f"TEST-ec.uio.reports.{name}.xml"
    report = ElementTree.parse(path).getroot()
    if not report.findall("testcase") or any(int(report.get(key)) for key in ("errors", "failures", "skipped")):
        raise RuntimeError(f"Incomplete PostgreSQL tests in {suite}/{name}")


if __name__ == "__main__":
    main()
