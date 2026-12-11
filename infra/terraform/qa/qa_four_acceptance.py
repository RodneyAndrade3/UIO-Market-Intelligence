"""Run synthetic acceptance for the opt-in, four-service private AWS QA release."""
import argparse
import base64
import json
import math
import os
from pathlib import Path
import re
import subprocess
from uuid import UUID
import xml.etree.ElementTree as ET
import zlib

from qa_acceptance import (AcceptanceError, checked_fixture, host_test, hosts, read_object, require, sign_in)
from qa_four_api_acceptance import EVIDENCE, GEOGRAPHY, GATEWAY, LOAD_ENDPOINTS, LOAD_MAX_P95, LOAD_RATE, LOAD_SECONDS, LOAD_WORKERS

BASE_OWNERS = (GATEWAY, "studies")
OWNERS = (*BASE_OWNERS, GEOGRAPHY, EVIDENCE)
MANIFEST = "qa/ec2/expansion/accepted-runtime.json"
BASELINE = "qa/ec2/releases/accepted-runtime.json"
STAGES = ("release", "synthetic_fixture", "backend_preflight", "authenticated_e2e", "storage", "bounded_load")
COUNT_FIELDS = {
    GEOGRAPHY: ("discovery", "receipt", "publication_item", "establishment", "matching_postgis_effect"),
    EVIDENCE: ("verified_establishment", "csv_batch", "csv_price_row", "confirmed_publication"),
}


def checked_outsider(source, fixture):
    require(bool(source), "qa_four_fixture_not_configured")
    document = json.loads(source)
    require(isinstance(document, dict) and set(document) == {"allow_synthetic_writes", "study_id", "outsider"}
            and document["allow_synthetic_writes"] is True and str(UUID(document["study_id"])) == fixture["study_id"],
            "approved_synthetic_writes_required")
    outsider = document["outsider"]
    require(isinstance(outsider, dict) and set(outsider) == {"email", "password", "subject", "account_id"}
            and all(isinstance(outsider[k], str) and outsider[k].strip() for k in outsider), "outsider_fixture_fields")
    for field in ("account_id", "subject"):
        outsider[field] = str(UUID(outsider[field]))
    require(outsider["email"].casefold() != fixture["email"].casefold()
            and outsider["subject"] != fixture["subject"]
            and outsider["account_id"] != fixture["account_id"], "distinct_synthetic_owners_required")
    return {**outsider, "publishable_key": fixture["publishable_key"]}


def release(source):
    account = os.environ["UIO_QA_ACCOUNT_ID"]
    bucket = os.environ["UIO_QA_RELEASE_BUCKET"]
    require(re.fullmatch(r"\d{12}", account) and re.fullmatch(r"[0-9a-f]{40}", source)
            and re.fullmatch(r"uio-qa-recovery-[a-z0-9-]+", bucket)
            and os.environ["UIO_QA_EXPANSION_MANIFEST_KEY"] == MANIFEST
            and os.environ["UIO_QA_RELEASE_MANIFEST_KEY"] == BASELINE
            and os.environ["GITHUB_REF"] == "refs/heads/qa" and os.environ["GITHUB_SHA"] == source,
            "approved_four_service_qa_required")
    baseline = read_object(bucket, BASELINE, account)
    accepted = read_object(bucket, MANIFEST, account)
    require(all(doc["environment"] == "qa" and doc["expected_account_id"] == account for doc in (baseline, accepted))
            and accepted["source_commit"] == source and baseline["enable_application_release"] is True
            and baseline.get("enable_qa_four_service_gateway") is True
            and set(baseline["app_digests"]) == set(BASE_OWNERS)
            and set(accepted["app_digests"]) == set(OWNERS)
            and all(baseline["app_digests"][owner] == accepted["app_digests"][owner] for owner in BASE_OWNERS),
            "accepted_four_service_release_mismatch")
    return account, accepted["app_digests"], baseline["qa_auth"]["issuer"]


