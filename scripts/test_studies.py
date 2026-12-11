"""Run isolated PostgreSQL + mTLS REST/gRPC integration without external providers."""
import argparse
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
import urllib.request
import uuid
from study_tls import generate
from ci_retry import run as retry_dependencies

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--openssl')
    parser.add_argument('--qa-partial', action='store_true', help='Exercise explicit QA partial mode with separate verified-TLS PostgreSQL owners and no brokers')
    args = parser.parse_args()
    scratch = ROOT / '.local'
    scratch.mkdir(exist_ok=True)
    folder = Path(tempfile.mkdtemp(prefix='study-integration-', dir=scratch))
    tls = generate(folder / 'tls', args.openssl)
    password = secrets.token_urlsafe(32)
    name = 'uio-study-test-' + uuid.uuid4().hex[:12]
    studies_db = 'uio_studies_test_' + uuid.uuid4().hex
    accounts_db = 'uio_accounts_test_' + uuid.uuid4().hex
    env = {**os.environ, 'POSTGRES_PASSWORD': password, 'PGPASSWORD': password,
           'TEST_DB_USER': 'test_owner', 'TEST_DB_PASSWORD': password, 'TEST_TLS_DIR': str(tls),
           'SERVICE_CERTIFICATE': str(tls / 'accounts.crt'), 'SERVICE_PRIVATE_KEY': str(tls / 'accounts.key'),
           'SERVICE_TRUST_CERTIFICATE': str(tls / 'ca.crt')}
    process = None
    started = False
    partial = None

    def run(command, **kwargs):
        return subprocess.run(command, env=env, check=True, **kwargs)

    def gradle(service, *tasks):
        path = ROOT / 'services' / service
        executable = path / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
        retry_dependencies([str(executable), '--no-daemon', '--console=plain', *tasks], cwd=path, env=env)

    def free_port():
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            return sock.getsockname()[1]

    try:
        if args.qa_partial:
            from partial_qa import PartialDatabases
            partial = PartialDatabases(folder/'postgres-tls').start()
            env.update(partial.environment())
        else:
            run(['docker', 'run', '--detach', '--rm', '--name', name, '-e', 'POSTGRES_PASSWORD',
                 '-e', 'POSTGRES_USER=test_owner', '-p', '127.0.0.1::5432', 'postgres:17.7-alpine'], capture_output=True)
            started = True
            port = json.loads(run(['docker', 'inspect', name], capture_output=True, text=True).stdout)[0][
                'NetworkSettings']['Ports']['5432/tcp'][0]['HostPort']
            for _ in range(60):
                # initdb briefly runs a socket-only server; wait for the final TCP server.
                result = subprocess.run(['docker', 'exec', name, 'pg_isready', '-h', '127.0.0.1', '-U', 'test_owner'], capture_output=True)
                if result.returncode == 0:
                    break
                time.sleep(1)
            else:
                raise RuntimeError('Isolated PostgreSQL did not become ready')
            for database in (studies_db, accounts_db):
                run(['docker', 'exec', '-e', 'PGPASSWORD', name, 'createdb', '-h', '127.0.0.1', '-U', 'test_owner', database], capture_output=True)
            env['TEST_DB_URL'] = f'jdbc:postgresql://127.0.0.1:{port}/{accounts_db}'
            env['STUDIES_TEST_DB_URL'] = f'jdbc:postgresql://127.0.0.1:{port}/{studies_db}'
        gradle('studies', '-PstudyIntegration', 'check', 'bootJar')
        gradle('accounts-access', 'check', 'bootJar', 'postgresTest')
        grpc_port, http_port = free_port(), free_port()
        env['TEST_STUDIES_PORT'] = str(grpc_port)
        service_env = {**env, 'DB_URL': env['STUDIES_TEST_DB_URL'], 'DB_USER': 'test_owner', 'DB_PASSWORD': password,
                       'SERVICE_CERTIFICATE': str(tls / 'studies.crt'), 'SERVICE_PRIVATE_KEY': str(tls / 'studies.key'),
                       'STUDIES_GRPC_PORT': str(grpc_port), 'SERVER_PORT': str(http_port), 'UIO_ENVIRONMENT': 'test',
                       'UIO_DELIVERY_ENABLED': 'false'}
        if args.qa_partial:
            service_env.update(UIO_ENVIRONMENT='qa', UIO_QA_STAGE='partial', MESSAGING_PROFILE='qa-partial',
                DB_USER=env['STUDIES_TEST_DB_USER'], DB_PASSWORD=env['STUDIES_TEST_DB_PASSWORD'])
        java = str(Path(env['JAVA_HOME']) / 'bin' / ('java.exe' if os.name == 'nt' else 'java')) if env.get('JAVA_HOME') else 'java'
        with (folder / 'studies-runtime.log').open('w', encoding='utf-8') as log:
            pending = None
            for phase in ('create', 'restart'):
                process = subprocess.Popen([java, '-jar', str(ROOT / 'services/studies/build/libs/studies.jar')],
                                           env=service_env, stdout=log, stderr=subprocess.STDOUT)
                for _ in range(90):
                    if process.poll() is not None:
                        raise RuntimeError(f'MS-02 startup failed; see {folder / "studies-runtime.log"}')
                    try:
                        with urllib.request.urlopen(f'http://127.0.0.1:{http_port}/actuator/health/readiness', timeout=1) as response:
                            if response.status == 200:
                                break
                    except (OSError, urllib.error.URLError):
                        pass
                    time.sleep(1)
                else:
                    raise RuntimeError('MS-02 readiness timed out')
                if phase == 'create':
                    gradle('accounts-access', '-PstudyIntegration', 'check')
                else:
                    gradle('accounts-access', '-PstudyRestart', 'check')
                if partial is not None:
                    actual = partial.pending()
                    if pending is not None and actual != pending:
                        raise AssertionError('Original QA pending events changed across restart/replay')
                    pending = actual
                process.terminate()
                process.wait(timeout=30)
                process = None
        print('Real PostgreSQL migrations, atomic rollback, concurrent idempotency and REST/mTLS-gRPC flow passed.')
        if partial is not None:
            print('QA partial: separate PostgreSQL owners and verified TLS, broker-free startup, pending original IDs and restart/replay passed.')
    finally:
        if process is not None:
            process.terminate()
            process.wait(timeout=30)
        if started:
            run(['docker', 'stop', '--time', '10', name], capture_output=True)
        if partial is not None:
            partial.close()


if __name__ == '__main__':
    main()
