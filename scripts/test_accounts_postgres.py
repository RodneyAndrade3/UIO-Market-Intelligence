"""Run real PostgreSQL migration tests in a new, disposable loopback-only cluster."""
import argparse
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import uuid
from ci_retry import run as retry_dependencies

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--postgres-bin', required=True, type=Path)
    args = parser.parse_args()
    suffix = '.exe' if os.name == 'nt' else ''
    binary = lambda name: str(args.postgres_bin / (name + suffix))
    scratch = ROOT / '.local'
    scratch.mkdir(exist_ok=True)
    # Keep artifacts on failure for diagnosis; no application secrets or tokens are logged.
    folder = Path(tempfile.mkdtemp(prefix='accounts-postgres-test-', dir=scratch))
    password = secrets.token_urlsafe(32)
    password_file = folder / 'password'
    password_file.write_text(password, encoding='utf-8')
    database = 'uio_accounts_test_' + uuid.uuid4().hex
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    env = {**os.environ, 'PGPASSWORD': password, 'PGHOST': '127.0.0.1', 'PGPORT': str(port), 'PGUSER': 'test_owner'}
    cluster = folder / 'data'
    subprocess.run([binary('initdb'), '-D', str(cluster), '-U', 'test_owner', '--pwfile', str(password_file),
                    '--auth=scram-sha-256', '--encoding=UTF8', '--no-locale'], env=env, check=True, capture_output=True)
    password_file.unlink()
    started = False
    try:
        subprocess.run([binary('pg_ctl'), '-D', str(cluster), '-l', str(folder / 'postgres.log'),
                        '-o', f'-p {port} -h 127.0.0.1', '-w', 'start'], env=env, check=True,
                       stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=75)
        started = True
        subprocess.run([binary('createdb'), database], env=env, check=True, capture_output=True)
        env.update(TEST_DB_URL=f'jdbc:postgresql://127.0.0.1:{port}/{database}',
                   TEST_DB_USER='test_owner', TEST_DB_PASSWORD=password)
        service = ROOT / 'services' / 'accounts-access'
        gradle = 'gradlew.bat' if os.name == 'nt' else './gradlew'
        retry_dependencies([str(service / gradle), '--no-daemon', 'postgresTest'], cwd=service, env=env)
    finally:
        if started:
            subprocess.run([binary('pg_ctl'), '-D', str(cluster), '-m', 'fast', '-w', 'stop'], env=env, check=True,
                           stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=75)


if __name__ == '__main__':
    main()
