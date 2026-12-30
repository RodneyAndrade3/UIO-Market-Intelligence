"""Verify enabled evidence destinations and study isolation with disposable databases."""
import argparse
from pathlib import Path
from uuid import uuid4

from load_workload import run_load
from test_geography import http
from test_evidence_load import OwnerEvidence, run_fixture


def set_rights(owner, source, version, **changes):
    rights = dict(storage=True, display=True, redistribution=True, modelUse=False,
                  approvalReference='synthetic-local', validUntil=None, revoked=False)
    owner.request('PUT', f'/evidence/sources/{source}/rights', 200, {
        'expectedVersion': version, 'rights': {**rights, **changes},
    })


def publish(owner, value, *, source=None, check_rights=False):
    source = source or owner.manual_source
    item = str(uuid4())
    owner.request('PUT', f'/evidence/items/{item}', 200, {'sourceId': source, 'value': value})
    command = owner.queue(item)
    if check_rights:
        set_rights(owner, source, 1, display=False)
        owner.request('POST', f'/evidence/publications/{command}/dispatch', 403)
        set_rights(owner, source, 2)
    receipt = owner.dispatch(command)
    assert owner.dispatch(command) == receipt
    assert receipt['items'][0]['evidenceId'] == item
    return receipt


def check_load(owner, other, route, detail, count, output):
    collection = '/' + route
    baseline = owner.request('GET', detail, 200)

    def invoke(_, operation):
        if operation == 'list':
            assert owner.request('GET', collection, 200)['total'] == count
        elif operation == 'detail':
            assert owner.request('GET', detail, 200) == baseline
        else:
            other.request('GET', detail, 404, study=owner.study)

    def verify():
        return {'stable_result': owner.request('GET', detail, 200) == baseline,
                'isolated_owner': other.request('GET', collection, 200)['total'] == 0}

    run_load(output / route, route, ('list', 'detail', 'detail', 'isolation'), invoke, verify,
             duration=30, rps=4, workers=4)


def verify_prices(owner, other):
    secondary = owner.source('MANUAL')
    expected = set()
    for amount in [1, 2, 3, None]:
        establishment = owner.dispatch(owner.queue(owner.enter()))['items'][0]['ownerRecordId']
        value = dict(product='Synthetic beans', presentation='Bag', category='Food', characteristics='Dry',
                     quantity=1, unit='kg', currency='USD', amount=amount, establishmentId=establishment,
                     promotion=False, taxStatus='INCLUDED', unknownReason='Unavailable' if amount is None else None)
        receipt = publish(owner, {'price': value}, check_rights=not expected,
                          source=secondary if amount in (2, 3) else owner.manual_source)
        expected.add(receipt['items'][0]['ownerRecordId'])
    page = owner.request('GET', '/prices', 200)
    assert page['total'] == 4 and {row['priceId'] for row in page['items']} == expected
    query = '/prices/compare?productId=' + page['items'][0]['productId'] + '&unit=kg'
    comparison = owner.request('GET', query, 200)
    assert comparison['n'] == 3 and comparison['mean'] == comparison['median'] == 2
    assert comparison['exclusions'] == {'UNKNOWN_AMOUNT': 1}
    owner.request('GET', '/prices?size=0', 400)
    other.request('GET', query, 404, study=owner.study)
    assert other.request('GET', '/prices', 200)['total'] == 0
    set_rights(owner, owner.manual_source, 3, revoked=True)
    owner.request('POST', f"/evidence/publications/{receipt['commandId']}/dispatch", 403)
    visible = [row for row in page['items'] if row['sourceId'] == secondary]
    for index, row in enumerate(visible):
        partial = owner.request('GET', f'/prices?page={index}&size=1', 200)
        assert partial['total'] == 2 and partial['items'] == [row]
    reduced = owner.request('GET', query, 200)
    assert reduced['total'] == reduced['n'] == 2 and reduced['mean'] == reduced['median'] == 2.5
    assert reduced['exclusions'] == {} and [r['priceId'] for r in reduced['items']] == [r['priceId'] for r in visible]
    set_rights(owner, secondary, 1, redistribution=False)
    empty = owner.request('GET', '/prices', 200)
    assert empty['total'] == 0 and empty['items'] == []
    owner.request('GET', query, 404)
    set_rights(owner, secondary, 2)
    set_rights(owner, owner.manual_source, 4)
    assert owner.dispatch(receipt['commandId']) == receipt
    assert owner.request('GET', '/prices', 200) == page
    assert owner.request('GET', query, 200) == comparison
    print('PASS MS-05 price visibility, comparison, pagination, revocation, replay and isolation')
    return query


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('destinations', nargs='+', choices=['prices', 'suppliers'])
    parser.add_argument('--load-output', type=Path)
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--no-build', action='store_true')
    args = parser.parse_args()

    services = {'prices': 'products-prices', 'suppliers': 'suppliers-quotes'}
    destinations = [(key, services[key]) for key in dict.fromkeys(args.destinations)]

    def verify(_folder, port, tokens, studies, _sql, _evidence_db, _geography_db):
        for route, _ in destinations:
            http(port, f'/api/v1/studies/{studies[0]}/{route}', 401)
            owner, other = [OwnerEvidence(port, token, study) for token, study in zip(tokens, studies, strict=True)]
            if route == 'prices':
                detail = verify_prices(owner, other)
                count = 4
            else:
                from verify_suppliers import verify_suppliers
                detail = verify_suppliers(owner, other, publish, set_rights)
                count = 3
            if args.load_output:
                check_load(owner, other, route, detail, count, args.load_output)

    run_fixture(not args.no_build, args.offline, evidence_workload=verify, owners=destinations)


if __name__ == '__main__':
    main()
