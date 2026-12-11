"""Private-host side of the synthetic four-owner QA acceptance."""
from contextlib import redirect_stdout
import http.client
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from uuid import UUID, NAMESPACE_URL, uuid5

from qa_api_acceptance import ACCOUNT_PATH, client, pinned_bundle, read_database, require

SUITE = "qa.four-owners"
SYNTHETIC_DATE = "2026-10-01"
SCOPE = "synthetic:quito-pilot"
GATEWAY = "accounts-access"
GEOGRAPHY = "geography-competition"
EVIDENCE = "sources-evidence"
LOAD_RATE = 4
LOAD_SECONDS = 20
LOAD_WORKERS = 4
LOAD_MAX_P95 = 2
LOAD_ENDPOINTS = ("geography_scope", "geography_discovery", "evidence_item", "evidence_publication")


def uuid(value):
    return str(UUID(value))


def fixture_ids(study, source):
    require(re.fullmatch(r"[0-9a-f]{40}", source), "release_commit_binding")
    stem = f"https://uio-market-intelligence.invalid/qa/four-owner/v1/{uuid(study)}/{source}"
    return {name: str(uuid5(NAMESPACE_URL, f"{stem}/{name}")) for name in
            ("discover", "manual_source", "csv_source", "manual_item", "csv_batch", "publish")}


class StudyApi:
    def __init__(self, request, token, outsider_token, study):
        self.request = request
        self.token = token
        self.outsider_token = outsider_token
        self.base = "/api/v1/studies/" + uuid(study)
        self.headers = {}

    def owner(self, method, path, statuses, failure, *, key=None, body=None):
        status, data, replay = self.request(method, self.base + path, self.token, key, body, headers=self.headers)
        require(status in statuses, failure)
        return status, data, replay

    def outsider(self, method, path, failure, *, key=None, body=None):
        status, _, _ = self.request(method, self.base + path, self.outsider_token, key, body, headers=self.headers)
        require(status == 404, failure)


def account_binding(request, token, expected):
    authenticated, account, _ = request("GET", ACCOUNT_PATH, token)
    require(authenticated == 200 and account.get("accountId") == expected and "STUDY_OWNER" in account.get("roles", []),
            "qa_account_identity_binding")


def exercise_geography(api, study, ids):
    _, scope, _ = api.owner("GET", "/geography/scope", (200,), "synthetic_scope_status")
    revision = scope["revision"]
    center = {"latitude": -0.2202, "longitude": -78.5123}
    require(scope.get("synthetic") is True and scope.get("studyId") == study
            and scope.get("state") == "Draft" and scope.get("maxRadiusM") == 500 and scope.get("activityCode") == "cafeteria"
            and scope.get("center") == center and revision.get("scopeReference") == SCOPE
            and revision.get("scopeVersion") == 1
            and type(revision.get("studyVersion")) is int and revision["studyVersion"] >= 1
            and type(revision.get("controlEpoch")) is int and revision["controlEpoch"] >= 1,
            "approved_synthetic_scope_changed")
    api.headers = {"X-Study-Version": str(revision["studyVersion"]),
                   "X-Study-Control-Epoch": str(revision["controlEpoch"]),
                   "X-Study-Scope": SCOPE, "X-Study-Scope-Version": "1"}
    query = {"center": center, "radiusM": 500, "activityCode": "cafeteria"}
    api.outsider("GET", "/geography/scope", "foreign_scope_exposed")
    api.outsider("POST", "/geography/discoveries", "foreign_discovery_write", key=ids["discover"], body=query)
    status, found, replay = api.owner("POST", "/geography/discoveries", (200, 201), "discovery_status",
                                      key=ids["discover"], body=query)
    require((status == 200) == (replay == "true"), "discovery_idempotency_status")
    source = found["source"]
    matches = found["matches"]
    coverage = found["coverage"]
    require(found["outcome"] == "SUCCEEDED" and found["studyId"] == study and found["query"] == query
            and source.get("provider") == "synthetic-local" and source.get("synthetic") is True
            and coverage.get("outboundRequests") == 0 and coverage.get("outboundRequestLimit") == 0
            and len(matches) == 3 and {match["featureId"] for match in matches} == {"cafe-1", "cafe-2", "campus-1"}
            and all(0 <= match["distanceM"] <= 500 for match in matches), "synthetic_discovery_result")
    _, retried, replay = api.owner("POST", "/geography/discoveries", (200,), "discovery_retry_status",
                                  key=ids["discover"], body=query)
    _, saved, _ = api.owner("GET", "/geography/discoveries/" + uuid(found["id"]), (200,), "discovery_read_status")
    require(retried == found == saved and replay == "true", "discovery_result_changed")
    api.outsider("GET", "/geography/discoveries/" + uuid(found["id"]), "foreign_discovery_read")
    candidate = next(match for match in matches if match["featureId"] == "cafe-1")
    return center, uuid(found["id"]), uuid(candidate["establishmentId"])