def host_source():
    here = Path(__file__).resolve()
    files = {"qa_api_acceptance": here.with_name("qa_api_acceptance.py"),
             "load_workload": here.parents[3] / "scripts" / "load_workload.py",
             "__main__": here.with_name("qa_four_api_acceptance.py")}
    # Reuse the encrypted single-file transport. All packed code is from the verified checkout.
    packed = base64.b64encode(zlib.compress(json.dumps({k: p.read_text(encoding="utf-8")
                                                      for k, p in files.items()}).encode()))
    return (b"import base64,json,sys,types,zlib\n"
            + b"files=json.loads(zlib.decompress(base64.b64decode(" + repr(packed).encode() + b")))\n"
            + b"for name,code in files.items():\n"
              b"    module = sys.modules['__main__'] if name == '__main__' else types.ModuleType(name)\n"
              b"    sys.modules[name] = module\n"
              b"    exec(compile(code, name + '.py', 'exec'), vars(module))\n")


def private_acceptance(instances, digests, remote_source, phase, owner, **document):
    return host_test(instances[owner], phase, {"phase": phase, "owner": owner, "digest": digests[owner], **document},
                     host_source=remote_source, execution_timeout=150 if phase in ("four_api", "four_load") else 75)


def checked_load(load):
    integer_fields = ("targetRequestsPerSecond", "maximumRequests", "plannedSeconds", "actualRequests",
                      "maximumConcurrency", "unexpectedErrors", "maxP95SecondsPerOperation")
    require(set(load) == {*integer_fields, "elapsedSeconds", "operations", "passed"}
            and all(type(load[k]) is int and load[k] >= 0 for k in integer_fields)
            and type(load["elapsedSeconds"]) in (int, float) and math.isfinite(load["elapsedSeconds"])
            and type(load["passed"]) is bool and set(load["operations"]) == set(LOAD_ENDPOINTS), "load_evidence_shape")
    for metrics in load["operations"].values():
        require(set(metrics) == {"requests", "p50Seconds", "p95Seconds", "maximumSeconds", "unexpectedErrors"}
                and all(type(metrics[k]) is int and metrics[k] >= 0 for k in ("requests", "unexpectedErrors"))
                and all(metrics[k] is None or (type(metrics[k]) in (int, float) and math.isfinite(metrics[k])
                                                and metrics[k] >= 0)
                        for k in ("p50Seconds", "p95Seconds", "maximumSeconds")), "load_operation_evidence_shape")
    return load


def within_load_limits(load):
    return (load["passed"] and load["actualRequests"] == load["maximumRequests"] == LOAD_RATE * LOAD_SECONDS
            and load["targetRequestsPerSecond"] == LOAD_RATE and load["plannedSeconds"] == LOAD_SECONDS
            and load["maximumConcurrency"] == LOAD_WORKERS and load["maxP95SecondsPerOperation"] == LOAD_MAX_P95
            and load["unexpectedErrors"] == 0 and all(
                row["requests"] == LOAD_RATE * LOAD_SECONDS // len(LOAD_ENDPOINTS) and row["unexpectedErrors"] == 0
                and row["p95Seconds"] is not None and row["p95Seconds"] <= LOAD_MAX_P95
                for row in load["operations"].values()))


def write_reports(folder, report):
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "qa-four-acceptance.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    suite = ET.Element("testsuite", name="qa.four-owners", tests=str(len(STAGES)))
    failures = skipped = 0
    for stage in STAGES:
        case = ET.SubElement(suite, "testcase", classname="qa.four-owners", name=stage)
        state = report["steps"].get(stage)
        if state == "failed":
            ET.SubElement(case, "failure", message=report["error"])
            failures += 1
        elif state != "passed":
            ET.SubElement(case, "skipped")
            skipped += 1
    suite.set("failures", str(failures))
    suite.set("skipped", str(skipped))
    ET.ElementTree(suite).write(folder / "qa-four-acceptance-junit.xml", encoding="utf-8", xml_declaration=True)


