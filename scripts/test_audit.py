"""Run MS-10 on disposable loopback-only PostgreSQL servers. Never use deployment credentials."""
import argparse
import os
from pathlib import Path
import re
import secrets
import subprocess
import time
from xml.etree import ElementTree

import ci_retry

ROOT = Path(__file__).resolve().parents[1]
MODULE = ROOT / "services/audit-retention"
GRADLE = ROOT / "services/studies/gradlew"


def capture(*args, **kwargs):
    return subprocess.run(args, check=True, stdout=subprocess.PIPE, timeout=90, **kwargs).stdout


def db(containers, env, name, prefix):
    user = "synthetic"
    password = secrets.token_hex(16)
    instance = capture("docker", "run", "-d", "--rm", "--tmpfs", "/var/lib/postgresql/data",
                       "-e", "POSTGRES_USER=" + user, "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_DB=" + name,
                       "-p", "127.0.0.1::5432", "postgres:17.7-alpine",
                       env=dict(env, POSTGRES_PASSWORD=password)).decode().strip()
    if not re.fullmatch("[0-9a-f]{64}", instance):
        raise RuntimeError("Unexpected test container")
    containers.append(instance)
    port = int(capture("docker", "port", instance, "5432/tcp").decode().strip().split(":")[-1])
    env[prefix + "_DB_URL"] = f"jdbc:postgresql://127.0.0.1:{port}/{name}"
    env[prefix + "_DB_USER"] = user
    env[prefix + "_DB_PASSWORD"] = password
    for _ in range(45):
        if subprocess.run(["docker", "exec", instance, "pg_isready", "-h", "127.0.0.1", "-U", user, "-d", name],
                          timeout=6, stdout=subprocess.DEVNULL).returncode == 0:
            return instance
        time.sleep(0.5)
    raise RuntimeError("Disposable database did not start")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    canonical = ROOT / "contracts/protobuf/uio/audit/v1/audit.proto"
    if canonical.read_text(encoding="utf-8") != (MODULE / "src/main/proto/audit.proto").read_text(encoding="utf-8"):
        raise RuntimeError("Outdated audit contract")
    containers = []
    env = dict(os.environ)
    try:
        db(containers, env, "retention_db", "UIO_TEST_JOURNAL")
        gradle = str(GRADLE) + (".bat" if os.name == "nt" else "")
        ci_retry.run([gradle, "-p", str(MODULE), "--max-workers=1", "--console=plain",
                      *(["--offline"] if args.offline else []), "check", "postgresTest"], cwd=ROOT, env=env)
        results = MODULE / "build/test-results/postgresTest/TEST-ec.uio.audit.runtime.JournalTest.xml"
        report = ElementTree.parse(results).getroot()
        if not report.findall("testcase") or any(int(report.get(k)) for k in ("errors", "failures", "skipped")):
            raise RuntimeError("Incomplete PostgreSQL test run")
    finally:
        for container in containers:
            capture("docker", "stop", "-t", "2", container)


if __name__ == "__main__":
    main()