def register_source(api, identifier, method):
    _, row, _ = api.owner("PUT", "/evidence/sources/" + identifier, (200,), "evidence_source_status", body={
        "details": {"reference": "synthetic://qa-four-owners/v1", "method": method, "coverage": "Synthetic Quito",
                    "license": "Synthetic QA fixture", "attribution": "Synthetic study owner",
                    "observedOn": SYNTHETIC_DATE, "acquiredOn": SYNTHETIC_DATE},
        "rights": {"storage": True, "display": True, "redistribution": True, "modelUse": False,
                   "approvalReference": "qa-four-owners-v1", "validUntil": None, "revoked": False},
    })
    require(row.get("id") == identifier and row.get("version") == 1 and row.get("rights", {}).get("modelUse") is False,
            "evidence_source_binding")


def exercise_evidence(api, ids, center, candidate):
    item = "/evidence/items/" + ids["manual_item"]
    manual_name = "Synthetic QA cafe " + ids["manual_item"]
    register_source(api, ids["manual_source"], "MANUAL")
    _, put, _ = api.owner("PUT", item, (200,), "manual_evidence_status", body={
        "sourceId": ids["manual_source"],
        "value": {"establishment": {"name": manual_name, "activity": "cafeteria",
                                    "address": "Synthetic Quito", **center}},
    })
    require(put["current"]["id"] == ids["manual_item"] and put["current"]["sourceId"] == ids["manual_source"]
            and put["current"]["value"]["establishment"]["name"] == manual_name, "manual_evidence_binding")
    if put["current"]["version"] == 1:
        _, put, _ = api.owner("POST", item + "/review", (200,), "manual_review_status", body={
            "expectedVersion": 1, "decision": "VERIFY", "reason": "Approved synthetic QA acceptance",
        })
    _, read, _ = api.owner("GET", item, (200,), "manual_evidence_read_status")
    require(put == read and read["current"]["version"] == 2 and read["current"]["review"] == "VERIFIED",
            "manual_review_binding")
    api.outsider("GET", item, "foreign_manual_evidence_exposed")
    register_source(api, ids["csv_source"], "CSV")
    csv_batch = "/evidence/imports/" + ids["csv_batch"]
    # A price tests nullable typed CSV without reaching the MS-05 destination.
    synthetic_row = (f"Synthetic QA coffee {ids['csv_batch']},Bag,1,kg,USD,,Not observed,"
                     f"{candidate},false,UNKNOWN\n")
    csv = ("product,presentation,quantity,unit,currency,amount,unknownReason,establishmentId,promotion,taxStatus\n"
           + synthetic_row).encode("utf-8")
    _, prepared, _ = api.owner("PUT", f"{csv_batch}?sourceId={ids['csv_source']}&type=PRICE", (200,),
                               "csv_prepare_status", body=csv)
    require(prepared["id"] == ids["csv_batch"] and prepared["type"] == "PRICE" and len(prepared["rows"]) == 1
            and prepared["rows"][0]["value"]["price"]["amount"] is None
            and prepared["state"] in ("PREPARED", "CONFIRMED"), "csv_typed_null_amount")
    _, confirmed, _ = api.owner("POST", csv_batch + "/confirm", (200,), "csv_confirm_status", body={"confirmed": True})
    _, replay, _ = api.owner("POST", csv_batch + "/confirm", (200,), "csv_confirm_retry_status", body={"confirmed": True})
    require(confirmed == replay and confirmed["state"] == "CONFIRMED" and confirmed["id"] == ids["csv_batch"]
            and len(confirmed["evidenceIds"]) == 1, "csv_receipt_changed")
    return manual_name, uuid(confirmed["evidenceIds"][0])


