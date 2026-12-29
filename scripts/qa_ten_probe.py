"""Read-only acceptance on the private MS-01 host. Never emit bodies or identifiers."""
import io
import json
import sys
import tempfile
from contextlib import redirect_stdout
from pathlib import Path

from load_workload import run_load
from qa_api_acceptance import ACCOUNT_PATH, STUDY_PATH, client, pinned_bundle, require

OPERATIONS = ("account", "studies", "scope", "evidence", "prices", "suppliers",
              "surveys", "gaps", "reports", "audit")
RATE, DURATION, WORKERS, LIMIT = 5, 20, 4, 2


def exercise(request, data, *, scratch="/run", environment="QA"):
    seed = data["seed"]
    study = seed["study_id"]
    root = STUDY_PATH + "/" + study
    owner, outsider, auditor = data["tokens"]
    event = "/api/v1/audit/events/" + seed["event_id"]
    access = "/api/v1/audit/access"

    def get(path, token, status=200, headers=None):
        actual, body, _ = request("GET", path, token, headers=headers)
        require(actual == status, "unexpected_status")
        return body

    def account(token, index, role):
        actual = get(ACCOUNT_PATH, token)
        require(actual["accountId"] == data["accounts"][index] and role in actual["roles"],
                "account_binding")

    get(ACCOUNT_PATH, None, 401)
    account(owner, 0, "STUDY_OWNER")
    account(outsider, 1, "STUDY_OWNER")
    account(auditor, 2, "ADMIN")
    require(get(access, auditor) == {"available": True}, "audit_grant")
    for actor in (owner, outsider):
        get(access, actor, 404)
        get(event, actor, 404)

    def scope():
        value = get(root + "/geography/scope", owner)
        revision = value["revision"]
        require(value["studyId"] == study and value["synthetic"] is True
                and value["activityCode"] == "cafeteria" and value["maxRadiusM"] == 500
                and revision["scopeReference"] == "synthetic:quito-pilot"
                and revision["scopeVersion"] == 1 and revision["studyVersion"] == seed["study_version"]
                and revision["controlEpoch"] == seed["control_epoch"], "scope_mismatch")

    scope()
    pins = {"X-Study-Version": str(seed["study_version"]), "X-Study-Control-Epoch": str(seed["control_epoch"]),
            "X-Study-Scope": "synthetic:quito-pilot", "X-Study-Scope-Version": "1"}
    paths = {
        "evidence": "/evidence/items/" + seed["item_id"],
        "prices": "/prices",
        "suppliers": "/suppliers",
        "surveys": "/surveys/" + seed["survey_id"],
        "gaps": "/analysis/gaps?studyVersion={study_version}&evidenceVersion={evidence_version}".format(**seed),
        "reports": "/reports/last",
    }
    for path in ("/geography/scope", *paths.values()):
        get(root + path, outsider, 404, pins)

    def check(_, op):
        if op == "account":
            return account(owner, 0, "STUDY_OWNER")
        if op == "scope":
            return scope()
        if op == "studies":
            rows = get(STUDY_PATH, owner)["studies"]
            require(any(s["id"] == study and s["ownerAccountId"] == data["accounts"][0]
                        and s["synthetic"] is True for s in rows), "study_binding")
            return
        if op == "audit":
            fact = get(event, auditor)
            require(fact["eventId"] == seed["event_id"] and fact["environment"] == environment
                    and fact["resourceKind"] == "STUDY" and fact["resourceId"] == study
                    and len(fact) == 9, "audit_scope")
            return
        body = get(root + paths[op], owner, headers=pins)
        if op == "evidence":
            require(body["current"]["id"] == seed["item_id"] and body["current"]["review"] == "VERIFIED",
                    "evidence_binding")
        elif op == "prices":
            require(any(i["priceId"] == seed["price_id"] for i in body["items"]), "price_binding")
        elif op == "suppliers":
            require(any(i["supplierId"] == seed["supplier_id"] for i in body["suppliers"]), "supplier_binding")
        elif op == "surveys":
            require(body["id"] == seed["survey_id"], "survey_binding")
        elif op == "gaps":
            require(body["plan"]["cut"]["key"] == {
                "studyId": study, "studyVersion": seed["study_version"],
                "evidenceVersion": seed["evidence_version"]}, "gap_binding")
        elif op == "reports":
            require(body["reportId"] == seed["report_id"] and body["status"] == "REVIEWED"
                    and body["current"]["version"] == seed["report_version"], "report_binding")

    for op in OPERATIONS:
        check(0, op)
    with tempfile.TemporaryDirectory(dir=scratch) as folder:
        with redirect_stdout(io.StringIO()):
            run_load(Path(folder), "qa.ten", OPERATIONS, check, lambda: {}, duration=DURATION,
                     rps=RATE, workers=WORKERS, max_p95_seconds=LIMIT)
        result = json.loads((Path(folder) / "load.json").read_text(encoding="utf-8"))
    get(event, outsider, 404)
    return {key: result[key] for key in ("actualRequests", "unexpectedErrors", "passed", "operations",
                                         "plannedSeconds", "targetRequestsPerSecond", "maximumConcurrency")}


def main():
    data = json.load(sys.stdin)
    config = json.loads(Path("/opt/uio-qa/config.json").read_text(encoding="utf-8"))
    require(config["hostname"] == "accounts-access.uio-qa.internal", "gateway_hostname")
    bundle = pinned_bundle("accounts-access", config, data["digest"])
    require(json.loads(bundle["application"])["uio"]["auth"]["issuer"] == data["issuer"], "issuer_binding")
    return exercise(client(config["hostname"], bundle["caCert"]), data)


if __name__ == "__main__":
    try:
        print(json.dumps(main(), allow_nan=False))
    except Exception:
        print('{"error":"ten_service_probe_failed"}')
        sys.exit(1)
