"""Exercise the geography increment with real services, PostGIS and synthetic identities."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import UUID, uuid4

from ci_retry import run as run_gradle
from load_workload import run_load
from study_tls import generate

ROOT = Path(__file__).resolve().parents[1]
ISSUER = 'https://foundation.synthetic.invalid/auth/v1'
STUDY = {'businessIdea': 'Synthetic cafe', 'objective': 'Review nearby synthetic competitors',
         'geographicReference': 'synthetic:quito-pilot', 'geographicVersion': 1}
SERVICES = ('studies', 'geography-competition', 'accounts-access')


def run(args, **kwargs):
    return subprocess.run(args, cwd=ROOT, check=True, **kwargs)


def gradle(service, *tasks, offline=False, env=None):
    project = ROOT / 'services' / service
    wrapper_root = ROOT / 'services' / 'studies' if service in ('analysis', 'reports', 'audit-retention') else project
    wrapper = wrapper_root / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
    command = [str(wrapper), '-p', str(project), '--console=plain']
    if offline:
        command.append('--offline')
    run_gradle([*command, *tasks], cwd=ROOT, env=env)


def http(port, path, status, body=None, headers=None):
    request = Request(f'http://127.0.0.1:{port}{path}',
                      data=None if body is None else json.dumps(body).encode(),
                      headers={'Content-Type': 'application/json', **(headers or {})})
    try:
        with urlopen(request, timeout=16) as response:
            actual, content, received = response.status, response.read(), response.headers
    except HTTPError as error:
        actual, content, received = error.code, error.read(), error.headers
    expected = status if isinstance(status, tuple) else (status,)
    assert actual in expected, f'{path}: expected HTTP {status}, got {actual}: {content[:250]!r}'
    return (json.loads(content) if content else None), received


def wait(check, name):
    end = time.monotonic() + 90
    while time.monotonic() < end:
        try:
            if check():
                return
        except (OSError, AssertionError):
            pass
        time.sleep(0.5)
    raise RuntimeError(f'{name} failed to become ready')


def port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=12)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)


def real_area(api):
    center = dict(latitude=-0.183873, longitude=-78.484703)
    location = dict(**center, radiusM=750)
    payload = {**STUDY, 'geographicReference': 'owner:quito', 'location': location}
    for bad in [None, {}, dict(location, latitude=1), dict(location, longitude=-80), dict(location, radiusM=99),
                dict(location, radiusM=3001), dict(location, radiusM=100.5), dict(location, longitude='-78.48')]:
        api('', 400, body=dict(payload, location=bad), key='bad-area')
    api('', 400, body=dict(STUDY, location=location), key='fixture-override')
    api('', 400, body=dict(STUDY, geographicReference='owner:quito'), key='missing-area')
    study = api('', 201, body=payload, key='owner-area')[0]
    assert not study['synthetic'] and study['geographicStatus'] == 'OWNER_SELECTED'
    assert api('', 200, body=payload, key='owner-area')[0] == study
    api('', 409, body=dict(payload, location=dict(location, radiusM=751)), key='owner-area')
    path = f"/{study['id']}/geography"
    api(path + '/scope', 404, owner=1)
    scope = api(path + '/scope', 200)[0]
    assert scope['center'] == center and scope['maxRadiusM'] == 750 and not scope['synthetic']
    pins = {'X-Study-Version': '1', 'X-Study-Control-Epoch': '1', 'X-Study-Scope': 'owner:quito',
            'X-Study-Scope-Version': '1'}
    query = dict(center=center, radiusM=750, activityCode='cafeteria')
    def search(status, key, **changes):
        return api(path + '/discoveries', status, body=dict(query, **changes), key=key, extra=pins)[0]
    search(400, 'over-radius', radiusM=751)
    search(400, 'overlap', center=dict(center, latitude=-0.185))
    empty = search(201, 'empty-owner')
    assert empty['outcome'] == 'EMPTY' and not empty['source']['synthetic']
    place = dict(name='Local de prueba', activityCode='cafeteria', sourceReference='Owner test',
                 position=dict(center, latitude=-0.186))
    api(path + '/establishments', 400, body=dict(place, position=dict(center, latitude=-0.2)), key='outside', extra=pins)
    saved = api(path + '/establishments', 201, body=place, key='inside', extra=pins)[0]
    assert not search(201, 'small', radiusM=100)['matches']
    result = search(201, 'full')
    assert result['outcome'] == 'SUCCEEDED' and result['matches'][0]['establishmentId'] == saved['id']
    assert len(api(path + '/establishments', 200)[0]['items']) == 1
    print('PASS owner-selected WGS84 scope, replay, isolation and PostGIS containment', flush=True)


def geography_load(api, sql, geography_db, output):
    operations = ('create', 'read', 'replay', 'read', 'foreign_read',
                  'replay', 'read', 'read', 'replay', 'read')
    duration, rps = 30, 5
    study_ids = [str(UUID(api('', 201, owner=owner, body=STUDY, key='load-study')[0]['id']))
                 for owner in range(2)]
    paths = [f'/{study}/geography' for study in study_ids]
    fixtures = []
    for owner, path in enumerate(paths):
        scope, _ = api(path + '/scope', 200, owner=owner)
        revision = scope['revision']
        headers = {'X-Study-Version': str(revision['studyVersion']),
                   'X-Study-Control-Epoch': str(revision['controlEpoch']),
                   'X-Study-Scope': revision['scopeReference'],
                   'X-Study-Scope-Version': str(revision['scopeVersion'])}
        body = dict(center=scope['center'], radiusM=100, activityCode=scope['activityCode'])
        fixtures.append((body, headers))

    def discover(owner, key, status):
        body, headers = fixtures[owner]
        value, received = api(paths[owner] + '/discoveries', status, owner=owner,
                              body=body, key=key, extra=headers)
        assert value['studyId'] == study_ids[owner] and value['outcome'] == 'SUCCEEDED'
        assert value['source']['synthetic'] and value['coverage']['outboundRequests'] == 0
        assert {item['featureId'] for item in value['matches']} == {'cafe-1', 'campus-1'}
        return value, received

    baseline = [discover(owner, 'load-baseline', 201)[0] for owner in range(2)]

    def owner_at(index):
        cycle, slot = divmod(index, len(operations))
        return (cycle + slot) % len(study_ids)

    def invoke(index, operation):
        owner = owner_at(index)
        if operation == 'create':
            discover(owner, f'load-new-{index}', 201)
        elif operation == 'replay':
            repeated, headers = discover(owner, 'load-baseline', 200)
            assert repeated == baseline[owner] and headers['Idempotency-Replayed'] == 'true'
        elif operation == 'read':
            found, _ = api(f"{paths[owner]}/discoveries/{baseline[owner]['id']}", 200, owner=owner)
            assert found == baseline[owner]
        else:
            foreign = 1 - owner
            api(f"{paths[foreign]}/discoveries/{baseline[foreign]['id']}", 404, owner=owner)

    def verify():
        with ThreadPoolExecutor(max_workers=4) as pool:
            concurrent = [pool.submit(discover, 0, 'load-same-key', (200, 201)) for _ in range(4)]
            complete = [future.result() for future in concurrent]
        same_result = all(data == complete[0][0] for data, _ in complete)
        replay_count = sum(headers.get('Idempotency-Replayed') == 'true' for _, headers in complete)
        persisted = []
        for owner, study in enumerate(study_ids):
            planned_creates = sum(operations[i % len(operations)] == 'create' and owner_at(i) == owner
                                  for i in range(duration * rps))
            expected = planned_creates + 1 + (owner == 0)
            rows = int(sql(geography_db, 'geography_db', f"""SELECT count(*) FROM geography.discovery
                WHERE study_id = '{study}'"""))
            receipts = sql(geography_db, 'geography_db', f"""SELECT count(*), count(DISTINCT response->>'id')
                FROM geography.operation_receipt WHERE study_id = '{study}' AND operation = 'discover'""")
            persisted.append(rows == expected and receipts == f'{expected}|{expected}')
        return {'concurrent_first_submission_commits_once': same_result and replay_count == 3,
                'one_receipt_per_committed_discovery': all(persisted)}

    run_load(output, 'ms03-geography-load', operations, invoke, verify, duration=duration, rps=rps,
             metadata={'syntheticOwners': 2, 'dataStore': 'PostGIS', 'transport': 'REST and gRPC/mTLS',
                       'externalGeographyCalls': 0,
                       'quota': {'newDiscoveriesPerStudy': 20, 'newDiscoveriesPerOwner': 40,
                                 'maximumNewDiscoveriesInLoadFixturePerStudy': 10}})


def main(build, offline, load_output_dir=None, evidence_workload=None, dashboard_workload=None, owners=(), audit_workload=None):
    with_evidence = evidence_workload or dashboard_workload or audit_workload
    if build:
        services = (*SERVICES, 'sources-evidence') if with_evidence else SERVICES
        for service in (*services, *(name for _, name in owners)):
            gradle(service, 'check', 'bootJar', offline=offline)
    scratch = ROOT / '.local'
    scratch.mkdir(exist_ok=True)
    folder = Path(tempfile.mkdtemp(prefix='geography-', dir=scratch))
    tls = generate(folder / 'tls')
    password = secrets.token_hex(24)
    suffix = uuid4().hex[:10]
    users = [dict(account=str(uuid4()), subject=str(uuid4()), identity=str(uuid4()), email=f'owner{i}@example.test')
             for i in range(3 if audit_workload else 2)]
    print(f'Geography acceptance logs: {folder}', flush=True)

    with ExitStack() as clean:
        def container(kind, internal_port, image, settings, *, options=(), command=()):
            name = f'uio-geography-test-{kind}-{suffix}'
            env = {**os.environ, **settings}
            run(['docker', 'run', '-d', '--rm', '--name', name, '-p', f'127.0.0.1::{internal_port}',
                 *(word for key in settings for word in ('-e', key)), *options, image, *command],
                env=env, capture_output=True)
            clean.callback(subprocess.run, ['docker', 'rm', '-f', name], capture_output=True)
            binding = run(['docker', 'port', name, f'{internal_port}/tcp'], capture_output=True, text=True).stdout
            return name, int(binding.strip().rsplit(':', 1)[-1])

        def db(name, image='postgres:17.7-alpine'):
            container_name, local_port = container(name, 5432, image, {
                'POSTGRES_USER': 'test_owner', 'POSTGRES_PASSWORD': password, 'POSTGRES_DB': name})
            wait(lambda: subprocess.run(['docker', 'exec', container_name, 'pg_isready', '-h', '127.0.0.1',
                                         '-U', 'test_owner', '-d', name], capture_output=True).returncode == 0, name)
            return container_name, local_port

        def sql(container_name, database, statements):
            return run(['docker', 'exec', '-i', container_name, 'psql', '-U', 'test_owner', '-d', database,
                        '-At', '-v', 'ON_ERROR_STOP=1'], input=statements, capture_output=True, text=True).stdout.strip()

        accounts_db, accounts_db_port = db('accounts_db')
        _, studies_db_port = db('studies_db')
        geography_db, geography_db_port = db('geography_db', 'postgis/postgis:15-3.4-alpine')
        if with_evidence:
            evidence_db, evidence_db_port = db('evidence_db')
        _, provider_port = container('provider', 9000, 'node:22.22.2-alpine', {
            'SYNTHETIC_USERS': json.dumps(users), 'SYNTHETIC_PASSWORD': password,
            'SYNTHETIC_WEB_ORIGIN': 'http://127.0.0.1'}, options=(
                '--mount', f'type=bind,source={ROOT / "scripts/fixtures/foundation_provider.cjs"},target=/provider.cjs,readonly',
            ), command=('node', '/provider.cjs'))
        wait(lambda: http(provider_port, '/auth/v1/.well-known/jwks.json', 200)[0]['keys'], 'Synthetic provider')
        studies_grpc, geography_grpc, accounts_port, geography_port = (port() for _ in range(4))

        def service(name, database, db_port, identity, http_port, extra, label=None):
            env = {**os.environ, 'DB_URL': f'jdbc:postgresql://127.0.0.1:{db_port}/{database}',
                   'DB_USER': 'test_owner', 'DB_PASSWORD': password, 'SERVER_ADDRESS': '127.0.0.1',
                   'SERVER_PORT': str(http_port), 'SERVICE_CERTIFICATE': str(tls / f'{identity}.crt'),
                   'SERVICE_PRIVATE_KEY': str(tls / f'{identity}.key'), 'SERVICE_TRUST_CERTIFICATE': str(tls / 'ca.crt'),
                   **extra}
            jar = ROOT / 'services' / name / 'build' / 'libs' / f'{name}.jar'
            with (folder / f'{label or name}.log').open('w', encoding='utf-8') as log:
                process = subprocess.Popen(['java', '-Xmx256m', '-jar', str(jar)], cwd=ROOT,
                                           env=env, stdout=log, stderr=subprocess.STDOUT)
            clean.callback(stop, process)
            def ready():
                if process.poll() is not None:
                    raise RuntimeError(f'{name} exited with {process.returncode}. See {folder}.')
                if identity == 'reports':
                    with socket.create_connection(('127.0.0.1', int(extra['UIO_REPORTS_PORT'])), timeout=1):
                        return True
                return http(http_port, '/actuator/health/readiness', 200)[0]['status'] == 'UP'
            wait(ready, name)
            return process

        service('studies', 'studies_db', studies_db_port, 'studies', port(), {
            'STUDIES_GRPC_PORT': str(studies_grpc), 'UIO_DELIVERY_ENABLED': 'false', 'UIO_ENVIRONMENT': 'test'})
        def geography(scenario):
            return service('geography-competition', 'geography_db', geography_db_port, 'geography', geography_port, {
                'STUDIES_GRPC_HOST': 'localhost', 'STUDIES_GRPC_PORT': str(studies_grpc),
                'GEOGRAPHY_GRPC_PORT': str(geography_grpc), 'GEOGRAPHY_SOURCE_SCENARIO': scenario}, scenario)
        running = geography('COMPLETE')
        evidence_settings = {}
        if with_evidence:
            evidence_grpc = port()
            destinations = {}
            for identity, name in owners:
                database = identity + '_db'
                _, db_port = db(database)
                grpc = str(port())
                key = identity.upper()
                if identity == 'reports':
                    service(name, database, db_port, identity, 0, {
                        'SPRING_DATASOURCE_URL': f'jdbc:postgresql://127.0.0.1:{db_port}/{database}',
                        'SPRING_DATASOURCE_USERNAME': 'test_owner', 'SPRING_DATASOURCE_PASSWORD': password,
                        'UIO_REPORTS_TLS_DIR': str(tls), 'UIO_REPORTS_PORT': grpc,
                        'UIO_REPORTS_OBJECT_DIR': str(folder / 'private-pdf'),
                        'UIO_REPORTS_STUDIES_HOST': 'localhost', 'UIO_REPORTS_STUDIES_PORT': str(studies_grpc),
                        'UIO_REPORTS_ANALYSIS_HOST': 'localhost',
                        'UIO_REPORTS_ANALYSIS_PORT': evidence_settings['UIO_ANALYSIS_PORT']})
                    evidence_settings.update({'UIO_REPORTS_ENABLED': 'true', 'UIO_REPORTS_HOST': 'localhost',
                                              'UIO_REPORTS_PORT': grpc})
                    continue
                service(name, database, db_port, identity, port(), {
                    'STUDIES_GRPC_HOST': 'localhost', 'STUDIES_GRPC_PORT': str(studies_grpc),
                    'GEOGRAPHY_GRPC_HOST': 'localhost', 'GEOGRAPHY_GRPC_PORT': str(geography_grpc),
                    'EVIDENCE_GRPC_HOST': 'localhost', 'EVIDENCE_GRPC_PORT': str(evidence_grpc),
                    f'{key}_GRPC_PORT': grpc})
                if identity in ('surveys', 'analysis'):
                    evidence_settings[f'UIO_{key}_ENABLED'] = 'true'
                else:
                    destinations.update({f'{key}_GRPC_HOST': 'localhost', f'{key}_GRPC_PORT': grpc})
                evidence_settings.update({f'UIO_{key}_HOST': 'localhost', f'UIO_{key}_PORT': grpc})
            service('sources-evidence', 'evidence_db', evidence_db_port, 'evidence', port(), {
                'STUDIES_GRPC_HOST': 'localhost', 'STUDIES_GRPC_PORT': str(studies_grpc),
                'GEOGRAPHY_GRPC_HOST': 'localhost', 'GEOGRAPHY_GRPC_PORT': str(geography_grpc),
                'EVIDENCE_GRPC_PORT': str(evidence_grpc), **destinations})
            evidence_settings.update({'UIO_EVIDENCE_HOST': 'localhost', 'UIO_EVIDENCE_PORT': str(evidence_grpc)})
        if audit_workload:
            from test_audit_lookup import start_audit

            def audit_db(name, prefix):
                cid, binding = db(name)
                return cid, {prefix + 'DB_URL': f'jdbc:postgresql://127.0.0.1:{binding}/{name}',
                             prefix + 'DB_USER': 'test_owner', prefix + 'DB_PASSWORD': password}

            log = clean.enter_context((folder / 'audit.log').open('w', encoding='utf-8'))
            audit_port, channel = start_audit(folder, clean, tls, audit_db, log)
            evidence_settings.update(UIO_AUDIT_ENABLED='true', UIO_AUDIT_PORT=str(audit_port))
        provider = f'http://127.0.0.1:{provider_port}/auth/v1'
        service('accounts-access', 'accounts_db', accounts_db_port, 'accounts', accounts_port, {
            'STUDIES_GRPC_HOST': 'localhost', 'STUDIES_GRPC_PORT': str(studies_grpc),
            'UIO_GEOGRAPHY_ENABLED': 'true', 'UIO_GEOGRAPHY_HOST': 'localhost',
            'UIO_GEOGRAPHY_PORT': str(geography_grpc),
            'SUPABASE_ISSUER': ISSUER, 'SUPABASE_JWKS_URI': provider + '/.well-known/jwks.json',
            'SUPABASE_USER_URI': provider + '/user', 'SUPABASE_JWT_ALGORITHM': 'RS256',
            'SUPABASE_PUBLISHABLE_KEY': 'sb_publishable_synthetic_test_only', **evidence_settings})
        for user in users:
            role = 'ADMIN' if audit_workload and user is users[-1] else 'STUDY_OWNER'
            sql(accounts_db, 'accounts_db', f"""
                INSERT INTO accounts.account(id,active) VALUES ('{user['account']}', true);
                INSERT INTO accounts.external_identity(issuer,subject,account_id,email_verified)
                    VALUES ('{ISSUER}','{user['subject']}','{user['account']}',true);
                INSERT INTO accounts.account_role VALUES ('{user['account']}','{role}');
                INSERT INTO accounts.approved_provider_identity VALUES
                    ('{ISSUER}','{user['subject']}','email','{user['identity']}');
            """)
        tokens = [http(provider_port, '/auth/v1/token', 200, {'email': user['email'], 'password': password})[0]['access_token']
                  for user in users]

        def api(path, status, owner=0, body=None, key=None, extra=None):
            headers = {**({'Authorization': 'Bearer ' + tokens[owner]} if owner is not None else {}), **(extra or {})}
            if key is not None:
                headers['Idempotency-Key'] = key
            return http(accounts_port, '/api/v1/studies' + path, status, body, headers)

        studies = [api('', 201, owner=i, body=STUDY, key='create')[0]['id'] for i in range(2)]
        if audit_workload:
            audit_workload(accounts_port, tokens, users, studies[0], channel,
                           lambda query: sql(accounts_db, 'accounts_db', query), folder)
            return
        if dashboard_workload:
            dashboard_workload(accounts_port, tokens, studies, provider_port, password)
            return
        if evidence_workload:
            evidence_workload(folder, accounts_port, tokens, studies, sql, evidence_db, geography_db)
            return
        api('', 401, owner=None)
        for owner, expected in enumerate(studies):
            page = api('?offset=0', 200, owner=owner)[0]
            assert [row['id'] for row in page['studies']] == [expected] and not page['hasMore']
            assert not api('?offset=1', 200, owner=owner)[0]['studies']
        real_area(api)
        print('PASS dashboard list is authenticated and owner scoped', flush=True)
        geo = [f'/{study}/geography' for study in studies]
        scope = api(geo[0] + '/scope', 200)[0]
        revision = scope['revision']
        assert revision['scopeReference'] == 'synthetic:quito-pilot' and revision['scopeVersion'] == 1, scope
        assert scope['maxRadiusM'] == 500, scope
        assert scope['center'] == {'latitude': -0.2202, 'longitude': -78.5123}, scope
        assert scope['activityCode'] == 'cafeteria' and '500 m' in scope['coverage'], scope
        pins = {'X-Study-Version': str(revision['studyVersion']), 'X-Study-Control-Epoch': str(revision['controlEpoch']),
                'X-Study-Scope': revision['scopeReference'], 'X-Study-Scope-Version': str(revision['scopeVersion'])}
        body = dict(center=scope['center'], radiusM=100, activityCode=scope['activityCode'])

        def discover(status, key, actor=0, parent=0, extra=None, **changes):
            return api(geo[parent] + '/discoveries', status, actor, {**body, **changes}, key, {**pins, **(extra or {})})

        api(geo[0] + '/scope', 401, owner=None)
        api(geo[0] + '/scope', 404, owner=1)
        api(geo[1] + '/scope', 200, owner=1)
        discover(404, 'foreign', actor=1)
        discover(409, 'stale-version', extra={'X-Study-Version': '2'})
        discover(409, 'stale-epoch', extra={'X-Study-Control-Epoch': '2'})
        discover(409, 'foreign-scope', extra={'X-Study-Scope': 'synthetic:foreign'})
        discover(400, 'under', radiusM=99)
        discover(400, 'over', radiusM=3001)
        discover(400, 'latitude', center={'latitude': 91, 'longitude': -78.5123})
        discover(400, 'longitude', center={'latitude': -0.2202, 'longitude': -181})
        discover(400, 'activity', activityCode='retail')
        for radius in (501, 3000):
            rejected, _ = discover(400, f'outside-v1-{radius}', radiusM=radius)
            assert rejected['code'] == 'OUTSIDE_AUTHORIZED_SCOPE', rejected
        rejected, _ = discover(400, 'overlapping-scope', center={'latitude': -0.224, 'longitude': -78.5123})
        assert rejected['code'] == 'OUTSIDE_AUTHORIZED_SCOPE', rejected
        print('PASS v1 scope of 500 m, foreign ownership, revision and WGS84 validation', flush=True)

        run1, _ = discover(201, 'repeat')
        assert run1['outcome'] == 'SUCCEEDED' and run1['source']['synthetic']
        assert run1['coverage']['duplicates'] == 1 and run1['coverage']['excludedActivity'] == 1
        assert run1['coverage']['outboundRequests'] == run1['coverage']['outboundRequestLimit'] == 0
        matches = {item['featureId']: item for item in run1['matches']}
        assert set(matches) == {'cafe-1', 'campus-1'} and 95 < matches['cafe-1']['distanceM'] <= 100, matches
        v1_max, _ = discover(201, 'v1-max', radiusM=500)
        v1_matches = {item['featureId'] for item in v1_max['matches']}
        assert v1_matches == {'cafe-1', 'cafe-2', 'campus-1'}, v1_matches
        api(geo[0] + '/establishments', 404, owner=1)
        places = api(geo[0] + '/establishments', 200)[0]
        assert not places['truncated'] and len(places['items']) == 2
        assert all(place['category'] == 'cafeteria' for place in places['items'])
        repeated, headers = discover(200, 'repeat')
        assert repeated == run1 and headers['Idempotency-Replayed'] == 'true'
        discover(409, 'repeat', radiusM=101)
        other, _ = discover(201, 'repeat', actor=1, parent=1)
        assert other['id'] != run1['id'] and other['matches'][0]['establishmentId'] != run1['matches'][0]['establishmentId']
        empty, _ = discover(201, 'empty', center={'latitude': -0.2232, 'longitude': -78.5123})
        assert empty['outcome'] == 'EMPTY' and empty['matches'] == []
        api(geo[0] + '/discoveries/' + run1['id'], 404, owner=1)
        api(geo[1] + '/discoveries/' + run1['id'], 404, owner=1)
        print('PASS 100 m and 500 m, context, deduplication, empty, replay and private discovery', flush=True)

        path = '/establishments/' + matches['cafe-1']['establishmentId']
        candidate, _ = api(geo[0] + path, 200)
        assert candidate['decision'] == 'PENDING' and candidate['version'] == 1
        api(geo[1] + path, 404, owner=1)
        review = dict(expectedVersion=1, decision='CORRECTED', reason='Synthetic review', correctedName='Corrected cafe')
        reviewed, _ = api(geo[0] + path + '/reviews', 200, body=review, key='review', extra=pins)
        current = api(geo[0] + '/establishments', 200)[0]['items']
        assert [place['decision'] for place in current] == ['PENDING', 'CORRECTED']
        assert reviewed['version'] == 2 and reviewed['reviewedBy'] == users[0]['account']
        assert reviewed['name'] == 'Corrected cafe' and reviewed['attribution'] == candidate['attribution']
        api(geo[0] + path + '/reviews', 409, body=review, key='stale-review', extra=pins)
        api(geo[1] + path + '/reviews', 404, 1, review, 'foreign-review', pins)
        assert api(geo[0] + path + '/reviews', 200, body=review, key='review', extra=pins)[0] == reviewed
        print('PASS review audit, versions and nested-resource isolation', flush=True)

        gradle('geography-competition', 'publicationTest', offline=offline, env={
            **os.environ, 'GEO_TEST_TLS': str(tls), 'GEO_TEST_PORT': str(geography_grpc),
            'GEO_TEST_DB_PORT': str(geography_db_port), 'GEO_TEST_DB_PASSWORD': password,
            'GEO_TEST_STUDIES_PORT': str(studies_grpc),
            'GEO_TEST_STUDY': studies[0], 'GEO_TEST_FOREIGN_STUDY': studies[1],
            'GEO_TEST_ACTOR': users[0]['account'], 'GEO_TEST_SUBJECT': users[0]['subject'], 'GEO_TEST_ISSUER': ISSUER})
        assert sql(geography_db, 'geography_db', 'SELECT count(*) FROM geography.publication_item') == '1'
        print('PASS typed publication, exact replay, batch rollback and workload SAN', flush=True)

        if load_output_dir is not None:
            geography_load(api, sql, geography_db, load_output_dir)

        stop(running)
        running = geography('PARTIAL')
        partial, _ = discover(201, 'partial')
        assert partial['outcome'] == 'PARTIAL' and partial['coverage']['missingCoordinates'] == 1
        assert api(geo[0] + path, 200)[0] == reviewed
        stop(running)
        geography('FAILED')
        failure, _ = discover(201, 'failed')
        assert failure['outcome'] == 'FAILED' and failure['coverage']['limitation'] == 'SYNTHETIC_SOURCE_UNAVAILABLE'
        assert api(geo[0] + '/discoveries/' + failure['id'], 200)[0] == failure
        assert discover(200, 'failed')[0] == failure
        manual = dict(name='Owner-supplied cafe', activityCode='cafeteria', sourceReference='Synthetic owner observation')
        manual_record, _ = api(geo[0] + '/establishments', 201, body=manual, key='manual', extra=pins)
        assert manual_record['origin'] == 'MANUAL' and manual_record['position'] is None
        assert api(geo[0] + '/establishments', 200, body=manual, key='manual', extra=pins)[0] == manual_record
        print('PASS durable partial/failure outcomes and manual entry during outage', flush=True)

        for i in range(14):
            discover(201, f'quota-{i}')
        with ThreadPoolExecutor(max_workers=2) as pool:
            pending = pool.submit(discover, 201, 'concurrent-new')
            # Race an exact retry with a completed one elsewhere in the same quota bucket.
            replay = pool.submit(discover, 200, 'repeat')
            pending.result()
            assert replay.result()[0] == run1
        discover(429, 'over-quota')
        assert discover(200, 'repeat')[0] == run1
        discover(201, 'independent-quota', actor=1, parent=1)
        print('PASS atomic study query budget, replay without consumption and owner isolation', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--skip-build', action='store_true', help='Reuse JARs built from this checkout')
    parser.add_argument('--offline', action='store_true', help='Resolve Gradle dependencies from the local cache')
    parser.add_argument('--load-output-dir', type=Path, help='Run the bounded MS-03 load and write JSON and JUnit here')
    args = parser.parse_args()
    main(not args.skip_build, args.offline, args.load_output_dir)