def exercise_publication(api, ids, study, manual_name):
    route = "/evidence/publications/" + ids["publish"]
    body = {"targetId": ids["manual_item"], "importBatch": False}
    api.outsider("PUT", route, "foreign_publication_write", body=body)
    status, queued, _ = api.owner("PUT", route, (200, 202), "publication_queue_status", body=body)
    require(queued["commandId"] == ids["publish"] and queued["targetId"] == ids["manual_item"] and queued["type"] == "ESTABLISHMENT"
            and ((status == 202 and queued.get("receipt") is None)
                 or (status == 200 and queued.get("receipt") is not None)), "publication_queue_binding")
    _, sent, _ = api.owner("POST", route + "/dispatch", (200,), "publication_dispatch_status")
    _, resent, _ = api.owner("POST", route + "/dispatch", (200,), "publication_retry_status")
    _, durable, _ = api.owner("GET", route, (200,), "publication_read_status")
    receipt = sent["receipt"]
    require(sent == resent == durable and sent["state"] == "CONFIRMED" and receipt["commandId"] == ids["publish"] and receipt["studyId"] == study
            and receipt["appliedCount"] == 1 and receipt["type"] == "ESTABLISHMENT" and receipt["appliedAt"]
            and len(receipt["items"]) == 1, "publication_receipt_changed")
    applied, = receipt["items"]
    require(applied["evidenceId"] == ids["manual_item"] and applied["evidenceVersion"] == 2,
            "publication_evidence_revision")
    establishment = uuid(applied["ownerRecordId"])
    location = "/geography/establishments/" + establishment
    _, actual, _ = api.owner("GET", location, (200,), "owner_establishment_status")
    require(actual["id"] == establishment and actual["studyId"] == study and actual["version"] == 1
            and actual["name"] == manual_name and actual["origin"] == "PUBLISHED_EVIDENCE", "owner_establishment_binding")
    api.outsider("GET", location, "foreign_establishment_exposed")
    api.outsider("GET", route, "foreign_publication_exposed")
    return uuid(receipt["receiptId"]), establishment


def exercise(request, data):
    study, account = (uuid(data[field]) for field in ("study_id", "account_id"))
    require(account != uuid(data["outsider_id"]) and data["token"] != data["outsider_token"], "two_test_owners_required")
    require(request("GET", ACCOUNT_PATH)[0] == 401, "anonymous_access_status")
    account_binding(request, data["token"], account)
    account_binding(request, data["outsider_token"], data["outsider_id"])
    api = StudyApi(request, data["token"], data["outsider_token"], study)
    ids = fixture_ids(study, data["commit"])
    center, discovery, candidate = exercise_geography(api, study, ids)
    name, csv_item = exercise_evidence(api, ids, center, candidate)
    receipt, establishment = exercise_publication(api, ids, study, name)
    return {"discovery_id": discovery, "csv_item_id": csv_item, "receipt_id": receipt, "establishment_id": establishment}



def geography_counts(config, bundle, study, account, ids, result, *, reader=read_database):
    establishment = uuid(result["establishment_id"])
    receipt = uuid(result["receipt_id"])
    discovery = uuid(result["discovery_id"])
    return reader(config, bundle, "geography_db", f"""BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '6s';
SELECT json_build_object(
 'discovery', (SELECT count(*) FROM geography.discovery WHERE study_id='{study}' AND owner_id='{account}' AND id='{discovery}'),
 'receipt', (SELECT count(*) FROM geography.operation_receipt WHERE study_id='{study}' AND owner_id='{account}'
   AND operation='publish' AND idempotency_key='{ids["publish"]}' AND response->>'receiptId'='{receipt}'),
 'publication_item', (SELECT count(*) FROM geography.publication_item WHERE study_id='{study}'
   AND evidence_id='{ids["manual_item"]}'),
 'establishment', (SELECT count(*) FROM geography.establishment_revision WHERE study_id='{study}' AND id='{establishment}'),
 'matching_postgis_effect', (SELECT count(*) FROM geography.establishment_revision r
   JOIN geography.publication_item p ON p.study_id=r.study_id AND p.establishment_id=r.id
   WHERE r.study_id='{study}' AND r.id='{establishment}' AND r.version=1 AND ST_SRID(r.position::geometry)=4326
   AND p.evidence_id='{ids["manual_item"]}' AND p.evidence_version=2));
COMMIT;
""")


def evidence_counts(config, bundle, study, ids, result, *, reader=read_database):
    receipt = uuid(result["receipt_id"])
    csv_item = uuid(result["csv_item_id"])
    return reader(config, bundle, "evidence_db", f"""BEGIN TRANSACTION READ ONLY;
SET LOCAL statement_timeout = '6s';
SELECT json_build_object(
 'verified_establishment', (SELECT count(*) FROM evidence.current_key WHERE study_id='{study}'
   AND id='{ids["manual_item"]}' AND version=2 AND type='ESTABLISHMENT'),
 'csv_batch', (SELECT count(*) FROM evidence.import_batch WHERE study_id='{study}'
   AND id='{ids["csv_batch"]}' AND document->>'state'='CONFIRMED'),
 'csv_price_row', (SELECT count(*) FROM evidence.revision r JOIN evidence.current_key k USING (study_id,id,version)
   WHERE r.study_id='{study}' AND r.id='{csv_item}' AND r.batch_id='{ids["csv_batch"]}' AND k.type='PRICE'
   AND r.document #> '{{value,price,amount}}' = 'null'::jsonb),
 'confirmed_publication', (SELECT count(*) FROM evidence.publication WHERE study_id='{study}'
   AND target_id='{ids["manual_item"]}' AND command_id='{ids["publish"]}' AND receipt->>'receiptId'='{receipt}'));
COMMIT;
""")


