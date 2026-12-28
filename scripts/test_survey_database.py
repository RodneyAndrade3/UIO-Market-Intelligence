"""Run the MS-07 functional and quota tests on an isolated, loopback-only database."""
import os
import secrets
import subprocess
import xml.etree.ElementTree as ET
from test_geography import ROOT, gradle, wait


def main():
    database = 'surveys_test'
    user = 'survey_tester'
    password = secrets.token_hex(24)
    env = {**os.environ, 'POSTGRES_DB': database, 'POSTGRES_USER': user, 'POSTGRES_PASSWORD': password}
    container = subprocess.check_output(
        ['docker', 'run', '--rm', '-d', '-p', '127.0.0.1::5432',
         '-e', 'POSTGRES_DB', '-e', 'POSTGRES_USER', '-e', 'POSTGRES_PASSWORD', 'postgres:17.7-alpine'],
        env=env, text=True).strip()
    try:
        wait(lambda: subprocess.run(
            ['docker', 'exec', container, 'pg_isready', '-h', '127.0.0.1', '-U', user, '-d', database],
            capture_output=True).returncode == 0, database)
        address = subprocess.check_output(['docker', 'port', container, '5432/tcp'], text=True).strip()
        host, port = address.rsplit(':', 1)
        if host != '127.0.0.1' or not port.isdigit():
            raise RuntimeError('Expected a disposable database bound to loopback')
        tasks = ('postgresTest', 'postgresLoad')
        gradle('surveys', *tasks, offline=True,
               env={**os.environ, 'SURVEYS_TEST_PASSWORD': password, 'SURVEYS_TEST_PORT': port})
        for task in tasks:
            reports = ROOT / 'services/surveys/build/test-results' / task
            cases = [case for xml in reports.glob('TEST-*.xml') for case in ET.parse(xml).iter('testcase')]
            if not cases or any(any(case.find(tag) is not None for tag in ('failure', 'skipped', 'error'))
                                for case in cases):
                raise RuntimeError(f'Missing or incomplete survey test evidence for {task}')
            print(f'PASS {task} ({len(cases)} cases)')
    finally:
        subprocess.run(['docker', 'rm', '-f', container], check=True, capture_output=True)


if __name__ == '__main__':
    main()
