"""Start the actual Compose images with separate synthetic TLS volumes and prove mTLS."""
import argparse
import json
import os
from pathlib import Path
import secrets
import shutil
import stat
import subprocess
import sys
import tempfile
from uuid import uuid4

from study_tls import generate
from test_geography import ISSUER, ROOT, STUDY, http, wait

APPS = {
    'accounts-access': 'accounts',
    'studies': 'studies',
    'geography-competition': 'geography',
}
COMPOSE_FILES = ('compose.yaml', 'compose.geography.yaml')
VERIFY_RUNTIME = r'''
test "$(id -u)" -ne 0
awk '$1 == "Uid:" { exit !($2 > 0 && $3 > 0) }' /proc/1/status
awk '$1 == "CapEff:" { exit !($2 ~ /^0+$/) }' /proc/1/status
test "$SERVICE_PRIVATE_KEY" = /run/uio-tls/service.key
test -r "$SERVICE_PRIVATE_KEY"
test ! -w "$SERVICE_PRIVATE_KEY"
test "$(stat -c '%a %u:%g' "$SERVICE_PRIVATE_KEY")" = '440 0:10001'
test "$(stat -c '%a %u:%g' /run/uio-tls)" = '750 0:10001'
test "$(ls -1 /run/uio-tls | tr '\n' ' ')" = 'ca.crt service.crt service.key '
'''


def compose_overlay(project, image_tag):
    services = {
        name: {'image': f'uio/{name}:{image_tag}'}
        for name in APPS
    }
    services['accounts-access']['environment'] = {
        'SUPABASE_USER_URI': 'http://127.0.0.1:9000/auth/v1/user',
    }
    services['studies']['environment'] = {'UIO_DELIVERY_ENABLED': 'false', 'UIO_ENVIRONMENT': 'test'}
    services['synthetic-provider'] = {
        'image': 'node:22.22.2-alpine',
        'command': ['node', '/provider.cjs'],
        'environment': ['SYNTHETIC_USERS', 'SYNTHETIC_PASSWORD', 'SYNTHETIC_WEB_ORIGIN'],
        'volumes': ['./provider.cjs:/provider.cjs:ro'],
        'networks': ['accounts-data', 'integration'],
        'ports': ['127.0.0.1::9000', '127.0.0.1::8080'],
    }
    (project / 'compose.test.json').write_text(json.dumps({'services': services}), encoding='utf-8')
    (project / 'compose.ports.yaml').write_text(
        # The synthetic provider shares MS-01's loopback. The production HTTPS validation stays active.
        'services:\n  accounts-access:\n    network_mode: service:synthetic-provider\n'
        '    networks: !reset []\n    ports: !reset []\n'
        '  studies:\n    ports: !reset []\n', encoding='utf-8')


def check_host_key_permissions(tls):
    if sys.platform == 'linux':
        assert os.geteuid() != 0, 'Run the POSIX acceptance as a non-root host user'
        for identity in APPS.values():
            attrs = (tls / f'{identity}.key').stat()
            assert attrs.st_uid == os.geteuid() and stat.S_IMODE(attrs.st_mode) == 0o600, identity


