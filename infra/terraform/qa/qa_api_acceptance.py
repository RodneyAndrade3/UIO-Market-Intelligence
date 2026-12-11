"""Run the bounded QA API verification on an existing private application host."""
import base64
import http.client
import json
import math
import os
from pathlib import Path
import re
import socket
import ssl
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from uuid import UUID

DURATION = 100
RATE = 5
MAX_IN_FLIGHT = 5
MAX_REQUESTS = DURATION * RATE
ACCOUNT_PATH = "/api/v1/account"
STUDY_PATH = "/api/v1/studies"
POSTGRES_PROBE = "postgres@sha256:bb377b7239d2774ac8cc76f481596ce96c5a6b5e9d141f6d0a0ee371a6e7c0f2"


def require(condition, code):
    if not condition:
        raise ValueError(code)


def run(command, payload=None):
    return subprocess.run(command, input=payload, capture_output=True, check=True, timeout=35).stdout


def pinned_bundle(owner, config, digest, *, required_env=None):
    require(config["owner"] == owner and re.fullmatch(r"sha256:[a-f0-9]{64}", digest), "host_binding")
    container, = json.loads(run(["docker", "inspect", "uio-qa"]))
    require(container["Config"]["Image"].endswith("@" + digest) and
            container["State"]["Health"]["Status"] == "healthy", "release_not_healthy")
    if required_env is not None:
        settings = container["Config"]["Env"]
        for name, value in required_env.items():
            require([line for line in settings if line.startswith(name + "=")] == [name + "=" + value],
                    "provider_synthetic_mode_required")
    bundle = json.loads(run(["aws", "secretsmanager", "get-secret-value", "--secret-id", config["secret_arn"],
                             "--version-id", config["secret_version"], "--region", "us-east-1", "--output", "json",
                             "--no-cli-pager"]))
    require((bundle["ARN"], bundle["VersionId"]) == (config["secret_arn"], config["secret_version"]), "bundle_binding")
    return json.loads(bundle["SecretString"])


def database_proof(config, bundle, fixture):
    account, key, study = (str(UUID(fixture[field])) for field in ("account_id", "idempotency_key", "study_id"))
    encoded = base64.b64encode(json.dumps(fixture["request"]).encode()).decode("ascii")
    sql = f"""BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '6s';
WITH approved(request) AS (SELECT convert_from(decode('{encoded}', 'base64'), 'UTF8')::jsonb)
SELECT json_build_object('receipts',count(*),'events',(
 SELECT count(*) FROM studies.outbox WHERE environment='qa' AND aggregate_id='{study}'))
 FROM studies.idempotency_receipt r JOIN studies.study s ON s.id=r.study_id CROSS JOIN approved a
 WHERE r.study_id='{study}' AND r.idempotency_key='{key}' AND r.owner_account_id='{account}'
 AND r.operation='CreateStudy:v1' AND s.owner_account_id='{account}' AND s.synthetic
 AND s.business_idea=a.request->>'businessIdea' AND s.objective=a.request->>'objective'
 AND s.geographic_reference=a.request->>'geographicReference' AND s.geographic_version=(a.request->>'geographicVersion')::integer
 AND s.proposed_audience=a.request->>'proposedAudience';
COMMIT;
"""
    result = read_database(config, bundle, "studies_db", sql)
    require(result == {"receipts": 1, "events": 1}, "synthetic_study_receipt_missing")
    return result


def read_database(config, bundle, database_name, sql):
    database = json.loads(bundle["application"])["spring"]["datasource"]
    # The existing QA validation image is local; the probe never pulls an image.
    try:
        run(["docker", "image", "inspect", POSTGRES_PROBE])
    except subprocess.CalledProcessError:
        raise ValueError("postgres_probe_image_missing") from None
    with tempfile.TemporaryDirectory(prefix="uio-qa-read-", dir="/run") as tmp:
        path = Path(tmp)
        os.chown(path, 0, 10001)
        os.chmod(path, 0o750)
        values = (config["db_host"], "5432", database_name, database["username"], database["password"])
        require(not any("\r" in v or "\n" in v for v in values), "postgres_probe_config")
        pgpass = ":".join(v.replace("\\", "\\\\").replace(":", "\\:") for v in values)
        (path / "pass").write_text(pgpass + "\n")
        (path / "ca").write_text(bundle["rdsCa"])
        for f in path.iterdir():
            os.chown(f, 10001, 10001)
            os.chmod(f, 0o400)
        try:
            raw = run(["docker", "run", "--rm", "--pull=never", "-i", "--read-only", "--user", "10001:10001",
                   "--cap-drop=ALL", "--security-opt=no-new-privileges", "--mount", f"type=bind,src={path},dst=/run/proof,readonly",
                   "--env", "PGHOST=" + config["db_host"], "--env", "PGDATABASE=" + database_name,
                   "--env", "PGUSER=" + database["username"], "--env", "PGPASSFILE=/run/proof/pass",
                   "--env", "PGSSLMODE=verify-full", "--env", "PGSSLROOTCERT=/run/proof/ca",
                   "--env", "PGCONNECT_TIMEOUT=6", POSTGRES_PROBE, "psql", "-XqAt", "--set=ON_ERROR_STOP=1", "--file=-"],
                      sql.encode())
        except subprocess.CalledProcessError:
            raise ValueError("postgres_read_only_failed") from None
    return json.loads(raw)


