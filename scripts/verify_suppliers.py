from datetime import datetime, timedelta, timezone
from uuid import uuid4


def verify_suppliers(owner, other, publish, set_rights):
    secondary = owner.source('MANUAL')
    expiry = (datetime.now(timezone.utc).date() + timedelta(days=10)).isoformat()
    for i, amount in enumerate([10, 20, None]):
        value = dict(name=f'Synthetic vendor {i}', input='Beans', location='Quito', coverage='Quito',
                     contactReference=f'contact:{uuid4()}', unit='kg', minimumQuantity=1, currency='USD',
                     amount=amount, unknownReason='Awaiting quote' if amount is None else None,
                     validThrough=expiry, delivery='Pickup', conditions='Prepaid',
                     confirmationReference=f'quote:{uuid4()}' if amount is not None else None)
        receipt = publish(owner, {'supplier': value}, check_rights=i == 0,
                          source=secondary if i == 1 else owner.manual_source)
        if i == 1:
            # Same business, separate terms and source. Its private history must disappear too.
            mixed = '/suppliers/' + receipt['items'][0]['ownerRecordId']
            publish(owner, {'supplier': dict(value, input='Tea', amount=30)})
    page = owner.request('GET', '/suppliers?input=Beans', 200)
    assert page['total'] == 3 and len(page['suppliers']) == 3
    assert any(group['count'] == 2 and group['average'] == 15 for group in page['comparisons'])
    quotes = [row['quotes'][0] for row in page['suppliers']]
    assert sum(q['kind'] == 'CONFIRMED_QUOTE' for q in quotes) == 2
    assert any(q['kind'] == 'QUOTE_NEEDED' and q['amount'] is None for q in quotes)
    path = '/suppliers/' + page['suppliers'][0]['supplierId']
    assert len(owner.request('GET', path, 200)['history']) == 1
    partial = owner.request('GET', '/suppliers?input=Beans&limit=1&offset=1', 200)
    assert partial['total'] == 3 and partial['suppliers'] == page['suppliers'][1:2]
    assert partial['comparisons'] == page['comparisons']
    owner.request('GET', '/suppliers?limit=0', 400)
    owner.request('GET', '/suppliers?offset=-1', 400)
    other.request('GET', '/suppliers', 404, study=owner.study)
    other.request('GET', path, 404, study=owner.study)
    assert other.request('GET', '/suppliers', 200)['total'] == 0
    original = owner.request('GET', mixed, 200)
    assert len(original['history']) == 2
    set_rights(owner, owner.manual_source, 3, revoked=True)
    owner.request('POST', f"/evidence/publications/{receipt['commandId']}/dispatch", 403)
    owner.request('GET', path, 404)
    restricted = owner.request('GET', '/suppliers?limit=1', 200)
    assert restricted['total'] == 1 and restricted['suppliers'] == [page['suppliers'][1]]
    assert len(restricted['comparisons']) == 1
    assert restricted['comparisons'][0]['count'] == 1 and restricted['comparisons'][0]['average'] == 20
    detail = owner.request('GET', mixed, 200)
    assert detail['quotes'] == detail['history'] == page['suppliers'][1]['quotes']
    assert owner.request('GET', '/suppliers?input=Tea', 200)['total'] == 0
    set_rights(owner, secondary, 1, validUntil='2020-01-01T00:00:00Z')
    empty = owner.request('GET', '/suppliers', 200)
    assert empty['total'] == 0 and empty['suppliers'] == empty['comparisons'] == []
    owner.request('GET', mixed, 404)
    set_rights(owner, secondary, 2)
    set_rights(owner, owner.manual_source, 4)
    assert owner.dispatch(receipt['commandId']) == receipt
    assert owner.request('GET', '/suppliers?input=Beans', 200) == page
    assert owner.request('GET', mixed, 200) == original
    print('PASS MS-06 quote visibility, history, comparison, revocation, replay and isolation')
    return path