def run_case(project, image_tag, custom_path):
    for name in (*COMPOSE_FILES, 'compose.study-tls.yaml'):
        shutil.copyfile(ROOT / name, project / name)
    shutil.copytree(ROOT / 'infra/local/postgres', project / 'infra/local/postgres')
    shutil.copyfile(ROOT / 'scripts/fixtures/foundation_provider.cjs', project / 'provider.cjs')
    compose_overlay(project, image_tag)
    tls = generate(project / ('custom TLS directory' if custom_path else '.local/study-tls'))
    check_host_key_permissions(tls)
    owner = {key: str(uuid4()) for key in ('account', 'subject', 'identity')}
    owner['email'] = 'compose-owner@example.test'
    password = secrets.token_hex(24)
    env = {
        **os.environ,
        'ACCOUNTS_DB_USER': 'accounts_test', 'ACCOUNTS_DB_PASSWORD': secrets.token_hex(24),
        'STUDIES_DB_USER': 'studies_test', 'STUDIES_DB_PASSWORD': secrets.token_hex(24),
        'GEOGRAPHY_DB_USER': 'geography_test', 'GEOGRAPHY_DB_PASSWORD': secrets.token_hex(24),
        'RABBITMQ_USER': 'broker_test', 'RABBITMQ_PASSWORD': secrets.token_hex(24),
        'N8N_ENCRYPTION_KEY': secrets.token_hex(32),
        'SUPABASE_ISSUER': ISSUER, 'SUPABASE_AUDIENCE': 'authenticated', 'SUPABASE_JWT_ALGORITHM': 'RS256',
        'SUPABASE_JWKS_URI': 'http://127.0.0.1:9000/auth/v1/.well-known/jwks.json',
        'SUPABASE_PUBLISHABLE_KEY': 'sb_publishable_synthetic_test_only',
        'SYNTHETIC_USERS': json.dumps([owner]), 'SYNTHETIC_PASSWORD': password,
        'SYNTHETIC_WEB_ORIGIN': 'http://127.0.0.1', 'GEOGRAPHY_SOURCE_SCENARIO': 'COMPLETE',
    }
    env.pop('STUDY_TLS_DIR', None)
    if custom_path:
        env['STUDY_TLS_DIR'] = './' + tls.relative_to(project).as_posix()
    name = 'uio-tls-test-' + uuid4().hex[:10]
    (project / '.env').touch()
    files = (*COMPOSE_FILES, 'compose.test.json', 'compose.ports.yaml')
    command = ['docker', 'compose', '-p', name, '--env-file', '.env',
               *(part for filename in files for part in ('-f', filename))]

    def compose(*args, **kwargs):
        return subprocess.run([*command, *args], env=env, cwd=project, check=True, text=True, **kwargs)

    def published(service, port):
        return int(compose('port', service, str(port), capture_output=True).stdout.strip().rsplit(':', 1)[-1])

    try:
        compose('up', '-d', '--no-build', '--wait', '--wait-timeout', '150', 'accounts-access', 'synthetic-provider')
        volumes = set()
        for service, identity in APPS.items():
            compose('exec', '-T', service, 'sh', '-ec', VERIFY_RUNTIME)
            container = compose('ps', '-q', service, capture_output=True).stdout.strip()
            mounts = subprocess.run(['docker', 'inspect', '--format', '{{json .Mounts}}', container],
                                    check=True, capture_output=True, text=True).stdout
            (mount,) = (record for record in json.loads(mounts) if record['Destination'] == '/run/uio-tls')
            assert mount['Type'] == 'volume' and not mount['RW'], service
            assert mount['Name'] == f'{name}_{identity}-study-tls', mount
            volumes.add(mount['Name'])
        assert len(volumes) == len(APPS)
        check_host_key_permissions(tls)

        compose('exec', '-T', 'accounts-db', 'psql', '-U', env['ACCOUNTS_DB_USER'], '-d', 'accounts_db',
                '-v', 'ON_ERROR_STOP=1', input=f"""
            INSERT INTO accounts.account(id,active) VALUES ('{owner['account']}', true);
            INSERT INTO accounts.external_identity(issuer,subject,account_id,email_verified)
            VALUES ('{ISSUER}','{owner['subject']}','{owner['account']}',true);
            INSERT INTO accounts.account_role VALUES ('{owner['account']}','STUDY_OWNER');
            INSERT INTO accounts.approved_provider_identity VALUES
            ('{ISSUER}','{owner['subject']}','email','{owner['identity']}');
            """, capture_output=True)
        provider = published('synthetic-provider', 9000)
        wait(lambda: http(provider, '/auth/v1/.well-known/jwks.json', 200)[0]['keys'], 'Synthetic provider')
        session, _ = http(provider, '/auth/v1/token', 200, {'email': owner['email'], 'password': password})
        auth = {'Authorization': 'Bearer ' + session['access_token']}
        facade = published('synthetic-provider', 8080)
        study, _ = http(facade, '/api/v1/studies', 201, STUDY, {**auth, 'Idempotency-Key': 'tls-study'})
        assert study['ownerAccountId'] == owner['account']
        path = f"/api/v1/studies/{study['id']}/geography"
        scope, _ = http(facade, path + '/scope', 200, headers=auth)
        assert scope['maxRadiusM'] == 500 and scope['synthetic']
        revision = scope['revision']
        headers = {**auth, 'Idempotency-Key': 'tls-discovery',
                   'X-Study-Version': str(revision['studyVersion']), 'X-Study-Control-Epoch': str(revision['controlEpoch']),
                   'X-Study-Scope': revision['scopeReference'], 'X-Study-Scope-Version': str(revision['scopeVersion'])}
        result, _ = http(facade, path + '/discoveries', 201, {
            'center': scope['center'], 'radiusM': 100, 'activityCode': scope['activityCode'],
        }, headers)
        assert result['outcome'] == 'SUCCEEDED' and result['studyId'] == study['id']
        path_mode = 'custom STUDY_TLS_DIR' if custom_path else 'default directory'
        evidence = 'POSIX host keys stayed 0600' if sys.platform == 'linux' else 'container smoke'
        print(f'PASS {path_mode}: {evidence}, non-root PIDs, RO per-service keys 0440, study and geography mTLS',
              flush=True)
    except subprocess.CalledProcessError:
        compose('ps', '--all')
        raise
    finally:
        compose('down', '--volumes', '--remove-orphans', '--timeout', '5')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--image-tag', default='local', help='Tag of each prebuilt uio/<service> image')
    args = parser.parse_args()
    scratch = ROOT / '.local'
    scratch.mkdir(exist_ok=True)
    for custom_path in (False, True):
        with tempfile.TemporaryDirectory(prefix='compose-tls-', dir=scratch) as directory:
            run_case(Path(directory), args.image_tag, custom_path)


if __name__ == '__main__':
    main()
