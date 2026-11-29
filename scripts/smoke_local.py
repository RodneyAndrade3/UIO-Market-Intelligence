"""Exercise local infrastructure; use test_studies.py for the authenticated study flow."""
import argparse
import base64
import json
import os
from pathlib import Path
import re
import subprocess
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote
from urllib.request import Request, urlopen
import uuid

ROOT = Path(__file__).resolve().parents[1]


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def compose(*args, data=None, env=None, check=True, timeout=120):
    result = subprocess.run(
        ["docker", "compose", *args], cwd=ROOT, input=data,
        text=True, encoding="utf-8", capture_output=True,
        env=env, timeout=timeout,
    )
    if check and result.returncode:
        # Do not print commands/env/config, which may contain local credentials.
        raise RuntimeError(f"Docker Compose operation failed: {result.stderr[-1500:]}")
    return result


def http(url, method="GET", body=None, headers=None):
    payload = None if body is None else json.dumps(body).encode()
    request = Request(url, data=payload, method=method, headers=headers or {})
    with urlopen(request, timeout=10) as response:
        return response.status, response.read().decode()


def wait_status(url, expected, timeout=60):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            status, _ = http(url)
        except HTTPError as error:
            status = error.code
        except (URLError, TimeoutError, ConnectionError):
            status = None
        if status == expected:
            return
        time.sleep(2)
    raise RuntimeError(f"Expected HTTP {expected} from {url}")


def sql(service, query):
    return compose(
        "exec", "-T", service, "sh", "-c",
        'PGPASSWORD="$POSTGRES_PASSWORD" exec psql -h 127.0.0.1 '
        '-U "$POSTGRES_USER" -d "$POSTGRES_DB" -v ON_ERROR_STOP=1 -At',
        data=query + "\n",
    ).stdout.strip()


def database_checks(values):
    for service, schema, other_user, other_password in (
        ("accounts-db", "accounts", "STUDIES_DB_USER", "STUDIES_DB_PASSWORD"),
        ("studies-db", "studies", "ACCOUNTS_DB_USER", "ACCOUNTS_DB_PASSWORD"),
    ):
        require(sql(service, "SELECT count(*) FROM public.flyway_schema_history "
                    "WHERE version='1' AND success;") == "1", f"Migration missing: {service}")
        require(sql(service, f"SELECT count(*) FROM information_schema.schemata "
                    f"WHERE schema_name='{schema}';") == "1", f"Owned schema missing: {service}")
        require(sql(service, "SELECT count(*) FROM local_fixtures.bootstrap "
                    "WHERE synthetic AND label LIKE 'SYNTHETIC%';") != "0", f"Synthetic fixture missing: {service}")
        denied = compose(
            "exec", "-T", "-e", "PGPASSWORD", service, "psql", "-h", service,
            "-U", values[other_user], "-d", f"{schema}_db", "-c", "SELECT 1;",
            env={**os.environ, "PGPASSWORD": values[other_password]}, check=False,
        )
        require(denied.returncode != 0 and "authentication failed" in denied.stderr,
                f"Cross-service credentials were not rejected: {service}")
    print("PASS owned schemas, Flyway history, synthetic fixtures and credential isolation")


def kafka_check():
    topic = "uio.local.smoke." + uuid.uuid4().hex
    kafka = ("exec", "-T", "kafka")
    common = ("--bootstrap-server", "kafka:29092", "--topic", topic)
    compose(*kafka, "/opt/kafka/bin/kafka-topics.sh", *common, "--create",
            "--partitions", "1", "--replication-factor", "1")
    try:
        compose(*kafka, "/opt/kafka/bin/kafka-console-producer.sh", *common,
                data="SYNTHETIC local infrastructure probe\n")
        result = compose(*kafka, "/opt/kafka/bin/kafka-console-consumer.sh", *common,
                         "--from-beginning", "--max-messages", "1", "--timeout-ms", "30000")
        require("SYNTHETIC local infrastructure probe" in result.stdout, "Kafka round trip failed")
    finally:
        compose(*kafka, "/opt/kafka/bin/kafka-topics.sh", *common, "--delete")
    print("PASS Kafka produce/consume round trip")


