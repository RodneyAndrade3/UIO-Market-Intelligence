"""Protected MS-01 through MS-07 acceptance, called by the approved QA release gate."""
import io
import json
import math
from pathlib import Path
import re
import sys
from uuid import UUID
from zipfile import ZIP_DEFLATED, ZipFile

HERE = Path(__file__).resolve().parent
QA = HERE.parent / "infra/terraform/qa"
sys.path.insert(0, str(QA))
from qa_acceptance import AcceptanceError, checked_fixture, host_test, require, sign_in
from qa_four_acceptance import OWNERS, checked_outsider
from qa_seven_probe import DURATION, LIMIT, OPERATIONS, RATE, WORKERS

SERVICES = (*OWNERS, "products-prices", "suppliers-quotes", "surveys")
IDS = ("study_id", "item_id", "price_id", "supplier_id", "survey_id")
VERSIONS = ("study_version", "control_epoch")


def checked_fixtures(env):
    """Validate all protected inputs before requesting credentials or contacting QA."""
    try:
        owner = checked_fixture(env["UIO_QA_ACCEPTANCE_FIXTURE"])
        other = checked_outsider(env["UIO_QA_FOUR_SERVICE_FIXTURE"], owner)
        require(type(owner["request"]["geographicVersion"]) is int
                and owner["email"].strip().casefold() != other["email"].strip().casefold()
                and all(UUID(user[key]).int for user in (owner, other) for key in ("subject", "account_id")),
                "synthetic_owners")
        seed = json.loads(env["UIO_QA_SEVEN_FIXTURE"])
        require(isinstance(seed, dict) and set(seed) == {*IDS, *VERSIONS, "environment"}
                and seed.pop("environment") == "qa" and seed["study_id"] == owner["study_id"],
                "approved_qa_study")
        require(all(str(UUID(seed[k])) == seed[k] and UUID(seed[k]).int for k in IDS)
                and len({seed[k] for k in IDS}) == len(IDS), "seven_fixture_ids")
        require(all(type(seed[k]) is int and 1 <= seed[k] < 2**63 for k in VERSIONS), "seven_fixture_versions")
        return (owner, other), seed
    except (AcceptanceError, AttributeError, KeyError, TypeError, ValueError):
        raise AcceptanceError("invalid_seven_service_fixture") from None


def host_source():
    # host_test passes a single file to python3. A zipapp keeps imports local to the verified checkout.
    archive = io.BytesIO()
    with ZipFile(archive, "w", compression=ZIP_DEFLATED) as bundle:
        bundle.write(QA / "qa_api_acceptance.py", "qa_api_acceptance.py")
        bundle.write(HERE / "load_workload.py", "load_workload.py")
        bundle.write(HERE / "qa_seven_probe.py", "__main__.py")
    return archive.getvalue()


def checked_measurements(result):
    expected = {"actualRequests": RATE * DURATION, "unexpectedErrors": 0, "plannedSeconds": DURATION,
                "targetRequestsPerSecond": RATE, "maximumConcurrency": WORKERS}
    require(result.get("passed") is True and isinstance(result.get("operations"), dict)
            and set(result["operations"]) == set(OPERATIONS)
            and all(type(result.get(k)) is int and result[k] == v for k, v in expected.items()), "incomplete_load")
    summary = {}
    for op in OPERATIONS:
        row = result["operations"][op]
        latency = row.get("p95Seconds")
        require(type(row.get("requests")) is int and row["requests"] == RATE * DURATION // len(OPERATIONS)
                and type(row.get("unexpectedErrors")) is int and row["unexpectedErrors"] == 0
                and type(latency) in (int, float) and 0 <= latency <= LIMIT and math.isfinite(latency), "operation_load")
        summary[op] = {"requests": row["requests"], "p95Seconds": latency}
    return {**expected, "operations": summary}


def verify(instances, digests, issuer, fixtures, output, approved_sha):
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    report = {"status": "failed", "stage": "inventory"}
    try:
        require(set(instances) == set(digests) == set(SERVICES) and len(set(instances.values())) == len(SERVICES)
                and all(re.fullmatch(r"i-[a-f0-9]{17}", value) for value in instances.values())
                and all(re.fullmatch(r"sha256:[a-f0-9]{64}", value) for value in digests.values()),
                "seven_service_bindings")
        sha = approved_sha()
        require(re.fullmatch("[a-f0-9]{40}", sha), "private_e2e_sha")
        users, seed = fixtures
        report["stage"] = "authentication"
        tokens = [sign_in(issuer, user) for user in users]
        require(len(tokens) == len(set(tokens)) == 2, "distinct_sessions")
        report["stage"] = "private_e2e_and_load"
        gateway = SERVICES[0]
        result = host_test(instances[gateway], "seven_api", {
            "accounts": [user["account_id"] for user in users], "tokens": tokens, "seed": seed,
            "issuer": issuer, "digest": digests[gateway]}, host_source=host_source(), execution_timeout=210)
        metrics = checked_measurements(result)
        require(approved_sha() == sha, "release_changed")
        report.update(status="passed", stage="complete", source_commit=sha, load=metrics)
        return report
    except Exception:
        raise AcceptanceError("seven_service_" + report["stage"]) from None
    finally:
        (output / "seven-acceptance.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
