"""Real n8n/RabbitMQ/PostgreSQL workflow acceptance. Uses synthetic data only."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import sqlite3
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
import uuid
import xml.etree.ElementTree as ET
from study_tls import generate
from ci_retry import run as retry_dependencies

ROOT = Path(__file__).resolve().parents[1]
IMAGE = 'docker.n8n.io/n8nio/n8n:2.49.8'


def main(foundation=None):
    scratch = ROOT / '.local'
    scratch.mkdir(exist_ok=True)
    folder = Path(tempfile.mkdtemp(prefix='foundation-' if foundation else 'notification-', dir=scratch))
    tls = generate(folder / 'tls')
    suffix = uuid.uuid4().hex[:10]
    runtime_image = 'uio/notification-runtime:acceptance-' + suffix
    password, token, secret = (secrets.token_urlsafe(36) for _ in range(3))
    env = {**os.environ, 'POSTGRES_PASSWORD': password, 'RABBITMQ_DEFAULT_PASS': password,
           'AUTOMATION_TOKEN': token, 'UIO_NOTIFICATION_CALLBACK_SECRET': secret,
           'N8N_ENCRYPTION_KEY': secrets.token_urlsafe(36)}
    containers = []
    network, volume = 'uio-notification-' + suffix, 'uio-n8n-' + suffix
    suite = ET.Element('testsuite', name='foundation.integration.functional' if foundation else 'real-n8n-notification')

    def run(args, **kwargs):
        try:
            return subprocess.run(args, env=env, check=True, **kwargs)
        except subprocess.CalledProcessError as error:
            detail = error.stderr or ''
            if isinstance(detail, bytes):
                detail = detail.decode(errors='replace')
            for sensitive in (password, token, secret, env['N8N_ENCRYPTION_KEY']):
                detail = detail.replace(sensitive, '[REDACTED]')
            raise RuntimeError('Isolated command failed: ' + detail[-4000:]) from None

    def port():
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            return sock.getsockname()[1]

    def start(kind, args, image, command=()):
        name = f'uio-notification-{kind}-{suffix}'
        run(['docker', 'run', '-d', '--name', name, '--network', network, '--network-alias', kind,
             *args, image, *command], capture_output=True)
        containers.append(name)
        return name

    def wait(check, message, seconds=120):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            try:
                if check():
                    return
            except (OSError, ValueError, subprocess.CalledProcessError):
                pass
            time.sleep(1)
        raise AssertionError(message)

    def request(url, data=None, headers=None):
        try:
            req = urllib.request.Request(url, data=None if data is None else json.dumps(data).encode(),
                                         headers={'Content-Type': 'application/json', **(headers or {})})
            with urllib.request.urlopen(req, timeout=10) as response:
                return response.status, response.read().decode()
        except urllib.error.HTTPError as error:
            return error.code, error.read().decode()

    def case(name, action):
        test = ET.SubElement(suite, 'testcase', name=name, classname='real.n8n')
        began = time.monotonic()
        try:
            action()
            print('PASS ' + name, flush=True)
        except Exception as error:
            ET.SubElement(test, 'failure', message=type(error).__name__).text = str(error)
            raise
        finally:
            test.set('time', str(time.monotonic() - began))

    def sql(database, statement):
        return run(['docker', 'exec', '-i', pg, 'psql', '-U', 'test_owner', '-d', database,
                    '-At', '-v', 'ON_ERROR_STOP=1'], input=statement, capture_output=True, text=True).stdout.strip()

    def gradle(service):
        base = ROOT / 'services' / service
        retry_dependencies([str(base / ('gradlew.bat' if os.name == 'nt' else 'gradlew')), '--no-daemon',
                            '--console=plain', 'check', 'bootJar'], cwd=base, env=env)

    def launch(service, variables, http_port):
        env.update(variables)
        arguments = [arg for key in (*variables, 'UIO_NOTIFICATION_CALLBACK_SECRET') for arg in ('-e', key)]
        if foundation and service == 'accounts-access':
            name = f'uio-foundation-accounts-{suffix}'
            run(['docker', 'run', '-d', '--name', name, '--network', 'container:' + foundation.provider,
                 *arguments, '-v', f'{folder / (service + ".jar")}:/app/service.jar:ro',
                 '-v', f'{tls}:/tls:ro', 'eclipse-temurin:25-jre', 'java', '-jar', '/app/service.jar'], capture_output=True)
            containers.append(name)
            return name
        return start(service, [*arguments, '-v', f'{folder / (service + ".jar")}:/app/service.jar:ro',
                               '-v', f'{tls}:/tls:ro', '-p', f'127.0.0.1:{http_port}:8080'],
                     'eclipse-temurin:25-jre', ['java', '-jar', '/app/service.jar'])

    try:
        run(['docker', 'network', 'create', *(['--internal'] if foundation else []), network], capture_output=True)
        run(['docker', 'volume', 'create', volume], capture_output=True)
        pg_port, rabbit_port, n8n_port, destination_port, grpc_port, studies_port, accounts_port = (port() for _ in range(7))
        pg = start('postgres', ['-e', 'POSTGRES_PASSWORD', '-e', 'POSTGRES_USER=test_owner',
                               '-p', f'127.0.0.1:{pg_port}:5432'], 'postgres:17.7-alpine')
        rabbit = start('rabbit', ['--hostname', 'notification-rabbit', '-e', 'RABBITMQ_DEFAULT_USER=test_owner',
                                 '-e', 'RABBITMQ_DEFAULT_PASS', '-e', 'RABBITMQ_DEFAULT_VHOST=uio-test',
                                 '-p', f'127.0.0.1:{rabbit_port}:15672'], 'rabbitmq:4.2.1-management-alpine')
        wait(lambda: subprocess.run(['docker', 'exec', pg, 'pg_isready', '-h', '127.0.0.1', '-U', 'test_owner'],
                                    capture_output=True).returncode == 0, 'PostgreSQL readiness')
        # Root diagnostics can race bootstrap and create a root-owned Erlang cookie.
        wait(lambda: subprocess.run(['docker', 'exec', '--user', 'rabbitmq', rabbit, 'rabbitmq-diagnostics', '-q', 'ping'],
                                    capture_output=True).returncode == 0, 'RabbitMQ readiness')
        for database in ('accounts_test', 'studies_test', 'automation_test'):
            run(['docker', 'exec', pg, 'createdb', '-U', 'test_owner', database], capture_output=True)
        # Distinct runtime role cannot read application databases or their schemas.
        sql('postgres', f"CREATE ROLE automation LOGIN PASSWORD '{password}'; "
                        "REVOKE CONNECT ON DATABASE accounts_test FROM PUBLIC; "
                        "REVOKE CONNECT ON DATABASE studies_test FROM PUBLIC; "
                        "ALTER DATABASE automation_test OWNER TO automation;")
        for service in ('studies', 'accounts-access'):
            gradle(service)
            shutil.copy2(ROOT / f'services/{service}/build/libs/{service}.jar', folder / (service + '.jar'))
        common = {'DB_USER': 'test_owner', 'DB_PASSWORD': password, 'UIO_ENVIRONMENT': 'test',
                  'SERVICE_TRUST_CERTIFICATE': '/tls/ca.crt'}
        if foundation:
            foundation.prepare(locals())
        study_env = {**common, 'DB_URL': 'jdbc:postgresql://postgres:5432/studies_test',
                     'SERVICE_CERTIFICATE': '/tls/studies.crt', 'SERVICE_PRIVATE_KEY': '/tls/studies.key',
                     'STUDIES_GRPC_PORT': '9091', 'SERVER_PORT': '8080', 'UIO_DELIVERY_ENABLED': 'false'}
        if foundation:
            study_env.update(foundation.delivery)
        studies = launch('studies', study_env, studies_port)
        accounts_env = {**common, 'DB_URL': 'jdbc:postgresql://postgres:5432/accounts_test',
                        'SERVICE_CERTIFICATE': '/tls/accounts.crt', 'SERVICE_PRIVATE_KEY': '/tls/accounts.key',
                        'STUDIES_GRPC_HOST': 'studies', 'STUDIES_GRPC_PORT': '9091', 'SERVER_PORT': '8080',
                        'SUPABASE_ISSUER': 'https://synthetic.invalid/auth/v1',
                        'SUPABASE_JWKS_URI': 'https://synthetic.invalid/auth/v1/.well-known/jwks.json',
                        'SUPABASE_PUBLISHABLE_KEY': 'sb_publishable_synthetic_test_only'}
        if foundation:
            accounts_env.update(foundation.auth)
        accounts = launch('accounts-access', accounts_env, accounts_port)
        for server_port in (studies_port, accounts_port):
            def ready():
                return request(f'http://127.0.0.1:{server_port}/actuator/health/readiness')[0] == 200
            wait(ready, 'Service readiness')
        env.update(AUTOMATION_DB_URL=f'postgresql://automation:{password}@postgres:5432/automation_test',
                   CALLBACK_URL='http://faults:8091/api/v1/notification-outcomes',
                   FORWARD_CALLBACK='http://accounts-access:8080/api/v1/notification-outcomes')
        run(['docker', 'build', '-t', runtime_image, '-f',
             'workflows/n8n/runtime/Dockerfile', '.'], cwd=ROOT, capture_output=True)
        proxy = start('faults', ['-e', 'FORWARD_CALLBACK', '-v', f'{ROOT / "scripts/notification_fault_proxy.py"}:/faults.py:ro'],
                      runtime_image, ['python', '/faults.py'])
        adapter = start('automation', ['-e', 'AUTOMATION_DB_URL', '-e', 'AUTOMATION_TOKEN',
                                      '-e', 'UIO_NOTIFICATION_CALLBACK_SECRET', '-e', 'CALLBACK_URL',
                                      '-e', 'UIO_ENVIRONMENT=test', '-p', f'127.0.0.1:{destination_port}:8090'], runtime_image)
        auth = {'Authorization': 'Bearer ' + token}
        destination = f'http://127.0.0.1:{destination_port}'
        wait(lambda: request(destination, headers=auth)[0] == 200, 'Automation readiness')
        workflow = json.loads((ROOT / 'workflows/n8n/study-registration.v1.json').read_text())
        workflow['nodes'][0]['credentials'] = {'rabbitmq': {'id': 'syntheticRabbit', 'name': 'Synthetic RabbitMQ'}}
        (folder / 'workflow.json').write_text(json.dumps(workflow))
        (folder / 'credentials.json').write_text(json.dumps([{'id': 'syntheticRabbit', 'name': 'Synthetic RabbitMQ',
            'type': 'rabbitmq', 'data': {'hostname': 'rabbit', 'port': 5672, 'username': 'test_owner',
                                       'password': password, 'vhost': 'uio-test', 'ssl': False}}]))
        n8n = start('n8n', ['-e', 'N8N_ENCRYPTION_KEY', '-e', 'AUTOMATION_TOKEN', '-e', 'UIO_ENVIRONMENT=test',
                           '-e', 'AUTOMATION_URL=http://faults:8091', '-e', 'N8N_BLOCK_ENV_ACCESS_IN_NODE=false',
                           '-e', 'N8N_DIAGNOSTICS_ENABLED=false', '-e', 'N8N_VERSION_NOTIFICATIONS_ENABLED=false',
                           '-e', 'N8N_SECURE_COOKIE=false', '-v', f'{volume}:/home/node/.n8n',
                           '-p', f'127.0.0.1:{n8n_port}:5678', '--entrypoint', 'sh'], IMAGE, ['-c', 'sleep 7200'])
        for filename in ('workflow.json', 'credentials.json'):
            run(['docker', 'cp', str(folder / filename), f'{n8n}:/tmp/{filename}'], capture_output=True)
        for args in (['import:credentials', '--input=/tmp/credentials.json'],
                     ['import:workflow', '--input=/tmp/workflow.json']):
            result = run(['docker', 'exec', n8n, 'n8n', *args], capture_output=True, text=True)
            (folder / (args[0].replace(':', '-') + '.log')).write_text(result.stdout)
        (folder / 'credentials.json').unlink()
        # Declare the exact SCRUM-23 topology through the installed AMQP client.
        amqp_path = '/usr/local/lib/node_modules/n8n/node_modules/n8n-nodes-base/dist/nodes/RabbitMQ/GenericFunctions.js'
        script = """
