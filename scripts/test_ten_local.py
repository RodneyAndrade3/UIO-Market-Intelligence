"""Use the ten-service read-only probe on ten disposable, local services."""
import argparse
from datetime import date, timedelta
import http.client
import json
from uuid import uuid4

from test_ten_qa import checked_measurements
from qa_ten_probe import exercise
from test_audit_lookup import append_event
from test_commercial import publish
from test_evidence_load import OwnerEvidence
from test_geography import main, gradle
from test_surveys import OWNERS


def journey(port, tokens, users, study, channel, sql, folder):
    owner = OwnerEvidence(port, tokens[0], study)
    item = owner.enter()
    establishment = owner.dispatch(owner.queue(item))["items"][0]["ownerRecordId"]
    publish(owner, {"price": dict(product="Synthetic beans", presentation="Bag", category="Food",
            characteristics="Dry", quantity=1, unit="kg", currency="USD", amount=2,
            establishmentId=establishment, promotion=False, taxStatus="INCLUDED", unknownReason=None)})
    publish(owner, {"supplier": dict(name="Synthetic vendor", input="Beans", location="Quito", coverage="Quito",
            contactReference="contact:" + str(uuid4()), unit="kg", minimumQuantity=1, currency="USD", amount=10,
            unknownReason=None, validThrough=(date.today() + timedelta(days=10)).isoformat(), delivery="Pickup",
            conditions="Prepaid", confirmationReference="quote:" + str(uuid4()))})
    survey = owner.request("POST", "/surveys", 201, {"content": {
        "title": "Synthetic survey", "questions": [{"prompt": "Preferred time?", "type": "SINGLE_CHOICE",
        "purpose": "Compare visits", "rationale": "Schedule", "mandatory": True, "options": ["Morning", "Afternoon"]}],
        "recruitment": {"audience": "Customers", "method": "Voluntary invitation", "responseTarget": 50,
                        "samplingRationale": "Bounded exercise"}}})
    key = owner.request("POST", "/analysis/gaps/assess", 200, {})["plan"]["cut"]["key"]
    report = owner.request("POST", "/reports", 200, {})
    owner.request("POST", "/reports/" + report["reportId"] + "/review", 200,
                  {"expected": report["current"], "confirmed": True})
    event = str(uuid4())
    accounts = [user["account"] for user in users]
    append_event(channel, accounts[0], event, study)
    sql(f"""INSERT INTO accounts.audit_read_grant
        (account_id, environment, event_id, resource_kind, resource_id, valid_from, valid_until)
        VALUES ('{accounts[2]}', 'LOCAL', '{event}', 'STUDY', '{study}', now(), now()+interval '2 minutes')""")
    seed = dict(study_id=study, event_id=event, item_id=item, report_id=report["reportId"], survey_id=survey["id"],
                price_id=owner.request("GET", "/prices", 200)["items"][0]["priceId"],
                supplier_id=owner.request("GET", "/suppliers", 200)["suppliers"][0]["supplierId"],
                study_version=key["studyVersion"], control_epoch=int(owner.headers["X-Study-Control-Epoch"]),
                evidence_version=key["evidenceVersion"], report_version=report["current"]["version"])

    def get(method, path, token, *, headers):
        assert method == "GET"
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=4)
        try:
            request_headers = dict(headers or {})
            if token:
                request_headers["Authorization"] = "Bearer " + token
            connection.request(method, path, headers=request_headers)
            response = connection.getresponse()
            body = response.read(32769)
            assert len(body) <= 32768
            if response.status not in (200, 401, 404):
                raise AssertionError(f"Unexpected status {response.status} on {path.split('/')[3]}")
            return response.status, json.loads(body) if response.status == 200 else {}, None
        finally:
            connection.close()

    data = {"accounts": accounts, "tokens": tokens, "seed": seed}
    metrics = checked_measurements(exercise(get, data, scratch=folder, environment="LOCAL"))
    sql("UPDATE accounts.audit_read_grant SET revoked_at=now() WHERE event_id='" + event + "'")
    assert get("GET", "/api/v1/audit/events/" + event, tokens[2], headers={})[0] == 404
    (folder / "local-ten.json").write_text(json.dumps(metrics, indent=2), encoding="utf-8")
    print("PASS ten local services, three identities, revoked grant and 100 bounded reads")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--no-build", action="store_true")
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    if not args.no_build:
        gradle("audit-retention", "check", "installDist", offline=args.offline)
    main(not args.no_build, args.offline, audit_workload=journey,
         owners=[*OWNERS, ("analysis", "analysis"), ("reports", "reports")])
