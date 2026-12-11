"""Verify authenticated API acceptance against the existing AWS QA release."""
import argparse
import base64
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import urllib.request
from uuid import UUID, uuid4
import xml.etree.ElementTree as ET

OWNERS = ("accounts-access", "studies")
REGION = "us-east-1"
REPORT_NAMES = ("release", "fixture_integrity", "authenticated_e2e", "bounded_load")
HOST_SOURCE = Path(__file__).with_name("qa_api_acceptance.py")


class AcceptanceError(Exception):
    pass


def require(condition, stage):
    if not condition:
        raise AcceptanceError(stage)


def command(args, payload=None, timeout=20):
    return subprocess.run(args, input=payload, capture_output=True, timeout=timeout, check=True).stdout


def aws(*args):
    result = command([os.environ.get("UIO_QA_AWS_CLI", "aws"), *args, "--profile", "default", "--region", REGION,
                      "--output", "json", "--no-cli-pager", "--cli-connect-timeout", "6", "--cli-read-timeout", "15"],
                     timeout=25)
    return json.loads(result) if result.strip() else {}


def read_object(bucket, key, account):
    # The accepted runtime has private references. Keep it outside the evidence directory.
    with tempfile.TemporaryDirectory(prefix="uio-qa-release-") as folder:
        path = Path(folder) / "release.json"
        aws("s3api", "get-object", "--bucket", bucket, "--key", key, "--expected-bucket-owner", account, str(path))
        return json.loads(path.read_text(encoding="utf-8"))


def hosts(account, releases, owners=OWNERS):
    identity = aws("sts", "get-caller-identity")
    require(identity["Account"] == account and identity["Arn"].startswith(f"arn:aws:sts::{account}:assumed-role/voclabs/"),
            "qa_account_binding")
    info = {}
    for owner in owners:
        result = aws("ec2", "describe-instances", "--filters", f"Name=tag:Service,Values={owner}",
                     "Name=tag:Project,Values=UIO-Market-Intelligence", "Name=tag:Environment,Values=qa",
                     "Name=instance-state-name,Values=running")
        matches = [i for r in result["Reservations"] if r["OwnerId"] == account for i in r["Instances"]]
        require(len(matches) == 1 and not matches[0].get("PublicIpAddress") and
                re.fullmatch(r"i-[a-f0-9]{17}", matches[0].get("InstanceId", "")) and
                re.fullmatch(r"sha256:[a-f0-9]{64}", releases.get(owner, "")), "private_host_binding")
        info[owner] = matches[0]["InstanceId"]
    return info