def client(hostname, ca_cert):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.load_verify_locations(cadata=ca_cert)

    class LocalHttps(http.client.HTTPSConnection):
        def connect(self):
            raw = socket.create_connection(("127.0.0.1", 8080), timeout=self.timeout)
            self.sock = context.wrap_socket(raw, server_hostname=hostname)

    def request(method, path, session=None, key=None, payload=None, *, headers=None):
        headers = dict(headers or {})
        if session:
            headers["Authorization"] = "Bearer " + session
        if key:
            headers["Idempotency-Key"] = key
        if isinstance(payload, bytes):
            headers["Content-Type"] = "text/csv"
            body = payload
        else:
            body = None if payload is None else json.dumps(payload)
            if payload is not None:
                headers["Content-Type"] = "application/json"
        connection = LocalHttps(hostname, 8080, timeout=4, context=context)
        try:
            connection.request(method, path, headers=headers, body=body)
            response = connection.getresponse()
            content = response.read(32769)
            require(len(content) <= 32768, "response_too_large")
            status = response.status
            return status, json.loads(content) if content and status in (200, 201, 202) else {}, response.getheader("Idempotency-Replayed")
        finally:
            connection.close()
    return request


def exercise(request, token, fixture):
    account_id = str(UUID(fixture["account_id"]))
    study_id = str(UUID(fixture["study_id"]))
    key = str(UUID(fixture["idempotency_key"]))
    payload = fixture["request"]
    require(set(payload) == {"businessIdea", "objective", "geographicReference", "geographicVersion", "proposedAudience"}
            and payload["geographicReference"] == "synthetic:quito-pilot" and payload["geographicVersion"] == 1,
            "synthetic_scope_required")
    anonymous, _, _ = request("GET", ACCOUNT_PATH)
    require(anonymous == 401, "anonymous_account_status")
    status, account, _ = request("GET", ACCOUNT_PATH, token)
    require(status == 200 and account.get("accountId") == account_id and "STUDY_OWNER" in account.get("roles", []),
            "authenticated_account_binding")
    replay, result, replay_header = request("POST", STUDY_PATH, token, key, payload)
    require(replay == 200 and replay_header == "true" and result.get("id") == study_id and result.get("synthetic") is True,
            "synthetic_study_replay")
    conflict, _, _ = request("POST", STUDY_PATH, token, key, {**payload, "objective": "QA conflicting synthetic replay"})
    require(conflict == 409, "synthetic_study_conflict")
    return {"anonymous_account": anonymous, "authenticated_account": status, "study_replay": replay, "study_conflict": conflict,
            "private_tls_hostname_verified": True}


def bounded_reads(request, token, account_id):
    def sample():
        begin = time.monotonic()
        try:
            status, document, _ = request("GET", ACCOUNT_PATH, token)
            passed = status == 200 and document.get("accountId") == account_id
            if not passed and status == 200:
                status = "unexpected_owner"
        except (OSError, http.client.HTTPException, ValueError):
            status, passed = "transport_or_response_error", False
        return time.monotonic() - begin, status, passed

    start = time.monotonic()
    pending = set()
    measurements = []
    attempts = 0
    with ThreadPoolExecutor(max_workers=MAX_IN_FLIGHT) as pool:
        for i in range(MAX_REQUESTS):
            time.sleep(max(0, start + i / RATE - time.monotonic()))
            complete = {future for future in pending if future.done()}
            for future in complete:
                measurements.append(future.result())
            pending.difference_update(complete)
            if sum(not success for _, _, success in measurements) >= 5 or time.monotonic() > start + DURATION:
                break
            attempts += 1
            if len(pending) >= MAX_IN_FLIGHT:
                measurements.append((0, "in_flight_limit", False))
            else:
                pending.add(pool.submit(sample))
        if attempts == MAX_REQUESTS:
            time.sleep(max(0, start + DURATION - time.monotonic()))
        measurements.extend(future.result() for future in pending)
    successful = sorted(d for d, _, passed in measurements if passed)
    p95 = successful[math.ceil(len(successful) * 0.95) - 1] if successful else None
    errors = sum(not passed for _, _, passed in measurements)
    statuses = {}
    for _, status, _ in measurements:
        statuses[str(status)] = statuses.get(str(status), 0) + 1
    return {"target_requests_per_second": RATE, "duration_seconds": DURATION,
            "elapsed_seconds": round(time.monotonic() - start, 3), "max_in_flight": MAX_IN_FLIGHT,
            "maximum_requests": MAX_REQUESTS, "scheduled": attempts,
            "sent": attempts - statuses.get("in_flight_limit", 0), "status_counts": statuses,
            "unexpected_errors": errors, "p95_seconds": None if p95 is None else round(p95, 6),
            "passed": attempts == MAX_REQUESTS and errors / MAX_REQUESTS < .01 and p95 is not None and p95 <= 2}


def main():
    data = json.load(sys.stdin)
    config = json.loads(Path("/opt/uio-qa/config.json").read_text(encoding="utf-8"))
    phase = data["phase"]
    owner = {"proof": "studies", "api": "accounts-access"}[phase]
    bundle = pinned_bundle(owner, config, data["digest"])
    if phase == "proof":
        return {"database": database_proof(config, bundle, data["fixture"])}
    document = json.loads(bundle["application"])
    issuer = document["uio"]["auth"]["issuer"]
    require(issuer == data["issuer"], "issuer_binding")
    hostname = config["hostname"]
    require(hostname == "accounts-access.uio-qa.internal", "private_hostname_binding")
    request = client(hostname, bundle["caCert"])
    cases = exercise(request, data["token"], data["fixture"])
    return {"api": cases, "load": bounded_reads(request, data["token"], data["fixture"]["account_id"])}


if __name__ == "__main__":
    try:
        print(json.dumps(main(), separators=(",", ":")))
    except (KeyError, OSError, ValueError, TypeError, subprocess.SubprocessError, http.client.HTTPException) as exc:
        code = str(exc) if type(exc) is ValueError and re.fullmatch(r"[a-z_]{3,40}", str(exc)) else type(exc).__name__
        print(json.dumps({"error": code}))
        sys.exit(1)