const amqp=require('module').createRequire(require('fs').realpathSync(process.env.AMQP_MODULE))('amqplib');
(async()=>{const c=await amqp.connect({hostname:'rabbit',username:'test_owner',password:process.env.RABBITMQ_DEFAULT_PASS,vhost:'uio-test'});
const ch=await c.createConfirmChannel();const ex='uio.test.work.v1', q='uio.test.n8n.study-registration.v1';
await ch.assertExchange(ex,'direct',{durable:true});await ch.assertExchange(ex+'.failed','direct',{durable:true});
await ch.assertQueue(q+'.failed',{durable:true,arguments:{'x-queue-type':'quorum'}});
await ch.bindQueue(q+'.failed',ex+'.failed','study-registration.failed');
await ch.assertQueue(q,{durable:true,arguments:{'x-queue-type':'quorum','x-delivery-limit':5,
'x-dead-letter-exchange':ex+'.failed','x-dead-letter-routing-key':'study-registration.failed',
'x-dead-letter-strategy':'at-least-once','x-overflow':'reject-publish'}});
await ch.bindQueue(q,ex,'n8n.study-registration.v1');await c.close()})().catch(e=>{console.error(e.message);process.exit(1)});
"""
        def amqp(code, body=None):
            return run(['docker', 'exec', '-i', '-e', f'AMQP_MODULE={amqp_path}', '-e',
                        'RABBITMQ_DEFAULT_PASS', n8n, 'node', '-e', code],
                       input=None if body is None else json.dumps(body), capture_output=True, text=True)
        amqp(script)
        run(['docker', 'exec', n8n, 'n8n', 'publish:workflow', '--id=uioStudyNotificationV1'], capture_output=True)
        run(['docker', 'exec', '-d', n8n, 'sh', '-c', 'n8n start > /tmp/runtime.log 2>&1'], capture_output=True)
        wait(lambda: request(f'http://127.0.0.1:{n8n_port}/healthz/readiness')[0] == 200, 'n8n readiness')

        def command():
            event = str(uuid.uuid4())
            command_id = str(uuid.UUID(bytes=hashlib.md5(f'NotifyStudyRegistered:v1:test:{event}'.encode()).digest(), version=3))
            data = {'commandId': command_id, 'commandType': 'NotifyStudyRegistered', 'schemaVersion': 1,
                    'environment': 'test', 'eventId': event, 'correlationId': str(uuid.uuid4()),
                    'occurredAt': '2026-01-01T00:00:00Z', 'recipient': 'n8n.study-registration.v1',
                    'payload': {'studyId': str(uuid.uuid4()), 'ownerAccountId': str(uuid.uuid4())}}
            body = json.dumps(data)
            sql('studies_test', f"INSERT INTO studies.event_receipt VALUES ('test','{event}','{{}}',now()); "
                f"INSERT INTO studies.notification_command(command_id,environment,event_id,body) VALUES "
                f"('{command_id}','test','{event}','{body}');")
            return data

        def publish(data, copies=1):
            code = """
