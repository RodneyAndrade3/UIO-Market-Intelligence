"""Local owner-independent audit lookup. Requires grpcio/grpcio-tools 1.86.1, Java 25 and Docker."""
from contextlib import ExitStack
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
from uuid import uuid4

import grpc
from grpc_tools import protoc
from load_workload import run_load
from study_tls import generate
from test_geography import ISSUER, ROOT, http, port, stop, wait


def uid():
    return str(uuid4())


def start_audit(folder, stack, tls, database, log):
    key = folder / 'audit.secret'
    key.write_bytes(secrets.token_bytes(32))
    rpc_port = port()
    audit_env = {**os.environ, **database('retention_db', 'UIO_AUDIT_')[1],
                 **database('suppression_db', 'UIO_JOURNAL_')[1], 'UIO_AUDIT_PORT': str(rpc_port),
                 'UIO_AUDIT_TLS_DIR': str(tls), 'UIO_AUDIT_KEY_FILE': str(key)}
    java = ['java', '-XX:ActiveProcessorCount=2', '-XX:TieredStopAtLevel=1', '-Xmx256m']
    lib = ROOT / 'services/audit-retention/build/install/audit-retention/lib'
    audit = [*java, '-cp', str(lib / '*'), 'ec.uio.audit.runtime.AuditServer']
    subprocess.run([*audit, '--provision'], env=audit_env, check=True, cwd=folder, timeout=60,
                   stdout=log, stderr=subprocess.STDOUT)
    proc = subprocess.Popen(audit, env=audit_env, cwd=folder, stdout=log, stderr=subprocess.STDOUT)
    stack.callback(stop, proc)
    source = ROOT / 'contracts/protobuf/uio/audit/v1'
    if protoc.main(['protoc', f'-I{source}', f'--python_out={folder}', f'--grpc_python_out={folder}', 'audit.proto']):
        raise RuntimeError('Audit protocol compilation failed')
    sys.path.insert(0, str(folder))
    creds = grpc.ssl_channel_credentials(*[(tls / name).read_bytes()
                                           for name in ('ca.crt', 'accounts.key', 'accounts.crt')])
    channel = stack.enter_context(grpc.secure_channel(f'127.0.0.1:{rpc_port}', creds))
    grpc.channel_ready_future(channel).result(timeout=60)
    return rpc_port, channel


