"""Exercise MS-07 through MS-01 with synthetic owners and seven disposable services."""
import argparse
from datetime import datetime, timedelta, timezone
from functools import partial
from pathlib import Path
from uuid import uuid4

from load_workload import run_load
from test_geography import ROOT, http, main


PUBLIC = '/api/v1/public/surveys/'
OWNERS = [('prices', 'products-prices'), ('suppliers', 'suppliers-quotes'), ('surveys', 'surveys')]


def acceptance(port, tokens, studies, _provider_port, _password, *, output, service_count=7):
    auth = [{'Authorization': 'Bearer ' + token} for token in tokens]
    root = '/api/v1/studies/' + studies[0]
    path = root + '/surveys'
    revision = http(port, root + '/geography/scope', 200, headers=auth[0])[0]['revision']
    pins = {**auth[0], 'X-Study-Version': str(revision['studyVersion']),
            'X-Study-Control-Epoch': str(revision['controlEpoch']),
            'X-Study-Scope': revision['scopeReference'], 'X-Study-Scope-Version': str(revision['scopeVersion'])}

    def post(route, body, status=200, headers=pins):
        return http(port, route, status, body, headers)[0]

    def get(route, status=200, owner=0):
        return http(port, route, status, headers=auth[owner])[0]

    def public(route, body, status=200):
        return post(PUBLIC + route, body, status, {})

    http(port, path, 401)
    public('form', {'token': 'x' * 43, 'owner': str(uuid4())}, 400)
    public('form', {'token': 'x' * (128 * 1024)}, 413)
    get(path, 404, 1)
    assert get(path)['items'] == []
    content = {'title': 'Synthetic survey',
               'questions': [{'prompt': 'Preferred time?', 'type': 'SINGLE_CHOICE',
                              'purpose': 'Compare visits', 'rationale': 'Schedule', 'mandatory': True,
                              'options': ['Morning', 'Afternoon']}],
               'recruitment': {'audience': 'Customers', 'method': 'Voluntary invitation',
                               'responseTarget': 50, 'samplingRationale': 'Bounded exercise'}}
    post(path, {'content': content}, 400, auth[0])
    post(path, {'content': content}, 409, {**pins, 'X-Study-Control-Epoch': '99999'})
    post(path, {'content': content}, 404, {**pins, **auth[1]})
    post(path, {'content': content, 'owner': str(uuid4())}, 400)
    draft = post(path, {'content': content}, 201)
    assert draft['version'] == 1 and draft['studyId'] == studies[0]
    item = path + '/' + draft['id']
    get(item, 404, 1)
    assert get(item)['content']['title'] == content['title']
    content['title'] = 'Revised survey'
    assert post(item + '/edit', {'version': 1, 'content': content})['version'] == 2
    now = datetime.now(timezone.utc)
    window = {'version': 2, 'opensAt': (now - timedelta(minutes=1)).isoformat(),
              'closesAt': (now + timedelta(hours=1)).isoformat(), 'noticeVersion': 'v1'}
    post(item + '/publish', window, 409)
    post(item + '/approve', {'version': 1, 'audienceConfirmed': True}, 409)
    post(item + '/approve', {'version': 2, 'audienceConfirmed': True})
    post(item + '/edit', {'version': 2, 'content': content}, 409)
    token = post(item + '/publish', window)['token']
    assert len(token) == 43
    assert get(path)['items'][0]['status'] == 'PUBLISHED'
    get(item + '/summary', 404, 1)
    public('form', {'token': 'x' * 43}, 404)
    form = public('form', {'token': token})
    assert set(form) == {'prompts', 'version', 'title', 'noticeVersion'}
    assert form['title'] == content['title'] and form['version'] == 2
    record = {'version': 2, 'noticeVersion': 'v1', 'accepted': True, 'requestId': str(uuid4()),
              'answers': [{'position': 1, 'values': ['Morning']}]}

    def submit(value, status=200):
        return public('responses', {'token': token, 'submission': value}, status)

    submit(dict(record, accepted=False), 400)
    submit(dict(record, noticeVersion='v0'), 400)
    receipt = submit(record)
    assert receipt['id'] and submit(record) == receipt
    submit(dict(record, answers=[{'position': 1, 'values': ['Afternoon']}]), 409)
    assert get(item + '/summary')['received'] == 1
    print('PASS seven services: owner, revision, publication, notice, private results and retry', flush=True)

    def invoke(_, op):
        if op == 'response':
            assert submit(dict(record, requestId=str(uuid4())))['id']
        elif op == 'replay':
            assert submit(record) == receipt
        elif op == 'form':
            assert public('form', {'token': token}) == form
        elif op == 'foreign':
            get(item + '/summary', 404, 1)
        else:
            assert get(item + '/summary')['received'] >= 1

    def verify():
        summary = get(item + '/summary')
        return {'exactResponses': summary['received'] == 21, 'excluded': summary['excluded'] == 0,
                'denominator': summary['questions'][0]['denominator'] == 21,
                'votes': summary['questions'][0]['options'][0]['votes'] == 21}

    run_load(output, 'survey-network-local', ('response', 'replay', 'form', 'foreign', 'summary'),
             invoke, verify, duration=20, rps=5, metadata={'services': service_count, 'owners': 2})
    post(item + '/close', {})
    submit(dict(record, requestId=str(uuid4())), 404)
    public('form', {'token': token}, 404)
    assert all(verify().values())
    print('PASS survey close prevents public access and preserves counts', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, default=ROOT / '.local' / 'survey-load')
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--no-build', action='store_true')
    args = parser.parse_args()
    main(not args.no_build, args.offline, dashboard_workload=partial(acceptance, output=args.output), owners=OWNERS)
