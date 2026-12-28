"""Eight-service owner journey via MS-01. Synthetic accounts and loopback stores only."""
import argparse
import os
from uuid import uuid4

from test_commercial import publish, set_rights, verify_prices
from test_evidence_load import OwnerEvidence
from test_geography import ROOT, http, main, run
from test_surveys import OWNERS, acceptance
from verify_suppliers import verify_suppliers


def journey(port, tokens, studies, provider_port, password):
    def fixtures():
        return [OwnerEvidence(port, token, study) for token, study in zip(tokens, studies, strict=True)]

    owner, other = fixtures()
    path = '/analysis/gaps'

    def assess():
        return owner.request('POST', path + '/assess', 200, {})

    def read(plan, status=200, caller=owner):
        key = plan['cut']['key']
        route = f"{path}?studyVersion={key['studyVersion']}&evidenceVersion={key['evidenceVersion']}"
        return caller.request('GET', route, status, study=owner.study)

    def decide(plan, action, status=200, caller=owner, **changes):
        key = plan['cut']['key']
        body = dict(studyVersion=key['studyVersion'], evidenceVersion=key['evidenceVersion'],
                    expectedRevision=plan['revision'], topic='CUSTOMERS', action=action)
        return caller.request('POST', path + '/decisions', status, {**body, **changes}, study=owner.study)

    # Identity, scope and evidence come only from authorized server sources.
    root = f'/api/v1/studies/{owner.study}'
    http(port, root + path + '/assess', 401, {})
    http(port, root + path + '/assess', 400, {}, {'Authorization': 'Bearer ' + tokens[0]})
    http(port, root + path + '/assess', 409, {}, {**owner.headers, 'X-Study-Control-Epoch': '99999'})
    for forged in [{'cut': {}}, {'actor': str(uuid4())}, {'observations': []}]:
        owner.request('POST', path + '/assess', 400, forged)
    other.request('POST', path + '/assess', 404, {}, study=owner.study)
    first = assess()
    plan = first['plan']
    assert 'suggestedSurvey' not in first and read(plan) == first
    assert plan['cut']['key']['studyId'] == owner.study and plan['cut']['context']['coverage'] == 'SYNTHETIC'
    assert not plan['cut']['observations']
    assert {r['gap']['topic'] for r in plan['recommendations']} == {
        'COMPETITION', 'CUSTOMERS', 'PRODUCTS', 'PRICES', 'SUPPLIERS'}
    http(port, root + path + '/decisions', 401, {})
    http(port, root + path + '?studyVersion=1&evidenceVersion=0', 401)
    read(plan, 404, other)
    decide(plan, 'ACCEPT', 404, other)
    decide(plan, 'COMPLETE', 409, text='premature')
    decide(plan, 'ACCEPT', 400, actor=str(uuid4()))
    print('PASS authenticated private cut, owner isolation and forged cut rejection', flush=True)

    # Exercise MS-07 via the same real gateway, including notice acceptance, replay and closure.
    acceptance(port, tokens, studies, provider_port, password, output=ROOT / '.local' / 'gap-survey-load',
               service_count=8)
    baseline = owner.request('GET', '/surveys', 200)
    edited = decide(plan, 'EDIT', text='Ask local customers')['plan']
    assert edited['revision'] == plan['revision'] + 1
    decide(plan, 'ACCEPT', 409)
    accepted = decide(edited, 'ACCEPT')
    proposal = accepted['suggestedSurvey']
    assert len(proposal['questions']) == 2 and proposal['recruitment']['responseTarget'] is None
    assert owner.request('GET', '/surveys', 200) == baseline
    saved = owner.request('POST', '/surveys', 201, {'content': proposal})
    assert saved['version'] == 1 and saved['studyId'] == owner.study
    summaries = owner.request('GET', '/surveys', 200)['items']
    assert next(row['status'] for row in summaries if row['id'] == saved['id']) == 'DRAFT'
    started = decide(accepted['plan'], 'START')['plan']
    decide(started, 'COMPLETE', 400)
    completed = decide(started, 'COMPLETE', text='Owner reviewed an unpublished draft')
    assert 'suggestedSurvey' not in completed and assess() == completed
    print('PASS accepted customer suggestion, explicit MS-07 draft, no automatic publication and revision fencing', flush=True)

    # Reuse price and supplier acceptance fixtures, including MS-03 publication and MS-04 rights.
    verify_prices(owner, other)
    suppliers, empty = fixtures()
    verify_suppliers(suppliers, empty, publish, set_rights)
    decide(completed['plan'], 'DISMISS', 409, topic='PRICES')
    current = assess()['plan']
    assert current['cut']['key']['evidenceVersion'] > plan['cut']['key']['evidenceVersion']
    assert read(completed['plan'])['plan']['superseded']
    rows = current['cut']['observations']
    assert {'PRICES', 'SUPPLIERS', 'COMPETITION'} <= {row['topic'] for row in rows}
    assert all(row['accepted'] and row['studyId'] == owner.study for row in rows)
    assert any(row['topic'] == 'PRICES' and row['price']['amount'] is None for row in rows)
    assert 'CUSTOMERS' in {r['gap']['topic'] for r in current['recommendations']}
    assert all(row['topic'] != 'CUSTOMERS' for row in rows)
    print('PASS authorized MS-04 observations after MS-05 and MS-06 publications, stale evidence rejection', flush=True)

    linked = next(row for row in rows if row['topic'] == 'COMPETITION' and not row['conflicting'])
    accepted = decide(current, 'ACCEPT', topic='COMPETITION')['plan']
    started = decide(accepted, 'START', topic='COMPETITION')['plan']
    ref = linked['evidence']
    decide(started, 'COMPLETE', 400, topic='COMPETITION', evidenceId=ref['id'], evidenceRevision=ref['version'] + 1)
    linked_plan = decide(started, 'COMPLETE', topic='COMPETITION', evidenceId=ref['id'],
                         evidenceRevision=ref['version'])['plan']
    assert read(linked_plan)['plan'] == linked_plan
    source = linked['source']
    set_rights(owner, source['id'], source['version'], revoked=True)
    read(linked_plan, 404)
    decide(linked_plan, 'ACCEPT', 409)
    print('PASS evidence revision binding and revoked source blocks plan reads and decisions', flush=True)

    run(['node', 'scripts/dashboard_surveys.cjs', '--gaps'], env={
        **os.environ, 'ACCOUNTS_PORT': str(port), 'PROVIDER_PORT': str(provider_port),
        'SYNTHETIC_PASSWORD': password,
    })


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--no-build', action='store_true')
    parser.add_argument('--offline', action='store_true')
    args = parser.parse_args()
    main(not args.no_build, args.offline, dashboard_workload=journey, owners=[*OWNERS, ('analysis', 'analysis')])
