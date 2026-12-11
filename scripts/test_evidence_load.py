"""Exercise MS-04 over the authenticated REST facade with disposable service stores."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from functools import partial
import json
from pathlib import Path
import re
import subprocess
import sys
from threading import Barrier
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from uuid import UUID, uuid4
from xml.etree import ElementTree as ET

from load_workload import run_load
from test_geography import ROOT, STUDY, main as run_fixture


REQUESTS_PER_SECOND = 4
WORKERS = 4
OPERATIONS = (
    'item_read', 'manual_entry', 'csv_prepare', 'item_read', 'csv_confirm',
    'publication_dispatch', 'item_read', 'manual_entry', 'csv_prepare', 'publication_replay',
)
CSV_HEADER = 'product,presentation,quantity,unit,currency,amount,unknownReason,establishmentId,promotion,taxStatus\n'


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


LOCAL_HTTP = build_opener(ProxyHandler({}), NoRedirect())


class OwnerEvidence:
    def __init__(self, port, token, study):
        self.study = str(UUID(study))
        self.base = f'http://127.0.0.1:{port}/api/v1/studies'
        self.headers = {'Authorization': f'Bearer {token}'}
        scope = self.request('GET', '/geography/scope', 200)
        rev = scope['revision']
        self.headers.update({
            'X-Study-Version': str(rev['studyVersion']),
            'X-Study-Control-Epoch': str(rev['controlEpoch']),
            'X-Study-Scope': rev['scopeReference'],
            'X-Study-Scope-Version': str(rev['scopeVersion']),
        })
        self.establishment = {'activity': scope['activityCode'], 'address': 'Synthetic Quito', **scope['center']}
        self.manual_source = self.source('MANUAL')
        self.csv_source = self.source('CSV')

    def request(self, method, path, expected, body=None, *, study=None):
        headers = dict(self.headers)
        if isinstance(body, bytes):
            headers['Content-Type'] = 'text/csv'
        elif body is not None:
            headers['Content-Type'] = 'application/json'
            body = json.dumps(body).encode('utf-8')
        request = Request(f'{self.base}/{study or self.study}{path}', method=method, data=body, headers=headers)
        try:
            with LOCAL_HTTP.open(request, timeout=8) as response:
                status, content = response.status, response.read()
        except HTTPError as error:
            status = error.code
            error.close()
            content = b''
        if status != expected:
            raise AssertionError(f'MS-04 {method} expected HTTP {expected}, got {status}')
        return json.loads(content) if content else None

    def source(self, method):
        identifier = str(uuid4())
        today = datetime.now(timezone.utc).date().isoformat()
        self.request('PUT', f'/evidence/sources/{identifier}', 200, {
            'details': {'reference': 'synthetic://ms04-load', 'method': method,
                        'coverage': 'Synthetic Quito', 'license': 'Synthetic load fixture',
                        'attribution': 'Synthetic owner', 'observedOn': today, 'acquiredOn': today},
            'rights': {'storage': True, 'display': True, 'redistribution': True, 'modelUse': False,
                       'approvalReference': 'synthetic-load', 'validUntil': None, 'revoked': False},
        })
        return identifier

    def enter(self):
        item = str(uuid4())
        result = self.request('PUT', f'/evidence/items/{item}', 200, {
            'sourceId': self.manual_source,
            'value': {'establishment': {'name': f'Synthetic café {item}', **self.establishment}},
        })
        assert result['current']['id'] == item and result['current']['version'] == 1
        return item

    def prepare(self):
        batch = str(uuid4())
        csv = CSV_HEADER + f'Synthetic coffee {batch},Bag,1,kg,USD,,Not observed,{uuid4()},false,UNKNOWN\n'
        result = self.request('PUT', f'/evidence/imports/{batch}?sourceId={self.csv_source}&type=PRICE',
                              200, csv.encode('utf-8'))
        assert result['state'] == 'PREPARED' and result['id'] == batch and len(result['rows']) == 1
        assert result['rows'][0]['value']['price']['amount'] is None
        return batch

    def confirm(self, batch):
        result = self.request('POST', f'/evidence/imports/{batch}/confirm', 200, {'confirmed': True})
        assert result['state'] == 'CONFIRMED' and result['id'] == batch and len(result['evidenceIds']) == 1
        return result

    def queue(self, item):
        self.request('POST', f'/evidence/items/{item}/review', 200, {
            'expectedVersion': 1, 'decision': 'VERIFY', 'reason': 'Synthetic evidence verified',
        })
        command = str(uuid4())
        result = self.request('PUT', f'/evidence/publications/{command}', 202, {'targetId': item, 'importBatch': False})
        assert result['state'] == 'PENDING' and result['receipt'] is None
        return command

    def dispatch(self, command):
        result = self.request('POST', f'/evidence/publications/{command}/dispatch', 200)
        receipt = result['receipt']
        assert result['state'] == 'CONFIRMED' and receipt['appliedCount'] == 1 and receipt['receiptId']
        return receipt


def concurrent_replies(action):
    barrier = Barrier(WORKERS, timeout=5)

    def send(_):
        barrier.wait()
        return action()

    with ThreadPoolExecutor(max_workers=WORKERS) as executor:
        return list(executor.map(send, range(WORKERS)))


def evidence_load(_folder, port, tokens, studies, sql, evidence_db, geography_db, *, output, seconds, verify_qa_e2e=False):
    if verify_qa_e2e:
        qa_harness_contract(port, tokens, sql, evidence_db, geography_db, output)
    owners = [OwnerEvidence(port, token, study) for token, study in zip(tokens, studies, strict=True)]
    operation_count = seconds * REQUESTS_PER_SECOND

    def owner_index(index):
        return (index + index // len(OPERATIONS)) % len(owners)

    seeds = []
    for owner in owners:
        item = owner.enter()
        command = owner.queue(item)
        batch = owner.prepare()
        # The concurrent first attempts must each return the one durable result.
        confirms = concurrent_replies(partial(owner.confirm, batch))
        receipts = concurrent_replies(partial(owner.dispatch, command))
        assert all(result == confirms[0] for result in confirms)
        assert all(receipt == receipts[0] for receipt in receipts)
        seeds.append((item, command, receipts[0]))

    operation_counts = [Counter() for _ in owners]
    staged = {}
    for index in range(operation_count):
        operation = OPERATIONS[index % len(OPERATIONS)]
        actor = owner_index(index)
        owner = owners[actor]
        operation_counts[actor][operation] += 1
        if operation == 'csv_confirm':
            staged[index] = owner.prepare()
        elif operation == 'publication_dispatch':
            staged[index] = owner.queue(owner.enter())

    def invoke(index, operation):
        actor = owner_index(index)
        owner = owners[actor]
        item, command, receipt = seeds[actor]
        if operation == 'item_read':
            result = owner.request('GET', f'/evidence/items/{item}', 200)
            assert result['current']['id'] == item and result['current']['review'] == 'VERIFIED'
        elif operation == 'manual_entry':
            owner.enter()
        elif operation == 'csv_prepare':
            owner.prepare()
        elif operation == 'csv_confirm':
            owner.confirm(staged[index])
        elif operation == 'publication_dispatch':
            owner.dispatch(staged[index])
        else:
            assert operation == 'publication_replay'
            assert owner.dispatch(command) == receipt

    def verify():
        checks = {}
        for i, owner in enumerate(owners):
            item, command, receipt = seeds[i]
            counter = operation_counts[i]
            publications = 1 + counter['publication_dispatch']
            expected = (publications + counter['manual_entry'], 1 + counter['csv_confirm'],
                        1 + counter['csv_confirm'] + counter['csv_prepare'], publications, publications)
            evidence_counts = sql(evidence_db, 'evidence_db', f"""
                SELECT (SELECT count(*) FROM evidence.current_key WHERE study_id='{owner.study}' AND type='ESTABLISHMENT'),
                       (SELECT count(*) FROM evidence.current_key WHERE study_id='{owner.study}' AND type='PRICE'),
                       (SELECT count(*) FROM evidence.import_batch WHERE study_id='{owner.study}'),
                       (SELECT count(*) FROM evidence.publication WHERE study_id='{owner.study}'),
                       (SELECT count(*) FROM evidence.publication WHERE study_id='{owner.study}' AND receipt IS NOT NULL);
            """)
            owner_counts = sql(geography_db, 'geography_db', f"""
                SELECT (SELECT count(*) FROM geography.operation_receipt WHERE study_id='{owner.study}' AND operation='publish'),
                       (SELECT count(*) FROM geography.publication_item WHERE study_id='{owner.study}'),
                       (SELECT count(*) FROM geography.establishment_revision WHERE study_id='{owner.study}');
            """)
            durable = owner.request('GET', f'/evidence/publications/{command}', 200)
            other = owners[(i + 1) % len(owners)]
            other.request('GET', f'/evidence/items/{item}', 404)
            other.request('GET', f'/evidence/items/{item}', 404, study=owner.study)
            checks[f'owner_{i + 1}_evidence_rows_and_receipts'] = tuple(map(int, evidence_counts.split('|'))) == expected
            checks[f'owner_{i + 1}_unique_geography_effects'] = tuple(map(int, owner_counts.split('|'))) == (publications,) * 3
            checks[f'owner_{i + 1}_durable_replay'] = durable['receipt'] == receipt
            checks[f'owner_{i + 1}_isolation'] = True
        return checks

    run_load(output, 'ms04-evidence-load', OPERATIONS, invoke, verify, duration=seconds,
             rps=REQUESTS_PER_SECOND, workers=WORKERS, max_p95_seconds=2, metadata={
                 'syntheticOwners': len(owners), 'transport': 'REST / mTLS gRPC',
                 'components': ['MS-01', 'MS-02', 'MS-03', 'MS-04', 'PostgreSQL', 'PostGIS'],
                 'concurrentFirstAttemptsPerOwner': WORKERS,
             })



def qa_harness_contract(port, tokens, sql, evidence_db, geography_db, output):
    """Run the deployed QA API scenario against only the disposable local fixture."""
    sys.path.insert(0, str(ROOT / "infra" / "terraform" / "qa"))
    from qa_four_acceptance import COUNT_FIELDS, EVIDENCE, GEOGRAPHY
    from qa_four_api_acceptance import ACCOUNT_PATH, evidence_counts, exercise, fixture_ids, geography_counts

    def request(method, path, session=None, key=None, payload=None, *, headers=None):
        headers = dict(headers or {})
        if session:
            headers["Authorization"] = "Bearer " + session
        if key:
            headers["Idempotency-Key"] = key
        if isinstance(payload, bytes):
            headers["Content-Type"] = "text/csv"
        elif payload is not None:
            headers["Content-Type"] = "application/json"
            payload = json.dumps(payload).encode("utf-8")
        call = Request(f"http://127.0.0.1:{port}{path}", method=method, data=payload, headers=headers)
        try:
            with LOCAL_HTTP.open(call, timeout=8) as response:
                content = response.read(32769)
                if len(content) > 32768:
                    raise ValueError("local_response_too_large")
                return response.status, json.loads(content), response.headers.get("Idempotency-Replayed")
        except HTTPError as error:
            error.close()
            return error.code, {}, None

    def read_database(_, __, database, query):
        container = {"geography_db": geography_db, "evidence_db": evidence_db}[database]
        row, = (line for line in sql(container, database, query).splitlines() if line.startswith("{"))
        return json.loads(row)

    report = {"suite": "qa.four-owner-application-contract", "environment": "disposable CI fixture",
              "status": "failed", "same_commit_replayed": False}
    name = "qa.four-owner-application-contract"
    suite = ET.Element("testsuite", name=name, tests="1")
    case = ET.SubElement(suite, "testcase", classname=name, name="authenticated_repeat_and_storage")
    try:
        owner_token, outsider_token = tokens
        status, owner, _ = request("GET", ACCOUNT_PATH, owner_token)
        outsider_status, outsider, _ = request("GET", ACCOUNT_PATH, outsider_token)
        if status != 200 or outsider_status != 200:
            raise ValueError("local_fixture_accounts_required")
        status, draft, _ = request("POST", "/api/v1/studies", owner_token, str(uuid4()), STUDY)
        if status != 201 or draft.get("synthetic") is not True:
            raise ValueError("local_synthetic_draft_required")
        study = str(UUID(draft["id"]))
        account = str(UUID(owner["accountId"]))
        commit = "a" * 40
        data = {"commit": commit, "account_id": account, "study_id": study, "token": owner_token,
                "outsider_id": str(UUID(outsider["accountId"])), "outsider_token": outsider_token}
        result = exercise(request, data)
        if exercise(request, data) != result:
            raise ValueError("local_fixture_replay_changed")
        report["same_commit_replayed"] = True
        ids = fixture_ids(study, commit)
        counts = {
            GEOGRAPHY: geography_counts(None, None, study, account, ids, result, reader=read_database),
            EVIDENCE: evidence_counts(None, None, study, ids, result, reader=read_database),
        }
        if counts != {owner: dict.fromkeys(fields, 1) for owner, fields in COUNT_FIELDS.items()}:
            raise ValueError("local_fixture_durable_effect_count")
        report.update(status="passed", storage_counts=counts)
    except (AssertionError, KeyError, OSError, RuntimeError, subprocess.SubprocessError, TypeError, ValueError) as error:
        code = str(error) if type(error) is ValueError and re.fullmatch(r"[a-z_]{3,40}", str(error)) else type(error).__name__
        ET.SubElement(case, "failure", message=code)
        report["error"] = code
    suite.set("failures", str(int(report["status"] == "failed")))
    output.mkdir(parents=True, exist_ok=True)
    (output / "qa-harness-contract.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    ET.ElementTree(suite).write(output / "qa-harness-contract-junit.xml", encoding="utf-8", xml_declaration=True)
    if report["status"] != "passed":
        raise AssertionError(f"Four-owner QA application contract failed: {report['error']}")
    print("Four-owner QA application contract passed twice against disposable PostgreSQL and PostGIS.")



def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--seconds', choices=(10, 30, 60), default=30, type=int)
    parser.add_argument('--output', default=ROOT / '.local' / 'ci' / 'ms04-load', type=Path)
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--skip-build', action='store_true')
    parser.add_argument('--verify-qa-e2e', action='store_true', help='Also run the QA application contract in the local fixture')
    args = parser.parse_args()
    workload = partial(evidence_load, output=args.output.resolve(), seconds=args.seconds, verify_qa_e2e=args.verify_qa_e2e)
    run_fixture(not args.skip_build, args.offline, evidence_workload=workload)


if __name__ == '__main__':
    main()