def verify(source, fixture_input, foreign_input):
    report = {"status": "failed", "environment": "qa", "components": list(OWNERS), "steps": {},
              "new_studies_requested": 0, "external_sources_requested": 0, "model_dispatch_requested": 0}
    stage = "release"
    try:
        account, digests, issuer = release(source)
        instances = hosts(account, digests, owners=OWNERS)
        remote = host_source()
        report["source_commit"] = source
        report["steps"][stage] = "passed"

        stage = "synthetic_fixture"
        require(bool(fixture_input), "test_fixture_not_configured")
        fixture = checked_fixture(fixture_input)
        outsider = checked_outsider(foreign_input, fixture)
        study = {k: fixture[k] for k in ("account_id", "study_id", "idempotency_key", "request")}
        proof = host_test(instances["studies"], "proof", {"phase": "proof", "digest": digests["studies"], "fixture": study})
        require(proof.get("database") == {"receipts": 1, "events": 1}, "existing_synthetic_fixture_required")
        owner_token = sign_in(issuer, fixture)
        outsider_token = sign_in(issuer, outsider)
        report["steps"][stage] = "passed"

        stage = "backend_preflight"
        for owner in COUNT_FIELDS:
            outcome = private_acceptance(instances, digests, remote, "precheck", owner)
            require(outcome == {"ready": True}, "private_backend_not_ready")
        report["steps"][stage] = "passed"

        stage = "authenticated_e2e"
        scope = {"study_id": study["study_id"], "account_id": study["account_id"], "commit": source}
        resources = private_acceptance(instances, digests, remote, "four_api", GATEWAY, issuer=issuer, **scope,
                                       token=owner_token, outsider_id=outsider["account_id"], outsider_token=outsider_token)
        require(set(resources) == {"discovery_id", "csv_item_id", "receipt_id", "establishment_id"},
                "private_api_proof_shape")
        resources = {field: str(UUID(value)) for field, value in resources.items()}
        report["checks"] = {"private_https": True, "synthetic_discovery_and_replay": True, "manual_verified": True,
                            "csv_confirmed_and_replayed": True, "publication_receipt_replayed": True,
                            "separate_authenticated_owner_denied": True}
        report["steps"][stage] = "passed"

        stage = "storage"
        report["storage_counts"] = {}
        for owner, counters in COUNT_FIELDS.items():
            counts = private_acceptance(instances, digests, remote, "storage", owner, **scope, resource_ids=resources)
            require(counts == dict.fromkeys(counters, 1), "exactly_one_durable_effect_required")
            report["storage_counts"][owner] = dict.fromkeys(counters, 1)
        report["steps"][stage] = "passed"

        stage = "bounded_load"
        report["load"] = checked_load(private_acceptance(instances, digests, remote, "four_load", GATEWAY,
                                                        **scope, issuer=issuer, token=owner_token, resource_ids=resources))
        require(within_load_limits(report["load"]), "four_service_load_thresholds_failed")
        report["steps"][stage] = "passed"
        report["status"] = "passed"
    except (AcceptanceError, AttributeError, KeyError, ValueError, TypeError, OSError, subprocess.SubprocessError) as error:
        report["steps"][stage] = "failed"
        report["error"] = (str(error) if type(error) is AcceptanceError and re.fullmatch(r"[a-z_]{3,55}", str(error))
                           else type(error).__name__)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--source-commit", default=os.environ.get("GITHUB_SHA", ""))
    args = parser.parse_args()
    report = verify(args.source_commit, os.environ.pop("UIO_QA_ACCEPTANCE_FIXTURE", ""),
                    os.environ.pop("UIO_QA_FOUR_SERVICE_FIXTURE", ""))
    write_reports(args.output, report)
    print(f'Four-service private QA acceptance {report["status"]}. See sanitized JSON and JUnit.')
    return 0 if report["status"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())

