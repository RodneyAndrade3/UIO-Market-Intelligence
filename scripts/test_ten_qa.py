"""Protected QA-only acceptance. Import from the release gate after validating the inventory."""
import base64
import json
import math
from pathlib import Path
import re
import sys
from uuid import UUID
import zlib

HERE = Path(__file__).resolve().parent
QA = HERE.parent / "infra/terraform/qa"
sys.path.insert(0, str(QA))
from qa_acceptance import AcceptanceError, checked_fixture, host_test, require, sign_in
from qa_four_acceptance import checked_outsider
from qa_ten_probe import DURATION, LIMIT, OPERATIONS, RATE, WORKERS

SERVICES = ("accounts-access", "studies", "geography-competition", "sources-evidence",
            "products-prices", "suppliers-quotes", "surveys", "analysis", "reports", "audit-retention")
IDS = ("study_id", "item_id", "price_id", "supplier_id", "survey_id", "report_id", "event_id")
VERSIONS = ("study_version", "control_epoch", "evidence_version", "report_version")


def checked_fixtures(env):
    try:
        owner = checked_fixture(env["UIO_QA_ACCEPTANCE_FIXTURE"])
        other = checked_outsider(env["UIO_QA_FOUR_SERVICE_FIXTURE"], owner)
        seed = json.loads(env["UIO_QA_TEN_FIXTURE"])
        require(set(seed) == {*IDS, *VERSIONS, "auditor", "environment"} and seed.pop("environment") == "qa"
                and seed["study_id"] == owner["study_id"], "approved_qa_seed")
        auditor = seed.pop("auditor")
        require(set(auditor) == {"email", "password", "subject", "account_id"}
                and all(isinstance(value, str) and value.strip() for value in auditor.values()), "audit_identity")
        auditor["publishable_key"] = owner["publishable_key"]
        users = (owner, other, auditor)
        for user in users:
            for key in ("subject", "account_id"):
                require(str(UUID(user[key])) == user[key] and UUID(user[key]).int != 0, "account_uuid")
        for field in ("email", "subject", "account_id"):
            require(len({u[field].strip().casefold() for u in users}) == 3, "distinct_principals")
        require(all(str(UUID(seed[k])) == seed[k] and UUID(seed[k]).int for k in IDS)
                and len({seed[k] for k in IDS}) == len(IDS), "ten_fixture_ids")
        require(all(type(seed[k]) is int and int(k != "evidence_version") <= seed[k] < 2**63
                    for k in VERSIONS), "ten_fixture_versions")
        return users, seed
    except (AttributeError, KeyError, TypeError, ValueError, AcceptanceError):
        raise AcceptanceError("invalid_ten_service_fixture") from None


def host_source():
    files = {"qa_api_acceptance": QA / "qa_api_acceptance.py", "load_workload": HERE / "load_workload.py",
             "__main__": HERE / "qa_ten_probe.py"}
    payload = json.dumps({name: path.read_text(encoding="utf-8") for name, path in files.items()})
    packed = base64.b64encode(zlib.compress(payload.encode(), level=9))
    return f"""import base64,json,sys,types,zlib
files=json.loads(zlib.decompress(base64.b64decode({packed!r})))
for name,code in files.items():
    module = sys.modules['__main__'] if name == '__main__' else types.ModuleType(name)
    sys.modules[name] = module
    exec(compile(code, name + '.py', 'exec'), vars(module))
""".encode()


def checked_measurements(result):
    expected = {"actualRequests": RATE * DURATION, "unexpectedErrors": 0,
                "plannedSeconds": DURATION, "targetRequestsPerSecond": RATE, "maximumConcurrency": WORKERS}
    require(result.get("passed") is True and set(result["operations"]) == set(OPERATIONS)
            and all(type(result[k]) is int and result[k] == v for k, v in expected.items()), "incomplete_load")
    summary = {}
    for op in OPERATIONS:
        row = result["operations"][op]
        latency = row["p95Seconds"]
        require(type(row["requests"]) is int and row["requests"] == RATE * DURATION // len(OPERATIONS)
                and type(row["unexpectedErrors"]) is int and row["unexpectedErrors"] == 0
                and type(latency) in (float, int) and math.isfinite(latency) and 0 <= latency <= LIMIT, "operation_load")
        summary[op] = {"requests": row["requests"], "p95Seconds": latency}
    return {**expected, "operations": summary}


def verify(instances, digests, issuer, fixtures, output, approved_sha):
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    report = {"status": "failed", "stage": "inventory"}
    try:
        require(set(instances) == set(digests) == set(SERVICES) and len(set(instances.values())) == len(SERVICES)
                and all(re.fullmatch(r"i-[a-f0-9]{17}", v) for v in instances.values())
                and all(re.fullmatch(r"sha256:[a-f0-9]{64}", v) for v in digests.values()), "ten_service_bindings")
        sha = approved_sha()
        require(re.fullmatch("[a-f0-9]{40}", sha), "private_e2e_sha")
        users, seed = fixtures
        report["stage"] = "authentication"
        tokens = [sign_in(issuer, user) for user in users]
        require(len(set(tokens)) == 3, "distinct_sessions")
        report["stage"] = "private_e2e_and_load"
        gateway = SERVICES[0]
        result = host_test(instances[gateway], "ten_api", {
            "accounts": [u["account_id"] for u in users], "tokens": tokens, "seed": seed,
            "issuer": issuer, "digest": digests[gateway]}, host_source=host_source(), execution_timeout=210)
        metrics = checked_measurements(result)
        require(approved_sha() == sha, "release_changed")
        report.update(status="passed", stage="complete", source_commit=sha, load=metrics)
        return report
    except Exception:
        raise AcceptanceError("ten_service_" + report["stage"]) from None
    finally:
        (output / "ten-acceptance.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
