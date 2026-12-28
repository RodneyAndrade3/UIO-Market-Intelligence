"""Run MS-10 on disposable loopback-only PostgreSQL servers. Never use deployment credentials."""
import argparse
import os
from pathlib import Path
import queue
import re
import secrets
import shutil
import subprocess
import tempfile
import threading
import time
from xml.etree import ElementTree

import ci_retry
from audit_mqtt import mqtt

ROOT = Path(__file__).resolve().parents[1]
MODULE = ROOT / "services/audit-retention"
CLI = MODULE / "build/install/audit-retention/bin/audit-retention"
GRADLE = ROOT / "services/studies/gradlew"


def capture(*args, **kwargs):
    return subprocess.run(args, check=True, stdout=subprocess.PIPE, timeout=90, **kwargs).stdout


def certificates(path):
    exe = shutil.which("openssl") or "C:/Program Files/Git/usr/bin/openssl.exe"

    def run(*args):
        capture(exe, *args, cwd=path, stderr=subprocess.PIPE)

    run("req", "-newkey", "rsa:2048", "-x509", "-nodes", "-days", "1", "-subj", "/CN=TestCA",
        "-keyout", "ca.key", "-out", "ca.crt", "-addext", "basicConstraints=critical,CA:TRUE")
    names = {"accounts": "ms-01", "studies": "ms-02", "geography": "ms-03", "backup": "backup-custodian",
             "audit": "ms-10", "other": "ms-99", "signals": "n8n"}
    for name, subject in names.items():
        san = "URI:spiffe://uio/" + subject
        if name == "audit":
            san += ",IP:127.0.0.1,DNS:localhost"
        (path / "ext").write_text("basicConstraints=critical,CA:FALSE\nsubjectAltName=" + san +
                                  "\nextendedKeyUsage=" + ("serverAuth," if name == "audit" else "") + "clientAuth\n")
        run("req", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=" + subject,
            "-keyout", name + ".key", "-out", "client.csr")
        run("x509", "-req", "-in", "client.csr", "-CA", "ca.crt", "-CAkey", "ca.key", "-CAcreateserial",
            "-days", "1", "-extfile", "ext", "-out", name + ".crt")
    run("req", "-newkey", "rsa:2048", "-x509", "-nodes", "-days", "1", "-subj", "/CN=Unknown",
        "-keyout", "unknown.key", "-out", "unknown.crt", "-addext", "subjectAltName=URI:spiffe://uio/ms-01")
    (path / "ca.key").unlink()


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


def sql(container, name, statement):
    return capture("docker", "exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                   "-U", "synthetic", "-d", name, "-c", statement).decode().strip()


def server(env, tasks):
    process = subprocess.Popen(["java", "-cp", str(CLI.parents[1] / "lib/*"), "ec.uio.audit.runtime.AuditServer"],
                               env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    lines = queue.Queue()

    def reader():
        for line in process.stdout:
            lines.put(line)
        lines.put(None)

    threading.Thread(target=reader, daemon=True).start()
    try:
        while (line := lines.get(timeout=45)) is not None:
            if line.startswith("MS-10 ready on loopback port "):
                env["UIO_TEST_PORT"] = str(int(line.split()[-1]))
                tasks()
                return
            print(line, end="")
        raise RuntimeError("Server terminated before readiness")
    finally:
        if process.poll() is None:
            process.terminate()
        process.wait(timeout=10)


def run(offline, with_mqtt):
    gradle = [str(GRADLE) + ".bat"] if os.name == "nt" else ["sh", str(GRADLE)]
    gradle += ["-p", str(MODULE), "--max-workers=1", "--console=plain"]
    if offline:
        gradle.append("--offline")
    if (MODULE / "src/main/proto/audit.proto").read_text() != (
            ROOT / "contracts/protobuf/uio/audit/v1/audit.proto").read_text():
        raise RuntimeError("Stale MS-10 contract")
    ci_retry.run([*gradle, "check", "installDist"], cwd=ROOT, check=True)
    with tempfile.TemporaryDirectory(prefix="ms10-") as folder:
        tls = Path(folder)
        certificates(tls)
        key = tls / "journal.bin"
        key.write_bytes(secrets.token_bytes(32))
        env = dict(os.environ, UIO_AUDIT_KEY_FILE=str(key), UIO_AUDIT_TLS_DIR=str(tls), UIO_AUDIT_PORT="0")
        containers = []
        try:
            audit = db(containers, env, "retention_db", "UIO_AUDIT")
            journal = db(containers, env, "suppression_db", "UIO_JOURNAL")
            capture("docker", "exec", audit, "createdb", "-U", "synthetic", "journal_tests")
            env["UIO_TEST_JOURNAL_DB_URL"] = env["UIO_AUDIT_DB_URL"].rsplit("/", 1)[0] + "/journal_tests"
            env["UIO_TEST_JOURNAL_DB_USER"] = env["UIO_AUDIT_DB_USER"]
            env["UIO_TEST_JOURNAL_DB_PASSWORD"] = env["UIO_AUDIT_DB_PASSWORD"]
            cmd = [str(CLI) + ".bat"] if os.name == "nt" else ["sh", str(CLI)]
            subprocess.run([*cmd, "--provision"], env=env, check=True, timeout=60)
            backup = capture("docker", "exec", audit, "pg_dump", "-U", "synthetic", "-Fc", "retention_db")
            server(env, lambda: ci_retry.run([*gradle, "postgresTest"], cwd=ROOT, env=env, check=True))
            for name in ("JournalTest", "PostgresTest"):
                results = MODULE / "build/test-results/postgresTest" / f"TEST-ec.uio.audit.runtime.{name}.xml"
                report = ElementTree.parse(results).getroot()
                if not report.findall("testcase") or any(int(report.get(k)) for k in ("errors", "failures", "skipped")):
                    raise RuntimeError(f"Incomplete PostgreSQL test run: {name}")
            print((MODULE / "build/reports/dispatch.json").read_text())
            restored = db(containers, env, "retention_db", "UIO_AUDIT")
            capture("docker", "exec", "-i", restored, "pg_restore", "--exit-on-error", "-U", "synthetic",
                    "-d", "retention_db", input=backup)

            def check_recovery():
                rows = "SELECT count(*) FROM ms10_entry"
                if (int(sql(audit, "retention_db", rows)) < 25 or sql(restored, "retention_db", rows) != "0"
                        or int(sql(journal, "suppression_db", rows)) < 3):
                    raise RuntimeError("Restored database and independent journal do not match expected cuts")

            server(env, check_recovery)
            print("PASS isolated backup restored to a clean third database and independent suppression retained")
            if with_mqtt:
                mqtt(env, tls, CLI.parents[1])
        finally:
            for instance in reversed(containers):
                subprocess.run(["docker", "stop", "-t", "2", instance], timeout=20, stdout=subprocess.DEVNULL, check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--mqtt", action="store_true")
    args = parser.parse_args()
    run(args.offline, args.mqtt)