def append_event(channel, actor, event, resource):
    import audit_pb2
    import audit_pb2_grpc
    fact = audit_pb2.Fact(event_id=event, actor_id=actor, action='READ', resource_kind='STUDY',
                          resource_id=resource, environment='LOCAL', result='SUCCESS', correlation_id=uid(),
                          occurred_at=datetime.now(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ'))
    audit_pb2_grpc.AuditRetentionStub(channel).Append(fact, timeout=10)


def exercise(folder, stack, browser=None):
    tls = generate(folder / 'tls')
    password = secrets.token_hex(24)
    db_user = 'synthetic_owner'

    def container(image, inside, settings, *options, command=()):
        cid = subprocess.run(['docker', 'run', '--rm', '-d', '-p', f'127.0.0.1::{inside}',
                              *(v for key in settings for v in ('-e', key)), *options, image, *command],
                             env={**os.environ, **settings}, check=True, capture_output=True, text=True).stdout.strip()
        stack.callback(subprocess.run, ['docker', 'rm', '-f', cid], capture_output=True)
        binding = subprocess.check_output(['docker', 'port', cid, f'{inside}/tcp'], text=True)
        return cid, int(binding.strip().rsplit(':', 1)[1])

    def database(name, prefix=''):
        cid, db_port = container('postgres:17.7-alpine', 5432, {
            'POSTGRES_DB': name, 'POSTGRES_USER': db_user, 'POSTGRES_PASSWORD': password})
        wait(lambda: subprocess.run(['docker', 'exec', cid, 'pg_isready', '-U', db_user, '-d', name,
                                     '-h', '127.0.0.1'], capture_output=True).returncode == 0, name)
        return cid, {prefix + 'DB_URL': f'jdbc:postgresql://127.0.0.1:{db_port}/{name}',
                     prefix + 'DB_USER': db_user, prefix + 'DB_PASSWORD': password}

    def sql(statement):
        subprocess.run(['docker', 'exec', '-i', accounts, 'psql', '-U', db_user, '-d', 'accounts_db',
                        '-v', 'ON_ERROR_STOP=1'], input=statement, text=True, capture_output=True, check=True)

    accounts, settings = database('accounts_db')
    users = [dict(account=uid(), subject=uid(), identity=uid(), email=f'local{i}@example.test') for i in range(2)]
    _, auth_port = container('node:22.22.2-alpine', 9000, {
        'SYNTHETIC_USERS': json.dumps(users), 'SYNTHETIC_PASSWORD': password,
        'SYNTHETIC_WEB_ORIGIN': 'http://127.0.0.1'}, '--mount',
        f'type=bind,source={ROOT / "scripts/fixtures/foundation_provider.cjs"},target=/provider.cjs,readonly',
        command=('node', '/provider.cjs'))
    wait(lambda: http(auth_port, '/auth/v1/.well-known/jwks.json', 200)[0]['keys'], 'provider')
    log = stack.enter_context((folder / 'test.log').open('w', encoding='utf-8'))
    rpc_port, channel = start_audit(folder, stack, tls, database, log)
    java = ['java', '-XX:ActiveProcessorCount=2', '-XX:TieredStopAtLevel=1', '-Xmx256m']
    event, resource = uid(), uid()
    append_event(channel, users[0]['account'], event, resource)
    provider = f'http://127.0.0.1:{auth_port}/auth/v1'
    api_port = port()
    env = {**os.environ, **settings, 'UIO_AUDIT_ENABLED': 'true', 'UIO_AUDIT_PORT': str(rpc_port),
           'SERVICE_CERTIFICATE': str(tls / 'accounts.crt'), 'SERVICE_PRIVATE_KEY': str(tls / 'accounts.key'),
           'SERVICE_TRUST_CERTIFICATE': str(tls / 'ca.crt'), 'STUDIES_GRPC_HOST': 'localhost',
           'SERVER_PORT': str(api_port), 'SERVER_ADDRESS': '127.0.0.1', 'SUPABASE_ISSUER': ISSUER,
           'SUPABASE_JWKS_URI': provider + '/.well-known/jwks.json', 'SUPABASE_USER_URI': provider + '/user',
           'SUPABASE_JWT_ALGORITHM': 'RS256', 'SUPABASE_PUBLISHABLE_KEY': 'sb_publishable_synthetic_test_only'}
    jar = ROOT / 'services/accounts-access/build/libs/accounts-access.jar'
    api = subprocess.Popen([*java, '-jar', str(jar)], env=env, cwd=folder, stdout=log, stderr=subprocess.STDOUT)
    stack.callback(stop, api)
    wait(lambda: http(api_port, '/actuator/health/readiness', 200)[0]['status'] == 'UP', 'gateway')
    for user in users:
        sql(f"""
            insert into accounts.account(id,active) values ('{user['account']}', true);
            insert into accounts.external_identity(issuer,subject,account_id,email_verified)
                values ('{ISSUER}','{user['subject']}','{user['account']}',true);
            insert into accounts.account_role values ('{user['account']}','ADMIN');
            insert into accounts.approved_provider_identity values
                ('{ISSUER}','{user['subject']}','email','{user['identity']}');
        """)
        user['token'] = http(auth_port, '/auth/v1/token', 200,
                             {'email': user['email'], 'password': password})[0]['access_token']

    def get(path, expected, who=0):
        return http(api_port, '/api/v1/audit/' + path, expected,
                    headers={'Authorization': 'Bearer ' + users[who]['token']})
    path = 'events/' + event
    get('access', 404)
    get(path, 404)
    sql(f"""insert into accounts.audit_read_grant
        (account_id, environment, event_id, resource_kind, resource_id, valid_from, valid_until)
        values ('{users[0]['account']}', 'LOCAL', '{event}', 'STUDY', '{resource}', now(), now()+interval '2 minutes')""")
    assert get('access', 200)[0] == {'available': True}
    data, headers = get(path, 200)
    assert data['eventId'] == event and data['resourceId'] == resource and len(data) == 9
    assert 'no-store' in headers['Cache-Control']
    get(path, 404, 1)
    get('events/' + uid(), 404)

    if browser:
        browser(api_port, auth_port, event, password)

    def lookup(_, operation):
        if operation == 'granted':
            result, response = get(path, 200)
            assert result == data and 'no-store' in response['Cache-Control']
        else:
            result, response = get(path, 404, 1)
            assert result is None and 'no-store' in response['Cache-Control']

    def integrity():
        return {'same_event': get(path, 200)[0] == data, 'other_reader_hidden': get(path, 404, 1)[0] is None}

    run_load(ROOT / 'services/accounts-access/build/audit-lookup', 'audit-lookup',
             ('granted', 'denied'), lookup, integrity, duration=20, rps=5, workers=4)
    sql(f"update accounts.audit_read_grant set resource_id='{uid()}'")
    get(path, 404)
    sql(f"""update accounts.audit_read_grant set resource_id='{resource}',
            valid_from=now()-interval '2 minutes', valid_until=now()-interval '1 minute'""")
    get(path, 404)
    get('access', 404)
    sql("update accounts.audit_read_grant set valid_until=now()+interval '1 minute'")
    get(path, 200)
    sql("update accounts.audit_read_grant set revoked_at=now()")
    get(path, 404)
    get('access', 404)
    print('PASS MS-01 / MS-10 local lookup, explicit grant, foreign reader, scope, expiry and revocation')


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('Assertions are required')
    with tempfile.TemporaryDirectory(prefix='uio-audit-') as tmp, ExitStack() as cleanup:
        exercise(Path(tmp), cleanup)
