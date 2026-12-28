"""Nine local services, synthetic owners and private PDF transfer through MS-01."""
import argparse
from hashlib import sha256
import json
import os
from urllib.request import Request

from test_commercial import set_rights, verify_prices
from test_evidence_load import OwnerEvidence, LOCAL_HTTP
from test_geography import http, main, run
from test_surveys import OWNERS


def journey(port, tokens, studies, provider_port, password):
    owner, other = (OwnerEvidence(port, token, study) for token, study in zip(tokens, studies, strict=True))
    root = '/reports'
    http(port, '/api/v1/studies/' + owner.study + root, 401, {})
    other.request('POST', root, 404, {}, study=owner.study)
    owner.request('POST', root, 400, {'actor': 'forged'})
    verify_prices(owner, other)
    plan = owner.request('POST', '/analysis/gaps/assess', 200, {})['plan']
    owner.request('GET', root + '/last', 404)
    first = owner.request('POST', root, 200, {})
    assert first['status'] == 'DRAFT' and first['current']['version'] == 1
    path = root + '/' + first['reportId']

    def post(action, body, status=200, caller=owner):
        return caller.request('POST', path + '/' + action, status, body, study=owner.study)

    expected = {'expected': first['current']}
    post('export', expected, 409)
    post('review', dict(expected, confirmed=False), 400)
    post('review', {'expected': dict(first['current'], digest='0' * 64), 'confirmed': True}, 409)
    notes = [{'topic': 'PRICES', 'text': 'Comentario del propietario'}]
    second = post('edit', dict(expected, notes=notes))
    assert second['current']['version'] == 2 and second['revision']['content']['humanEdits'] == notes
    assert first['revision']['content']['sections'] == second['revision']['content']['sections']
    assert owner.request('GET', path + '/versions/1', 200) == first
    post('edit', dict(expected, notes=notes), 409)
    expected = {'expected': second['current']}
    reviewed = post('review', dict(expected, confirmed=True))
    assert reviewed['status'] == 'REVIEWED' and reviewed['current'] == second['current']
    assert owner.request('GET', root + '/last', 200) == reviewed
    print('PASS owner-only reports, exact edit and review, revision history and immutable findings', flush=True)

    post('export', expected, 404, other)
    ticket = post('export', expected)['ticket']
    post('download', dict(ticket=ticket, offset=0), 404, other)
    post('revoke', dict(ticket=ticket), 204)
    post('download', dict(ticket=ticket, offset=0), 404)
    offer = post('export', expected)
    url = owner.base + '/' + owner.study + path + '/download'
    data = bytearray()
    while len(data) < offer['size']:
        body = {'ticket': offer['ticket'], 'offset': len(data)}
        request = Request(url, method='POST', data=json.dumps(body).encode(),
                          headers={**owner.headers, 'Content-Type': 'application/json'})
        with LOCAL_HTTP.open(request, timeout=16) as response:
            assert response.headers.get_content_type() == 'application/octet-stream'
            assert 'no-store' in response.headers['Cache-Control']
            chunk = response.read()
            assert len(chunk) == min(1024 * 1024, offer['size'] - len(data))
            data.extend(chunk)
    assert data.startswith(b'%PDF-') and sha256(data).hexdigest() == offer['sha256']
    post('download', body, 404)
    print('PASS approved PDF bytes, private ticket, revocation, digest and replay rejection', flush=True)

    ticket = post('export', expected)['ticket']
    source = next(row['source'] for row in plan['cut']['observations'] if row['topic'] == 'PRICES')
    set_rights(owner, source['id'], source['version'], revoked=True)
    post('download', dict(ticket=ticket, offset=0), 404)
    post('export', expected, 404)
    print('PASS revoked MS-04 source blocks download and fresh export', flush=True)
    run(['node', 'scripts/dashboard_surveys.cjs', '--reports'], env={
        **os.environ, 'ACCOUNTS_PORT': str(port), 'PROVIDER_PORT': str(provider_port),
        'SYNTHETIC_PASSWORD': password,
    })


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--no-build', action='store_true')
    parser.add_argument('--offline', action='store_true')
    args = parser.parse_args()
    main(not args.no_build, args.offline, dashboard_workload=journey,
         owners=[*OWNERS, ('analysis', 'analysis'), ('reports', 'reports')])