def checked_fixture(text):
    fixture = json.loads(text)
    require(set(fixture) == {"email", "password", "subject", "publishable_key", "account_id", "study_id",
                             "idempotency_key", "request"}, "test_fixture_keys")
    for name in ("subject", "account_id", "study_id", "idempotency_key"):
        fixture[name] = str(UUID(fixture[name]))
    require(all(isinstance(fixture[k], str) and fixture[k].strip() for k in ("email", "password", "publishable_key")),
            "test_identity_fields")
    key = fixture["publishable_key"]
    require(bool(re.fullmatch(r"sb_publishable_[A-Za-z0-9_-]+", key)), "supabase_publishable_key_required")
    payload = fixture["request"]
    fields = ("businessIdea", "objective", "geographicReference", "proposedAudience")
    require(set(payload) == {*fields, "geographicVersion"}
            and all(isinstance(payload[k], str) for k in fields)
            and payload["geographicReference"] == "synthetic:quito-pilot" and payload["geographicVersion"] == 1,
            "synthetic_scope_required")
    return fixture


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def sign_in(issuer, fixture):
    require(re.fullmatch(r"https://[a-z0-9]{20}\.supabase\.co/auth/v1", issuer), "qa_supabase_issuer")
    req = urllib.request.Request(issuer + "/token?grant_type=password",
             headers={"apikey": fixture["publishable_key"], "Content-Type": "application/json"},
             data=json.dumps({k: fixture[k] for k in ("email", "password")}).encode())
    with urllib.request.build_opener(NoRedirect()).open(req, timeout=15) as response:
        session = json.load(response)
    user = session["user"]
    require(user.get("id") == fixture["subject"] and bool(user.get("email_confirmed_at")) and
            re.fullmatch(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", session.get("access_token", "")),
            "approved_identity_binding")
    return session["access_token"]


def ssm(instance, commands, label, execution_timeout):
    body = {"commands": commands, "executionTimeout": [str(execution_timeout)]}
    with tempfile.TemporaryDirectory(prefix="uio-qa-command-") as folder:
        config = Path(folder) / "parameters.json"
        config.write_text(json.dumps(body), encoding="utf-8")
        started = aws("ssm", "send-command", "--instance-ids", instance, "--document-name", "AWS-RunShellScript",
                      "--comment", "UIO private QA verification " + label, "--timeout-seconds", str(execution_timeout),
                      "--parameters", "file://" + str(config))
    command_id = str(UUID(started["Command"]["CommandId"]))
    deadline = time.monotonic() + execution_timeout + 30
    while time.monotonic() < deadline:
        try:
            status = aws("ssm", "get-command-invocation", "--command-id", command_id, "--instance-id", instance)
        except subprocess.CalledProcessError as err:
            if b"InvocationDoesNotExist" not in err.stderr:
                raise
        else:
            state = status.get("Status")
            if state not in ("Pending", "InProgress", "Delayed"):
                content = status.get("StandardOutputContent", "").strip()
                if state == "Success":
                    return content
                code = "ssm_" + label + "_failed"
                try:
                    detail = json.loads(content).get("error", "")
                    if re.fullmatch(r"[A-Za-z_]{3,45}", detail):
                        code = detail
                except (ValueError, TypeError, AttributeError):
                    pass
                raise AcceptanceError(code)
        time.sleep(3)
    raise AcceptanceError("ssm_" + label + "_timeout")


def host_test(instance, phase, document, *, host_source=None, execution_timeout=None):
    # The temporary key has a single recipient. SSM parameters contain only the script and ciphertext.
    base = "/run/uio-qa-verification-" + uuid4().hex
    remove = f"rm -f -- {base}/key.pem {base}/cert.pem {base}/probe.py; rmdir -- {base}"
    started = completed = False
    try:
        started = True
        pem = ssm(instance, ["set -eu", "umask 077", f"mkdir -m 700 {base}", f"trap '{remove}' EXIT",
                  "openssl req -x509 -newkey rsa:2048 -nodes -sha256 -days 1 -subj /CN=uio-qa-verification "
                  f"-keyout {base}/key.pem -out {base}/cert.pem >/dev/null 2>&1",
                  f"cat {base}/cert.pem", "trap - EXIT"], "key", 45)
        require(bool(re.fullmatch(r"-----BEGIN CERTIFICATE-----\s+[A-Za-z0-9+/=\r\n]+-----END CERTIFICATE-----", pem)),
                "ssm_public_certificate")
        with tempfile.TemporaryDirectory(prefix="uio-qa-public-") as temp:
            cert = Path(temp) / "cert.pem"
            cert.write_text(pem + "\n", encoding="ascii")
            ciphertext = base64.b64encode(command([os.environ.get("UIO_QA_OPENSSL", "openssl"), "cms", "-encrypt",
                "-aes256", "-binary", "-outform", "DER", str(cert)], json.dumps(document).encode())).decode()
        source = base64.b64encode(HOST_SOURCE.read_bytes() if host_source is None else host_source).decode()
        chunks = " ".join("'" + source[idx:idx+1200] + "'" for idx in range(0, len(source), 1200))
        out = ssm(instance, ["set -eu", "umask 077", f"trap '{remove}' EXIT",
                            f"printf '%s' {chunks} | base64 --decode > {base}/probe.py",
                            f"printf '%s' '{ciphertext}' | base64 --decode | openssl cms -decrypt -inform DER -binary "
                            f"-recip {base}/cert.pem -inkey {base}/key.pem | python3 {base}/probe.py"], phase,
                  execution_timeout if execution_timeout is not None else (160 if phase == "api" else 60))
        completed = True
        return json.loads(out)
    finally:
        if started and not completed:
            try:
                ssm(instance, [f"if [ -d {base} ]; then {remove}; fi"], "cleanup", 35)
            except (AcceptanceError, OSError, ValueError, subprocess.SubprocessError):
                pass


def write_reports(folder, result):
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "qa-acceptance.json").write_text(json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    suite = ET.Element("testsuite", name="qa.private-api", tests=str(len(REPORT_NAMES)))
    errors = skipped = 0
    for stage in REPORT_NAMES:
        case = ET.SubElement(suite, "testcase", classname="qa.private-api", name=stage)
        if result["steps"].get(stage) == "failed":
            errors += 1
            ET.SubElement(case, "failure", message=result.get("error", "acceptance_failed"))
        elif result["steps"].get(stage) != "passed":
            skipped += 1
            ET.SubElement(case, "skipped")
    suite.set("failures", str(errors))
    suite.set("skipped", str(skipped))
    ET.ElementTree(suite).write(folder / "qa-acceptance-junit.xml", encoding="utf-8", xml_declaration=True)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--output", type=Path, required=True)
    p.add_argument("--source-commit", default=os.environ.get("GITHUB_SHA", ""))
    args = p.parse_args()
    result = {"status": "failed", "scope": "authenticated QA private API; MS-01 and MS-02",
              "steps": {}, "new_studies_requested": 0}
    stage = "release"
    fixture_input = os.environ.pop("UIO_QA_ACCEPTANCE_FIXTURE", "")
    try:
        account = os.environ["UIO_QA_ACCOUNT_ID"]
        bucket = os.environ["UIO_QA_RELEASE_BUCKET"]
        key = os.environ["UIO_QA_RELEASE_MANIFEST_KEY"]
        source = args.source_commit
        require(re.fullmatch(r"\d{12}", account) and re.fullmatch(r"[0-9a-f]{40}", source)
                and re.fullmatch(r"uio-qa-recovery-[a-z0-9-]+", bucket)
                and key == "qa/ec2/releases/accepted-runtime.json", "approved_qa_release_required")
        if os.environ.get("GITHUB_ACTIONS") == "true":
            require(os.environ.get("GITHUB_REF") == "refs/heads/qa", "qa_branch_required")
        accepted = read_object(bucket, key, account)
        recorded = read_object(bucket, f"qa/ec2/releases/{source}.json", account)
        require(recorded == accepted and accepted.get("environment") == "qa"
                and accepted.get("expected_account_id") == account and accepted.get("enable_application_release") is True,
                "accepted_manifest_mismatch")
        digests = accepted["app_digests"]
        instances = hosts(account, digests)
        result["source_commit"] = source
        result["steps"][stage] = "passed"
        stage = "fixture_integrity"
        require(bool(fixture_input), "test_fixture_not_configured")
        fixture = checked_fixture(fixture_input)
        study = {k: fixture[k] for k in ("account_id", "study_id", "idempotency_key", "request")}
        issuer = accepted["qa_auth"]["issuer"]
        token = sign_in(issuer, fixture)
        database = host_test(instances["studies"], "proof", {"phase": "proof", "digest": digests["studies"], "fixture": study})
        require(database.get("database") == {"receipts": 1, "events": 1}, "existing_synthetic_fixture_required")
        result["database"] = database["database"]
        result["steps"][stage] = "passed"
        stage = "authenticated_e2e"
        outcome = host_test(instances["accounts-access"], "api", {"phase": "api", "digest": digests["accounts-access"],
                            "fixture": study, "issuer": issuer, "token": token})
        cases = outcome["api"]
        require(cases == {"anonymous_account": 401, "authenticated_account": 200, "study_replay": 200,
                           "study_conflict": 409, "private_tls_hostname_verified": True}, "authenticated_e2e_failed")
        result["api"] = cases
        result["steps"][stage] = "passed"
        stage = "bounded_load"
        metrics = outcome["load"]
        allowed = {"target_requests_per_second", "duration_seconds", "elapsed_seconds", "max_in_flight",
                   "maximum_requests", "scheduled", "sent", "status_counts", "unexpected_errors", "p95_seconds", "passed"}
        counters = ("target_requests_per_second", "duration_seconds", "max_in_flight",
                    "maximum_requests", "scheduled", "sent", "unexpected_errors")
        samples = metrics["status_counts"]
        require(set(metrics) == allowed and all(type(metrics[k]) is int and metrics[k] >= 0 for k in counters)
                and type(metrics["elapsed_seconds"]) in (int, float)
                and (metrics["p95_seconds"] is None or type(metrics["p95_seconds"]) in (int, float))
                and type(metrics["passed"]) is bool and isinstance(samples, dict)
                and all(re.fullmatch(r"[1-5][0-9]{2}|in_flight_limit|unexpected_owner|transport_or_response_error", k)
                        and type(v) is int and v > 0 for k, v in samples.items()),
                "load_evidence_shape")
        result["load"] = metrics
        require(metrics["passed"] is True and metrics["sent"] == 500 and metrics["p95_seconds"] <= 2
                and metrics["unexpected_errors"] < 5, "bounded_load_failed")
        result["steps"][stage] = "passed"
        result["status"] = "passed"
    except (AcceptanceError, KeyError, ValueError, TypeError, OSError, subprocess.SubprocessError) as err:
        result["steps"][stage] = "failed"
        result["error"] = str(err) if type(err) is AcceptanceError and re.fullmatch(r"[a-zA-Z_]{3,55}", str(err)) else type(err).__name__
    write_reports(args.output, result)
    print(f'QA private API acceptance {result["status"]}. See sanitized JSON and JUnit.')
    if result["status"] != "passed":
        sys.exit(1)


if __name__ == "__main__":
    main()