def load_reads(request, data):
    from load_workload import run_load

    study = uuid(data["study_id"])
    seed = data["resource_ids"]
    discovery = uuid(seed["discovery_id"])
    ids = fixture_ids(study, data["commit"])
    token = data["token"]
    reads = {
        "geography_scope": ("/geography/scope", "studyId", study),
        "geography_discovery": ("/geography/discoveries/" + discovery, "id", discovery),
        "evidence_item": ("/evidence/items/" + ids["manual_item"], "current", ids["manual_item"]),
        "evidence_publication": ("/evidence/publications/" + ids["publish"], "commandId", ids["publish"]),
    }

    def sample(_, operation):
        path, field, expected = reads[operation]
        status, data, _ = request("GET", "/api/v1/studies/" + study + path, token)
        value = data.get(field)
        if field == "current":
            value = value.get("id") if isinstance(value, dict) else None
        require(status == 200 and value == expected, "load_read_unexpected")

    # Reuse the local bounded workload and return its allowlisted aggregates, with no paths or response bodies.
    with tempfile.TemporaryDirectory(prefix="uio-qa-four-load-", dir="/run") as tmp:
        folder = Path(tmp)
        with redirect_stdout(io.StringIO()):
            try:
                run_load(folder, SUITE, LOAD_ENDPOINTS, sample, lambda: {},
                         duration=LOAD_SECONDS, rps=LOAD_RATE, workers=LOAD_WORKERS, max_p95_seconds=LOAD_MAX_P95)
            except AssertionError:
                pass  # run_load writes the measured report before raising on failed thresholds.
        measured = json.loads((folder / "load.json").read_text(encoding="utf-8"))
    fields = ("targetRequestsPerSecond", "maximumRequests", "plannedSeconds", "elapsedSeconds", "actualRequests",
              "maximumConcurrency", "unexpectedErrors", "maxP95SecondsPerOperation", "operations", "passed")
    return {field: measured[field] for field in fields}


def main():
    data = json.load(sys.stdin)
    owner = data["owner"]
    config = json.loads(Path("/opt/uio-qa/config.json").read_text(encoding="utf-8"))
    require(config["hostname"] == owner + ".uio-qa.internal", "private_hostname_binding")
    required_env = {"GEOGRAPHY_SOURCE_SCENARIO": "COMPLETE"} if owner == GEOGRAPHY else None
    bundle = pinned_bundle(owner, config, data["digest"], required_env=required_env)
    phase = data["phase"]
    if phase == "precheck":
        database = {GEOGRAPHY: "geography_db", EVIDENCE: "evidence_db"}[owner]
        checks = ("to_regclass('geography.publication_item') IS NOT NULL AND PostGIS_Version() IS NOT NULL"
                  if owner == GEOGRAPHY else "to_regclass('evidence.publication') IS NOT NULL")
        return read_database(config, bundle, database,
                             f"BEGIN TRANSACTION READ ONLY; SELECT json_build_object('ready', {checks}); COMMIT;")
    if phase == "storage":
        study = uuid(data["study_id"])
        account = uuid(data["account_id"])
        ids = fixture_ids(study, data["commit"])
        if owner == GEOGRAPHY:
            return geography_counts(config, bundle, study, account, ids, data["resource_ids"])
        require(owner == EVIDENCE, "storage_owner_binding")
        return evidence_counts(config, bundle, study, ids, data["resource_ids"])
    require(owner == GATEWAY, "gateway_owner_binding")
    application = json.loads(bundle["application"])
    require(application["uio"]["auth"]["issuer"] == data["issuer"], "issuer_binding")
    request = client(config["hostname"], bundle["caCert"])
    if phase == "four_load":
        return load_reads(request, data)
    require(phase == "four_api", "unknown_acceptance_phase")
    return exercise(request, data)


if __name__ == "__main__":
    try:
        print(json.dumps(main(), separators=(",", ":")))
    except (KeyError, OSError, ValueError, TypeError, subprocess.SubprocessError, http.client.HTTPException) as error:
        code = str(error) if type(error) is ValueError and re.fullmatch(r"[a-z_]{3,40}", str(error)) else type(error).__name__
        print(json.dumps({"error": code}))
        sys.exit(1)