def rabbitmq_check(values):
    token = base64.b64encode(
        f"{values['RABBITMQ_USER']}:{values['RABBITMQ_PASSWORD']}".encode()
    ).decode()
    headers = {"Authorization": f"Basic {token}", "Content-Type": "application/json"}
    base = "http://127.0.0.1:15672/api"
    vhost = quote("uio-local", safe="")
    queue = "uio.local.smoke." + uuid.uuid4().hex
    queue_url = f"{base}/queues/{vhost}/{queue}"
    http(queue_url, "PUT", {"durable": False, "auto_delete": False, "arguments": {}}, headers)
    try:
        _, response = http(f"{base}/exchanges/{vhost}/amq.default/publish", "POST", {
            "properties": {}, "routing_key": queue,
            "payload": "SYNTHETIC local infrastructure probe", "payload_encoding": "string",
        }, headers)
        require(json.loads(response)["routed"], "RabbitMQ did not route the probe")
        _, response = http(queue_url + "/get", "POST", {
            "count": 1, "ackmode": "ack_requeue_false", "encoding": "auto",
        }, headers)
        messages = json.loads(response)
        require(len(messages) == 1 and messages[0]["payload"] == "SYNTHETIC local infrastructure probe",
                "RabbitMQ round trip failed")
    finally:
        http(queue_url, "DELETE", headers=headers)
    print("PASS RabbitMQ publish/get round trip")


def persistence_check(values):
    marker = str(uuid.uuid4())
    try:
        for db in ("accounts-db", "studies-db"):
            sql(db, f"INSERT INTO local_fixtures.bootstrap VALUES ('{marker}', "
                    "'SYNTHETIC persistence probe', true);")
        compose("up", "-d", "--force-recreate", "--wait", "--wait-timeout", "180",
                "accounts-db", "studies-db", "accounts-access", "studies", timeout=240)
        for db in ("accounts-db", "studies-db"):
            require(sql(db, f"SELECT count(*) FROM local_fixtures.bootstrap WHERE id='{marker}';") == "1",
                    f"Volume persistence failed: {db}")
        database_checks(values)
    finally:
        for db in ("accounts-db", "studies-db"):
            sql(db, f"DELETE FROM local_fixtures.bootstrap WHERE id='{marker}';")
    print("PASS database volumes and idempotent migration startup after container recreation")


def recovery_check():
    try:
        compose("stop", "accounts-db")
        wait_status("http://127.0.0.1:8080/actuator/health/readiness", 503)
        wait_status("http://127.0.0.1:8080/actuator/health/liveness", 200)
        wait_status("http://127.0.0.1:8081/actuator/health/readiness", 200)
    finally:
        compose("up", "-d", "--wait", "accounts-db")
        wait_status("http://127.0.0.1:8080/actuator/health/readiness", 200)
    print("PASS database outage affects only owner readiness; liveness and Studies stay UP; owner recovers")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check-persistence", action="store_true", help="Recreate the two database and application containers")
    parser.add_argument("--check-recovery", action="store_true", help="Briefly stop and restart accounts-db")
    options = parser.parse_args()
    values = dict(line.split("=", 1) for line in (ROOT / ".env").read_text().splitlines()
                  if line and not line.startswith("#"))
    for port in (8080, 8081):
        for probe in ("readiness", "liveness"):
            wait_status(f"http://127.0.0.1:{port}/actuator/health/{probe}", 200)
        expected = 401 if port == 8080 else 404
        wait_status(f"http://127.0.0.1:{port}/api/studies", expected)
        wait_status(f"http://127.0.0.1:{port}/login", expected)
    wait_status("http://127.0.0.1:8080/api/v1/studies", 401)
    print("PASS service health probes and unauthenticated facade rejection")
    database_checks(values)
    kafka_check()
    rabbitmq_check(values)
    wait_status("http://127.0.0.1:5678/healthz/readiness", 200)
    _, html = http("http://127.0.0.1:3000/")
    require("UIO Market Intelligence" in html, "Web shell missing")
    assets = re.findall(r'(?:src|href)="(/assets/[^\"]+)"', html)
    require(bool(assets), "Web build has no assets")
    for asset in assets:
        wait_status("http://127.0.0.1:3000" + asset, 200)
    print("PASS n8n readiness and web production assets")
    if options.check_persistence:
        persistence_check(values)
    if options.check_recovery:
        recovery_check()
    print("Local infrastructure verified. Authenticated study flow uses test_studies.py; n8n delivery remains pending.")


if __name__ == "__main__":
    main()
