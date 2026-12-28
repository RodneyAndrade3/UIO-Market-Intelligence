"""Exercise the QA image against two isolated TLS PostgreSQL fixtures, without AWS."""
import base64
from contextlib import ExitStack
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile
import time


def docker(*args, env=None, timeout=90):
    return subprocess.run(["docker", *args], env=env, timeout=timeout, capture_output=True,
                          text=True, check=True).stdout.strip()


def certificates(folder, servers):
    openssl = shutil.which("openssl") or "C:/Program Files/Git/usr/bin/openssl.exe"

    def run(*args):
        subprocess.run([openssl, *args], cwd=folder, check=True, capture_output=True, timeout=20)

    run("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=TestCA",
        "-keyout", "ca.key", "-out", "ca.crt", "-addext", "basicConstraints=critical,CA:TRUE")
    for name, host in servers.items():
        directory = folder / name
        directory.mkdir()
        extra = ",URI:spiffe://uio/ms-10" if name == "service" else ""
        (folder / "test.ext").write_text(f"subjectAltName=DNS:{host}{extra}\nextendedKeyUsage=serverAuth\n")
        run("req", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=test", "-keyout", name + "/tls.key",
            "-out", "test.csr")
        run("x509", "-req", "-in", "test.csr", "-CA", "ca.crt", "-CAkey", "ca.key", "-CAcreateserial",
            "-days", "1", "-extfile", "test.ext", "-out", name + "/tls.crt")
    for ca in ("ca.crt", "rds-ca.crt"):
        shutil.copyfile(folder / "ca.crt", folder / "service" / ca)


def cleanup(stack, *args):
    stack.callback(subprocess.run, ["docker", *args], capture_output=True, timeout=30)


def exercise(folder, stack):
    name = "uio-ms10-" + secrets.token_hex(6)
    dbs = {"audit": "uio-qa-audit-retention.fixture.us-east-1.rds.amazonaws.com",
           "suppression": "uio-qa-suppression.fixture.us-east-1.rds.amazonaws.com"}
    certificates(folder, {**dbs, "service": "audit-retention.uio-qa.internal"})
    docker("network", "create", "--internal", name)
    cleanup(stack, "network", "rm", name)
    common = ["--pull=never", "--network", name]
    sources = {}
    instances = {}
    for db, hostname in dbs.items():
        password = secrets.token_urlsafe(36)
        user = f"uio_{db}_app"
        variable = "UIO_DB_HOST" if db == "audit" else "UIO_JOURNAL_DB_HOST"
        sources[db] = {
            "url": f"jdbc:postgresql://${{{variable}}}/{db}_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt",
            "username": user, "password": password}
        instance = docker("run", *common, "-d", "--rm", "--network-alias", hostname,
                          "--mount", f"type=bind,src={folder/db},dst=/tls,readonly",
                          "--tmpfs", "/var/lib/postgresql/data", "-e", "POSTGRES_PASSWORD",
                          "-e", "POSTGRES_DB=" + db + "_db", "-e", "POSTGRES_USER=" + user,
                          "--entrypoint", "sh", "postgres:17.7-alpine", "-ec",
                          "cp /tls/tls.key /tmp/db.key && chown postgres /tmp/db.key && chmod 600 /tmp/db.key && "
                          "exec docker-entrypoint.sh postgres -c ssl=on -c ssl_key_file=/tmp/db.key "
                          "-c ssl_cert_file=/tls/tls.crt", env={**os.environ, "POSTGRES_PASSWORD": password})
        cleanup(stack, "rm", "-f", instance)
        instances[db] = instance
        for _ in range(45):
            try:
                docker("exec", instance, "pg_isready", "-h", "127.0.0.1", "-U", user, "-d", db + "_db")
                break
            except subprocess.CalledProcessError:
                time.sleep(1)
        else:
            raise RuntimeError("TLS database did not start")

    bundle = {"spring": {"application": {"name": "audit-retention"}, "datasource": sources["audit"]},
              "journal": sources["suppression"], "auditKey": base64.b64encode(secrets.token_bytes(32)).decode()}
    (folder / "service" / "application.yaml").write_text(json.dumps(bundle))
    # The synthetic files are mounted read-only for UID 10001. The outer directory
    # remains private to the fixture owner and the signing key is never mounted.
    if os.name != "nt":
        (folder / "service").chmod(0o755)
        for synthetic in (folder / "service").iterdir():
            synthetic.chmod(0o644)
    base = ["run", "--rm", *common, "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "--tmpfs", "/tmp:rw,nosuid,nodev,size=256m,uid=10001,gid=10001",
            "--mount", f"type=bind,src={folder/'service'},dst=/run/uio-tls,readonly",
            "-e", "UIO_ENVIRONMENT=qa", "-e", "UIO_AUDIT_QA_ENABLED=true", "-e", "UIO_DB_HOST=" + dbs["audit"],
            "-e", "UIO_JOURNAL_DB_HOST=" + dbs["suppression"]]
    image = "uio-local-scrum76:audit"
    docker(*base, image, "--provision")
    service = docker(*base, "-d", "--health-interval=3s", image)
    cleanup(stack, "rm", "-f", service)
    for _ in range(50):
        if docker("inspect", "-f", "{{.State.Health.Status}}", service) == "healthy":
            break
        time.sleep(1)
    else:
        raise RuntimeError("QA readiness did not pass")
    for db, instance in instances.items():
        stream = docker("exec", instance, "psql", "-U", f"uio_{db}_app", "-d", db + "_db",
                        "-XAt", "-c", "select stream from ms10_head")
        if stream != db.upper():
            raise RuntimeError("Incorrect journal domain")
    # Simulate an incomplete journal in this disposable database. Repeating
    # provision may validate the existing audit head but cannot recreate the missing one.
    docker("exec", instances["suppression"], "psql", "-U", "uio_suppression_app", "-d", "suppression_db",
           "-XAt", "-c", "delete from ms10_head where stream='SUPPRESSION'")
    try:
        docker(*base, image, "--provision")
    except subprocess.CalledProcessError as failure:
        if "Journal unavailable" not in failure.stderr:
            raise
    else:
        raise RuntimeError("Provision recreated a missing journal head")
    try:
        docker("exec", service, "java", "-cp", "/app/lib/*", "ec.uio.audit.runtime.Readiness")
    except subprocess.CalledProcessError as failure:
        if "Not ready" not in failure.stderr and "timed out" not in failure.stderr:
            raise
    else:
        raise RuntimeError("Readiness succeeded without an independent journal")
    print("PASS private QA image with two TLS databases, independent heads and refusal to recreate a missing head and loss of readiness")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="uio-audit-qa-") as temporary, ExitStack() as resources:
        exercise(Path(temporary).resolve(), resources)
