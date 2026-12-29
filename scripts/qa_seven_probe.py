"""Read-only acceptance of seven private QA services through MS-01."""
from contextlib import redirect_stdout
import io
import json
from pathlib import Path
import sys
import tempfile

from load_workload import run_load
from qa_api_acceptance import ACCOUNT_PATH, STUDY_PATH, client, pinned_bundle, require

OPERATIONS = ("account", "studies", "scope", "evidence", "prices", "suppliers", "surveys")
RATE, DURATION, WORKERS, LIMIT = 5, 21, 4, 2
SCOPE = "synthetic:quito-pilot"


def exercise(request, data, *, scratch="/run"):
    seed = data["seed"]
    study = seed["study_id"]
    owner, outsider = data["tokens"]
    owner_id, outsider_id = data["accounts"]
    root = STUDY_PATH + "/" + study
    paths = {"account": ACCOUNT_PATH, "studies": STUDY_PATH, "scope": root + "/geography/scope",
             "evidence": root + "/evidence/items/" + seed["item_id"], "prices": root + "/prices",
             "suppliers": root + "/suppliers", "surveys": root + "/surveys/" + seed["survey_id"]}
    pins = {"X-Study-Version": str(seed["study_version"]), "X-Study-Control-Epoch": str(seed["control_epoch"]),
            "X-Study-Scope": SCOPE, "X-Study-Scope-Version": "1"}

    def get(op, token, status=200):
        headers = pins if op == "evidence" else None
        actual, body, _ = request("GET", paths[op], token, headers=headers)
        require(actual == status, "unexpected_status")
        return body

    def account(token, expected):
        body = get("account", token)
        require(body["accountId"] == expected and isinstance(body["roles"], list)
                and "STUDY_OWNER" in body["roles"], "account_binding")

    def studies(token, expected):
        rows = get("studies", token)["studies"]
        require(isinstance(rows, list) and all(row["ownerAccountId"] == expected for row in rows), "foreign_study")
        matches = [row for row in rows if row["id"] == study]
        if token == owner:
            require(len(matches) == 1 and matches[0]["synthetic"] is True, "study_binding")
        else:
            require(not matches, "study_exposed")

    def check(_, op):
        if op == "account":
            return account(owner, owner_id)
        if op == "studies":
            return studies(owner, owner_id)
        body = get(op, owner)
        if op == "evidence":
            body = body["current"]
        require(body["studyId"] == study, "study_mismatch")
        if op == "scope":
            revision = body["revision"]
            require(body["synthetic"] is True and body["activityCode"] == "cafeteria"
                    and body["center"] == {"latitude": -0.2202, "longitude": -78.5123}
                    and body["maxRadiusM"] == 500 and revision["scopeReference"] == SCOPE
                    and all(type(revision[k]) is int for k in ("scopeVersion", "studyVersion", "controlEpoch"))
                    and revision["scopeVersion"] == 1 and revision["studyVersion"] == seed["study_version"]
                    and revision["controlEpoch"] == seed["control_epoch"], "scope_mismatch")
        elif op == "evidence":
            require(body["id"] == seed["item_id"] and body["review"] == "VERIFIED", "evidence_binding")
        elif op == "prices":
            require(any(row["priceId"] == seed["price_id"] for row in body["items"]), "price_binding")
        elif op == "suppliers":
            require(any(row["supplierId"] == seed["supplier_id"] for row in body["suppliers"]), "supplier_binding")
        elif op == "surveys":
            require(body["id"] == seed["survey_id"], "survey_binding")

    for op in OPERATIONS:
        get(op, None, 401)
        check(0, op)
    account(outsider, outsider_id)
    studies(outsider, outsider_id)
    for op in OPERATIONS[2:]:
        get(op, outsider, 404)

    with tempfile.TemporaryDirectory(dir=scratch) as folder:
        with redirect_stdout(io.StringIO()):
            run_load(Path(folder), "qa.seven", OPERATIONS, check, lambda: {}, duration=DURATION,
                     rps=RATE, workers=WORKERS, max_p95_seconds=LIMIT)
        result = json.loads((Path(folder) / "load.json").read_text(encoding="utf-8"))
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
        print('{"error":"seven_service_probe_failed"}')
        sys.exit(1)