const fs=require('fs'),amqp=require('module').createRequire(require('fs').realpathSync(process.env.AMQP_MODULE))('amqplib'),d=JSON.parse(fs.readFileSync(0,'utf8'));
(async()=>{const c=await amqp.connect({hostname:'rabbit',username:'test_owner',password:process.env.RABBITMQ_DEFAULT_PASS,vhost:'uio-test'});
const ch=await c.createConfirmChannel(); let returned=false;ch.on('return',()=>returned=true);
for(let i=0;i<COUNT;i++)ch.publish('uio.test.work.v1','n8n.study-registration.v1',Buffer.from(JSON.stringify(d)),{
mandatory:true,persistent:true,contentType:'application/json',messageId:d.commandId,correlationId:d.correlationId,
headers:{environment:d.environment,eventId:d.eventId,schemaVersion:1}});
await ch.waitForConfirms();if(returned)throw Error('Unroutable command');await c.close()})().catch(e=>{console.error(e.message);process.exit(1)});
""".replace('COUNT', str(copies))
            amqp(code, data)

        def count(table, cid, database='automation_test'):
            return int(sql(database, f"SELECT count(*) FROM {table} WHERE command_id='{cid}'"))

        def completed(data):
            wait(lambda: count('studies.notification_outcome', data['commandId'], 'studies_test') == 1,
                 'Callback not persisted in MS-02')
            wait(lambda: sql('automation_test', f"SELECT state FROM callback WHERE command_id='{data['commandId']}'") == 'DELIVERED',
                 'Callback delivery acknowledgement not persisted')

        if foundation:
            foundation.execute(locals())
            return

        first = command()

        def full_path():
            publish(first)
            completed(first)
            assert count('receipt', first['commandId']) == count('notification', first['commandId']) == 1
            status, visible = request(destination, headers=auth)
            assert status == 200 and first['commandId'] in visible
            (folder / 'controlled-notifications.html').write_text(visible)
        case('broker_to_real_n8n_visible_destination_and_mtls_callback', full_path)

        def duplicates():
            publish(first, 12)
            wait(lambda: int(sql('automation_test', f"SELECT count(*) FROM execution_attempt WHERE command_id='{first['commandId']}'")) >= 5,
                 'Concurrent real n8n executions missing')
            assert count('notification', first['commandId']) == 1
            assert count('callback', first['commandId']) == 1
        case('concurrent_duplicate_commands_reuse_logical_outcome', duplicates)

        def contradiction():
            altered = {**first, 'payload': {**first['payload'], 'studyId': str(uuid.uuid4())}}
            publish(altered)
            wait(lambda: int(sql('automation_test', "SELECT count(*) FROM quarantine WHERE reason='COMMAND_ID_CONFLICT'")) > 0,
                 'Conflicting command not quarantined')
            check_failed = """
