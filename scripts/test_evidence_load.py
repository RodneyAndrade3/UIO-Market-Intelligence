"""Exercise MS-04 over the authenticated REST facade with disposable service stores."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from functools import partial
import json
from pathlib import Path
from threading import Barrier
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from uuid import UUID, uuid4

from load_workload import run_load
from test_geography import ROOT, main as run_fixture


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


def evidence_load(_folder, port, tokens, studies, sql, evidence_db, geography_db, *, output, seconds):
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--seconds', choices=(10, 30, 60), default=30, type=int)
    parser.add_argument('--output', default=ROOT / '.local' / 'ci' / 'ms04-load', type=Path)
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--skip-build', action='store_true')
    args = parser.parse_args()
    workload = partial(evidence_load, output=args.output.resolve(), seconds=args.seconds)
    run_fixture(not args.skip_build, args.offline, evidence_workload=workload)


if __name__ == '__main__':
    main()
