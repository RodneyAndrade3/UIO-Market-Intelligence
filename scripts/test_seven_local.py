"""Run the protected seven-service read path against disposable local services only."""
import argparse
from datetime import date, timedelta
from functools import partial
import json
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request
from uuid import uuid4

from test_seven_qa import checked_measurements
from qa_seven_probe import exercise
from test_commercial import publish
from test_evidence_load import LOCAL_HTTP, OwnerEvidence
from test_geography import main
from test_surveys import OWNERS


def journey(folder, port, tokens, studies, _sql, _evidence_db, _geography_db, *, output):
    # Seed via the local gateway, including actual MS-04 publication receipts for MS-05 and MS-06.
    owner = OwnerEvidence(port, tokens[0], studies[0])
    item = owner.enter()
    establishment = owner.dispatch(owner.queue(item))["items"][0]["ownerRecordId"]
    price = publish(owner, {"price": dict(product="Synthetic beans", presentation="Bag", category="Food",
        characteristics="Dry", quantity=1, unit="kg", currency="USD", amount=2,
        establishmentId=establishment, promotion=False, taxStatus="INCLUDED", unknownReason=None)})
    supplier = publish(owner, {"supplier": dict(name="Synthetic vendor", input="Beans", location="Quito",
        coverage="Quito", contactReference="contact:" + str(uuid4()), unit="kg", minimumQuantity=1,
        currency="USD", amount=10, unknownReason=None, validThrough=(date.today() + timedelta(days=10)).isoformat(),
        delivery="Pickup", conditions="Prepaid", confirmationReference="quote:" + str(uuid4()))})
    survey = owner.request("POST", "/surveys", 201, {"content": {
        "title": "Synthetic survey", "questions": [{"prompt": "Preferred time?", "type": "SINGLE_CHOICE",
        "purpose": "Compare visits", "rationale": "Schedule", "mandatory": True, "options": ["Morning", "Afternoon"]}],
        "recruitment": {"audience": "Customers", "method": "Voluntary invitation", "responseTarget": 50,
                        "samplingRationale": "Bounded exercise"}}})
    seed = dict(study_id=studies[0], study_version=int(owner.headers["X-Study-Version"]),
                control_epoch=int(owner.headers["X-Study-Control-Epoch"]), item_id=item, survey_id=survey["id"],
                price_id=price["items"][0]["ownerRecordId"], supplier_id=supplier["items"][0]["ownerRecordId"])

    def get(method, path, token, *, headers=None):
        if method != "GET":
            raise ValueError("read_only")
        call = Request(f"http://127.0.0.1:{port}{path}", headers=headers or {})
        if token:
            call.add_header("Authorization", "Bearer " + token)
        try:
            with LOCAL_HTTP.open(call, timeout=4) as response:
                content = response.read(32769)
                if len(content) > 32768:
                    raise ValueError("local_response_too_large")
                return response.status, json.loads(content), None
        except HTTPError as error:
            error.close()
            return error.code, {}, None

    accounts = [get("GET", "/api/v1/account", token)[1]["accountId"] for token in tokens]
    assert len(set(accounts)) == 2
    metrics = checked_measurements(exercise(get, dict(accounts=accounts, tokens=tokens, seed=seed), scratch=folder))
    destination = output or folder / "local-seven.json"
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(metrics, indent=2) + "\n", encoding="utf-8")
    print("PASS seven local services, two isolated owners and 105 bounded reads")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--no-build", action="store_true")
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--output", type=Path, help="Destination for sanitized local load metrics")
    args = parser.parse_args()
    main(not args.no_build, args.offline, evidence_workload=partial(journey, output=args.output), owners=OWNERS)