const amqp=require('module').createRequire(require('fs').realpathSync(process.env.AMQP_MODULE))('amqplib');
(async()=>{const c=await amqp.connect({hostname:'rabbit',username:'test_owner',password:process.env.RABBITMQ_DEFAULT_PASS,vhost:'uio-test'});
const ch=await c.createChannel();const q=await ch.checkQueue('uio.test.n8n.study-registration.v1.failed');
console.log(q.messageCount);await c.close()})().catch(()=>process.exit(1));
"""
            wait(lambda: int(amqp(check_failed).stdout.strip()) >= 1, 'Quorum delivery limit did not dead-letter conflict')
            assert count('notification', first['commandId']) == 1
        case('conflicting_command_quarantined', contradiction)

        def callback(body, timestamp=None, nonce=None, environment='test', invalid=False, tampered=False):
            stamp, nonce = str(int(time.time()) if timestamp is None else timestamp), nonce or str(uuid.uuid4())
            raw = json.dumps(body).encode()
            prefix = f'v1\nPOST\n/api/v1/notification-outcomes\n{environment}\n{stamp}\n{nonce}\n'.encode()
            sig = hmac.new(secret.encode(), prefix + raw, hashlib.sha256).hexdigest()
            headers = {'X-UIO-Timestamp': stamp, 'X-UIO-Nonce': nonce, 'X-UIO-Signature': '0'*64 if invalid else sig}
            if tampered:
                body = {**body, 'status': 'FAILED'}
            return request(f'http://127.0.0.1:{accounts_port}/api/v1/notification-outcomes', body, headers)

        outcome = json.loads(sql('automation_test', f"SELECT body FROM callback WHERE command_id='{first['commandId']}'"))

        def callback_security():
            nonce = str(uuid.uuid4())
            assert callback(outcome, nonce=nonce)[0] == 200
            assert callback(outcome, nonce=nonce)[0] == 409
            assert callback(outcome, invalid=True)[0] == 401
            assert callback(outcome, tampered=True)[0] == 401
            assert callback(outcome, timestamp=int(time.time())-301)[0] == 401
            assert callback(outcome, timestamp=int(time.time())+60)[0] == 401
            assert callback({**outcome, 'environment': 'qa'}, environment='qa')[0] == 401
            assert callback({**outcome, 'environment': 'qa'})[0] == 400
            assert callback({**outcome, 'status': 'FAILED'})[0] == 409
            assert callback({**outcome, 'commandId': str(uuid.uuid4())})[0] == 409
            with ThreadPoolExecutor(max_workers=4) as pool:
                assert all(r[0] == 200 for r in pool.map(lambda _: callback(outcome), range(8)))
            assert count('studies.notification_outcome', first['commandId'], 'studies_test') == 1
        case('signed_callback_freshness_environment_replay_conflicts_and_concurrency', callback_security)

        def restart_and_callback_failure():
            nonlocal accounts
            run(['docker', 'stop', '--time=5', accounts], capture_output=True)
            data = command()
            publish(data)
            wait(lambda: count('notification', data['commandId']) == 1, 'Notification during callback outage')
            wait(lambda: int(sql('automation_test', f"SELECT attempts FROM callback WHERE command_id='{data['commandId']}'")) >= 1,
                 'Callback retry missing')
            run(['docker', 'restart', adapter], capture_output=True)
            run(['docker', 'start', accounts], capture_output=True)
            wait(lambda: request(f'http://127.0.0.1:{accounts_port}/actuator/health/readiness')[0] == 200, 'MS-01 restarted')
            completed(data)
            publish(data, 3)
            assert count('notification', data['commandId']) == 1
        case('callback_outage_and_adapter_restart_preserve_outcome', restart_and_callback_failure)

        def destination_failure():
            data = command()
            # A real PostgreSQL trigger fails the destination transaction, leaving the receipt committed.
            sql('automation_test', "CREATE FUNCTION fail_destination() RETURNS trigger LANGUAGE plpgsql AS $$ "
                "BEGIN RAISE EXCEPTION 'synthetic destination unavailable'; END $$; "
                "CREATE TRIGGER fail_destination BEFORE INSERT ON notification FOR EACH ROW EXECUTE FUNCTION fail_destination();")
            publish(data)
            wait(lambda: count('receipt', data['commandId']) == 1, 'Receipt missing before destination failure')
            assert count('notification', data['commandId']) == 0
            sql('automation_test', 'DROP TRIGGER fail_destination ON notification; DROP FUNCTION fail_destination();')
            # Original body and identities are used for operator recovery even after broker delivery-limit exhaustion.
            publish(data)
            completed(data)
            assert count('notification', data['commandId']) == 1
        case('destination_failure_rollback_and_original_command_recovery', destination_failure)

        def lost_responses():
            data = command()
            for stage in ('notify', 'callback'):
                run(['docker', 'exec', proxy, 'touch', '/tmp/drop-' + stage], capture_output=True)
            publish(data)
            completed(data)
            for stage in ('notify', 'callback'):
                run(['docker', 'exec', proxy, 'test', '-f', '/tmp/dropped-' + stage], capture_output=True)
            assert count('notification', data['commandId']) == 1
            assert int(sql('automation_test', f"SELECT attempts FROM callback WHERE command_id='{data['commandId']}'")) >= 2
        case('real_n8n_lost_destination_and_callback_http_responses', lost_responses)

        def lost_broker_ack_and_restart():
            data = command()
            run(['docker', 'exec', proxy, 'touch', '/tmp/hold-notify'], capture_output=True)
            publish(data)
            wait(lambda: subprocess.run(['docker', 'exec', proxy, 'test', '-f', '/tmp/held-notify'],
                                        capture_output=True).returncode == 0, 'Destination hold missing')
            run(['docker', 'kill', n8n], capture_output=True)
            run(['docker', 'start', n8n], capture_output=True)
            run(['docker', 'exec', proxy, 'rm', '/tmp/hold-notify'], capture_output=True)
            run(['docker', 'restart', rabbit], capture_output=True)
            wait(lambda: subprocess.run(['docker', 'exec', '--user', 'rabbitmq', rabbit, 'rabbitmq-diagnostics', '-q', 'ping'],
                                        capture_output=True).returncode == 0, 'Rabbit restart readiness')
            run(['docker', 'exec', '-d', n8n, 'sh', '-c', 'n8n start > /tmp/runtime.log 2>&1'], capture_output=True)
            completed(data)
            wait(lambda: int(sql('automation_test', f"SELECT count(*) FROM execution_attempt WHERE command_id='{data['commandId']}'")) >= 2,
                 'Unacked message did not survive n8n/broker restart')
            assert count('notification', data['commandId']) == 1
        case('real_n8n_and_broker_restart_before_consumer_ack', lost_broker_ack_and_restart)

        def callback_lease_recovery():
            data = command()
            run(['docker', 'exec', proxy, 'touch', '/tmp/hold-callback'], capture_output=True)
            publish(data)
            wait(lambda: subprocess.run(['docker', 'exec', proxy, 'test', '-f', '/tmp/held-callback'],
                                        capture_output=True).returncode == 0, 'Callback hold missing')
            run(['docker', 'kill', adapter], capture_output=True)
            assert sql('automation_test', f"SELECT state FROM callback WHERE command_id='{data['commandId']}'") == 'IN_FLIGHT'
            run(['docker', 'exec', proxy, 'rm', '/tmp/hold-callback'], capture_output=True)
            run(['docker', 'start', adapter], capture_output=True)
            completed(data)
            assert count('notification', data['commandId']) == 1
            assert int(sql('automation_test', f"SELECT attempts FROM callback WHERE command_id='{data['commandId']}'")) >= 2
        case('callback_worker_killed_after_remote_commit_recovers_expired_lease', callback_lease_recovery)

        def bounded_callback_recovery():
            nonlocal accounts
            run(['docker', 'stop', '--time=5', accounts], capture_output=True)
            data = command()
            publish(data)
            wait(lambda: sql('automation_test', f"SELECT state FROM callback WHERE command_id='{data['commandId']}'") == 'FAILED',
                 'Callback attempts not bounded', seconds=100)
            assert sql('automation_test', f"SELECT attempts FROM callback WHERE command_id='{data['commandId']}'") == '5'
            run(['docker', 'restart', adapter], capture_output=True)
            assert sql('automation_test', f"SELECT state FROM callback WHERE command_id='{data['commandId']}'") == 'FAILED'
            run(['docker', 'start', accounts], capture_output=True)
            wait(lambda: request(f'http://127.0.0.1:{accounts_port}/actuator/health/readiness')[0] == 200, 'MS-01 recovery')
            sql('automation_test', f"UPDATE callback SET state='PENDING', attempts=0, next_attempt_at=now(), "
                f"lease_until=NULL, lease_token=NULL WHERE command_id='{data['commandId']}' AND state='FAILED'")
            completed(data)
            assert count('notification', data['commandId']) == 1
        case('bounded_callback_exhaustion_restart_and_operator_recovery', bounded_callback_recovery)

        def uncertain_results():
            data = command()
            # Commit a destination result then abandon the response, simulating a lost HTTP acknowledgement.
            properties = {'messageId': data['commandId'], 'correlationId': data['correlationId'], 'contentType': 'application/json',
                          'deliveryMode': 2, 'headers': {'environment': 'test', 'eventId': data['eventId'], 'schemaVersion': 1}}
            assert request(destination + '/receive', {'command': data, 'properties': properties, 'executionId': '999999'}, auth)[0] == 200
            assert request(destination + '/notify', {'commandId': data['commandId']}, auth)[0] == 200
            # Broker redelivery after lost consumer acknowledgement must reuse this committed result.
            publish(data, 3)
            completed(data)
            assert count('notification', data['commandId']) == 1
            # A lost callback acknowledgement is reconciled by sending the exact persisted outcome again.
            saved = json.loads(sql('automation_test', f"SELECT body FROM callback WHERE command_id='{data['commandId']}'"))
            assert callback(saved)[0] == 200
            assert count('studies.notification_outcome', data['commandId'], 'studies_test') == 1
        case('component_uncertain_destination_and_callback_acknowledgements', uncertain_results)

        # Stop every process before taking a consistent SQLite + WAL snapshot. n8n changes its process
        # title, so matching the original CLI command line is not a reliable shutdown boundary.
        time.sleep(2)
        run(['docker', 'stop', '--time=5', n8n], capture_output=True)
        run(['docker', 'cp', f'{n8n}:/home/node/.n8n/database.sqlite', str(folder / 'executions.sqlite')], capture_output=True)
        subprocess.run(['docker', 'cp', f'{n8n}:/home/node/.n8n/database.sqlite-wal',
                        str(folder / 'executions.sqlite-wal')], capture_output=True, check=False)
        db = sqlite3.connect(folder / 'executions.sqlite')
        try:
            records = db.execute('SELECT id, status, workflowId FROM execution_entity').fetchall()
        finally:
            db.close()
        assert any(r[1] == 'success' for r in records), 'No persisted real n8n execution'
        assert any(str(r[0]) == outcome['executionId'] and r[1] == 'success' for r in records), 'First outcome lacks successful persisted n8n execution'
        assert all(outcome[key] == first[key] for key in ('environment', 'commandId', 'eventId', 'correlationId'))
        logical_runs = json.loads(sql('automation_test', "SELECT json_agg(json_build_object("
            "'commandId', command_id, 'eventId', command->>'eventId', 'correlationId', command->>'correlationId', "
            "'executionId', execution_id, 'state', state)) FROM receipt"))
        persisted_ids = {str(row[0]) for row in records}
        assert all(row['executionId'] in persisted_ids or row['executionId'] == '999999' for row in logical_runs), 'Missing real n8n execution record'
        evidence = {'workflowId': 'uioStudyNotificationV1', 'n8nVersion': '2.49.8', 'executions': records,
                    'logicalRuns': logical_runs, 'componentOnlyExecutionIds': ['999999'],
                    'firstCommand': first, 'firstOutcome': outcome,
                    'n8nImageDigests': json.loads(run(['docker', 'image', 'inspect', IMAGE, '--format', '{{json .RepoDigests}}'],
                                                    capture_output=True, text=True).stdout),
                    'serviceJarSha256': {service: hashlib.sha256((folder / (service + '.jar')).read_bytes()).hexdigest()
                                         for service in ('studies', 'accounts-access')},
                    'receiptCount': int(sql('automation_test', 'SELECT count(*) FROM receipt')),
                    'notificationCount': int(sql('automation_test', 'SELECT count(*) FROM notification')),
                    'callbackCount': int(sql('studies_test', 'SELECT count(*) FROM studies.notification_outcome'))}
        (folder / 'full-path.json').write_text(json.dumps(evidence, indent=2))
        (folder / 'executions.sqlite').unlink()  # Contains credential metadata; never publish it.
        (folder / 'executions.sqlite-wal').unlink(missing_ok=True)
        (folder / 'executions.sqlite-shm').unlink(missing_ok=True)
        print(f'Real n8n evidence: {folder}', flush=True)
    except Exception as error:
        if not suite.findall('.//failure'):
            ET.SubElement(ET.SubElement(suite, 'testcase', name='bootstrap_or_execution_evidence'),
                          'failure', message=type(error).__name__).text = str(error)
        raise
    finally:
        evidence_error = None
        if foundation:
            try:
                foundation.finish(locals())
            except Exception as error:
                evidence_error = error
                ET.SubElement(ET.SubElement(suite, 'testcase', name='artifact_identity_evidence'),
                              'failure', message=type(error).__name__).text = 'Executed artifact metadata could not be recorded'
        suite.set('tests', str(len(suite)))
        suite.set('failures', str(len(suite.findall('.//failure'))))
        ET.ElementTree(suite).write(folder / 'TEST-real-n8n.xml', encoding='utf-8', xml_declaration=True)
        (folder / 'credentials.json').unlink(missing_ok=True)
        (folder / 'executions.sqlite').unlink(missing_ok=True)
        (folder / 'executions.sqlite-wal').unlink(missing_ok=True)
        (folder / 'executions.sqlite-shm').unlink(missing_ok=True)
        for name in reversed(containers):
            with (folder / (name + '.log')).open('w', encoding='utf-8') as log:
                subprocess.run(['docker', 'logs', name], stdout=log, stderr=subprocess.STDOUT, check=False)
            if 'n8n' in name:
                subprocess.run(['docker', 'cp', f'{name}:/tmp/runtime.log', str(folder / 'n8n-runtime.log')], capture_output=True)
            subprocess.run(['docker', 'rm', '-f', '-v', name], capture_output=True, check=False)
        subprocess.run(['docker', 'volume', 'rm', volume], capture_output=True, check=False)
        subprocess.run(['docker', 'network', 'rm', network], capture_output=True, check=False)
        if foundation:
            foundation.cleanup()
        for log in folder.glob('*.log'):
            content = log.read_text(encoding='utf-8', errors='replace')
            for sensitive in (password, token, secret, env['N8N_ENCRYPTION_KEY']):
                content = content.replace(sensitive, '[REDACTED]')
            log.write_text(content, encoding='utf-8')
        if evidence_error is not None:
            raise evidence_error


if __name__ == '__main__':
    main()
