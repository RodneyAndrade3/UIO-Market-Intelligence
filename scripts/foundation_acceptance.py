"""Integrated synthetic acceptance using the unchanged production validators and workflow.

Run via test_foundation.py. Infrastructure and component checks are shared with SCRUM-24.
"""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import hashlib
import json
import math
from pathlib import Path
import sqlite3
import subprocess
import threading
import time
import urllib.request
import uuid
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
STUDY = {'businessIdea': 'Synthetic coffee shop', 'objective': 'Inspect synthetic competition',
         'geographicReference': 'synthetic:quito-pilot', 'geographicVersion': 1,
         'proposedAudience': 'Hypothesis: commuters; requires actual evidence'}


def execution_records(path):
    # sqlite3's transaction context does not close its file handle on exit.
    with closing(sqlite3.connect(path)) as db:
        return db.execute('SELECT id,status,workflowId FROM execution_entity').fetchall()


def snapshot_cleanup_probe(folder):
    suite = ET.Element('testsuite', name='foundation.unit.snapshot', tests='1', failures='0')
    case = ET.SubElement(suite, 'testcase', classname='unit.sqlite', name='snapshot_read_releases_file_for_cleanup')
    path = folder / ('snapshot-probe-' + uuid.uuid4().hex + '.sqlite')
    try:
        with closing(sqlite3.connect(path)) as db:
            db.execute('CREATE TABLE execution_entity(id TEXT,status TEXT,workflowId TEXT)')
            db.execute("INSERT INTO execution_entity VALUES ('1','success','synthetic')")
            db.commit()
        assert execution_records(path) == [('1', 'success', 'synthetic')]
        path.unlink()  # Windows rejects this while any SQLite reader still owns the file.
        assert not path.exists()
    except Exception as error:
        suite.set('failures', '1')
        ET.SubElement(case, 'failure', message=type(error).__name__).text = 'Snapshot reader or file release failed'
        raise
    finally:
        ET.ElementTree(suite).write(folder / 'TEST-snapshot-unit.xml', encoding='utf-8', xml_declaration=True)


class Foundation:
    def __init__(self, duration, *, api_only=False):
        self.duration = duration
        self.api_only = api_only
        self.source_sha = subprocess.run(['git', 'rev-parse', 'HEAD'], cwd=ROOT, capture_output=True, text=True).stdout.strip()
        self.source_dirty = bool(subprocess.run(['git', 'status', '--porcelain'], cwd=ROOT, capture_output=True, text=True).stdout.strip())
        self.users = [dict(subject=str(uuid.uuid4()), identity=str(uuid.uuid4()),
                           account=str(uuid.uuid4()), email=f'owner{i}@example.test') for i in range(20)]
        self.denied = dict(subject=str(uuid.uuid4()), identity=str(uuid.uuid4()),
                           account=str(uuid.uuid4()), email='denied@example.test')
        self.users.append(self.denied)
        self.traces = []

    def prepare(self, context):
        self.context = context
        snapshot_cleanup_probe(context['folder'])
        run, start, port, env = (context[k] for k in ('run', 'start', 'port', 'env'))
        self.internal_network = run(['docker', 'network', 'inspect', '--format', '{{.Internal}}', context['network']],
                                    capture_output=True, text=True).stdout.strip() == 'true'
        assert self.internal_network, 'Runtime network must deny internet egress'
        self.web_port, self.provider_port = port(), port()
        # Docker Desktop does not publish ports on internal networks. A narrow ingress
        # proxy is the only dual-network container; application workloads stay internal.
        self.ingress_network = context['network'] + '-ingress'
        run(['docker', 'network', 'create', self.ingress_network], capture_output=True)
        routes = [(context['accounts_port'], 8080, 'accounts-access:8080'),
                  (context['studies_port'], 8081, 'studies:8080'),
                  (context['n8n_port'], 5678, 'n8n:5678'),
                  (context['destination_port'], 8090, 'automation:8090'),
                  (self.provider_port, 9000, 'provider:9000')]
        if not self.api_only:
            routes.append((self.web_port, 80, 'web:80'))
        config = context['folder'] / 'ingress.conf'
        config.write_text('events {}\nhttp { access_log off; resolver 127.0.0.11 valid=1s;\n' + ''.join(
            f'server {{ listen {inside}; location / {{ set $target http://{target}; proxy_pass $target; }} }}\n'
            for _, inside, target in routes) + '}\n')
        self.ingress = 'uio-foundation-ingress-' + context['suffix']
        bindings = [arg for outside, inside, _ in routes for arg in ('-p', f'127.0.0.1:{outside}:{inside}')]
        run(['docker', 'run', '-d', '--name', self.ingress, '--network', self.ingress_network, *bindings,
             '-v', f'{config}:/etc/nginx/nginx.conf:ro', 'nginx:1.28.2-alpine'], capture_output=True)
        context['containers'].append(self.ingress)
        run(['docker', 'network', 'connect', context['network'], self.ingress], capture_output=True)
        env.update(SYNTHETIC_USERS=json.dumps(self.users), SYNTHETIC_PASSWORD=context['password'],
                   SYNTHETIC_WEB_ORIGIN=f'http://127.0.0.1:{self.web_port}')
        self.provider = start('provider', ['--network-alias', 'accounts-access',
            '-e', 'SYNTHETIC_USERS', '-e', 'SYNTHETIC_PASSWORD', '-e', 'SYNTHETIC_WEB_ORIGIN',
            '-p', f'127.0.0.1:{context["accounts_port"]}:8080',
            '-p', f'127.0.0.1:{self.provider_port}:9000',
            '-v', f'{ROOT / "scripts/fixtures/foundation_provider.cjs"}:/provider.cjs:ro'],
            'node:22.22.2-alpine', ['node', '/provider.cjs'])
        self.kafka = start('kafka', [
            '-e', 'KAFKA_NODE_ID=1', '-e', 'KAFKA_PROCESS_ROLES=broker,controller',
            '-e', 'KAFKA_LISTENERS=INTERNAL://:29092,CONTROLLER://:9093',
            '-e', 'KAFKA_ADVERTISED_LISTENERS=INTERNAL://kafka:29092',
            '-e', 'KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT',
            '-e', 'KAFKA_INTER_BROKER_LISTENER_NAME=INTERNAL', '-e', 'KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER',
            '-e', 'KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093',
            '-e', 'KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1', '-e', 'KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0',
            '-e', 'KAFKA_AUTO_CREATE_TOPICS_ENABLE=false', '-e', 'KAFKA_HEAP_OPTS=-Xms256m -Xmx512m'],
            'apache/kafka:4.1.2')
        context['wait'](lambda: subprocess.run(['docker', 'exec', self.kafka, '/opt/kafka/bin/kafka-topics.sh',
            '--bootstrap-server', 'localhost:29092', '--list'], capture_output=True).returncode == 0, 'Kafka readiness')
        self.delivery = {'UIO_DELIVERY_ENABLED': 'true', 'KAFKA_BOOTSTRAP_SERVERS': 'kafka:29092',
                         'RABBITMQ_HOST': 'rabbit', 'RABBITMQ_USER': 'test_owner',
                         'RABBITMQ_PASSWORD': context['password'], 'RABBITMQ_VHOST': 'uio-test'}
        self.auth = {'SUPABASE_ISSUER': 'https://foundation.synthetic.invalid/auth/v1',
                     'SUPABASE_JWKS_URI': 'http://127.0.0.1:9000/auth/v1/.well-known/jwks.json',
                     'SUPABASE_USER_URI': 'http://127.0.0.1:9000/auth/v1/user',
                     'SUPABASE_JWT_ALGORITHM': 'RS256'}

    def api_study(self, c):
        # Keep the same owner and key as the browser flow for the replay checks.
        req = urllib.request.Request(self.api + '/api/v1/studies', data=json.dumps(STUDY).encode(),
                                     headers={'Content-Type': 'application/json',
                                              'Authorization': 'Bearer ' + self.tokens[0],
                                              'Idempotency-Key': 'browser-foundation'})
        with urllib.request.urlopen(req, timeout=10) as response:
            assert response.status == 201
            study = json.load(response)
            correlation = response.headers['X-Correlation-Id']
        assert correlation and study['ownerAccountId'] == self.users[0]['account']

        def delivered():
            status, page = self.request(c['destination'], headers=c['auth'])
            if status != 200 or 'Synthetic internal study registration received' not in page:
                return False
            assert page.count('<p>') == 1
            (c['folder'] / 'controlled-notifications.html').write_text(page, encoding='utf-8')
            return True

        c['wait'](delivered, 'First study notification did not reach the controlled destination')
        return {'study': study, 'correlationId': correlation}

    def browser_study(self, c):
        run, env, folder = c['run'], c['env'], c['folder']
        web_image = 'uio/foundation-web:' + c['suffix']
        print('Building the production web assets for real Chromium acceptance', flush=True)
        run(['docker', 'build', '-t', web_image, '--build-arg',
             f'VITE_SUPABASE_URL=http://127.0.0.1:{self.provider_port}', '--build-arg',
             'VITE_SUPABASE_PUBLISHABLE_KEY=sb_publishable_synthetic_test_only', 'clients/web'], cwd=ROOT, capture_output=True)
        c['start']('web', ['-p', f'127.0.0.1:{self.web_port}:80'], web_image)
        env.update(FOUNDATION_WEB=f'http://127.0.0.1:{self.web_port}', FOUNDATION_OUTPUT=str(folder),
                   FOUNDATION_DESTINATION=c['destination'], FOUNDATION_STUDY=json.dumps(STUDY))
        run(['node', str(ROOT / 'scripts/foundation_browser.cjs')], cwd=ROOT)
        return json.loads((folder / 'browser-study.json').read_text())

    def execute(self, c):
        self.context = c
        print('Real services and n8n ready; provisioning isolated synthetic identities', flush=True)
        run, sql, case, wait, request = (c[k] for k in ('run', 'sql', 'case', 'wait', 'request'))
        folder = c['folder']
        self.api = f'http://127.0.0.1:{c["accounts_port"]}'
        self.provider_url = f'http://127.0.0.1:{self.provider_port}/auth/v1/token?grant_type=password'
        self.sql, self.request = sql, request
        issuer = self.auth['SUPABASE_ISSUER']
        for user in self.users:
            sql('accounts_test', f"INSERT INTO accounts.account(id,active) VALUES ('{user['account']}',true); "
                f"INSERT INTO accounts.external_identity VALUES ('{issuer}','{user['subject']}','{user['account']}',true); "
                f"INSERT INTO accounts.account_role VALUES ('{user['account']}','{'OPERATOR' if user == self.denied else 'STUDY_OWNER'}'); "
                f"INSERT INTO accounts.approved_provider_identity VALUES ('{issuer}','{user['subject']}','email','{user['identity']}');")
        self.tokens = [self.login(user) for user in self.users]
        first = {}
        if self.api_only:
            case('authenticated_rest_creation_and_real_n8n_destination', lambda: first.update(self.api_study(c)))
        else:
            case('chromium_login_api_creation_and_real_n8n_visible_destination', lambda: first.update(self.browser_study(c)))
        study_id = first['study']['id']
        self.first = self.command_for(study_id)
        c['completed'](self.first)
        assert self.first['commandId'] in (folder / 'controlled-notifications.html').read_text()
        assert first['correlationId'] == self.first['correlationId']

        def access_and_validation():
            assert request(self.api + '/api/v1/account')[0] == 401
            assert self.post('no-session', token='')[0] == 401
            assert self.post('denied', token=self.tokens[-1])[0] == 403
            forged = self.tokens[0].split('.')
            forged[2] = 'A' * len(forged[2])
            assert self.post('forged', token='.'.join(forged))[0] == 401
            assert self.post('owner-injection', {**STUDY, 'ownerAccountId': self.users[1]['account']})[0] == 400
            for delta in ({'businessIdea': ''}, {'businessIdea': 'x' * 501}, {'objective': ' '},
                          {'objective': 'x' * 2001}, {'geographicReference': 'real:unverified'},
                          {'geographicVersion': 2}, {'geographicVersion': 0}, {'geographicVersion': 1.5},
                          {'activity': 'injected'}, {'audienceStatus': 'VALIDATED'}):
                assert self.post('invalid', {**STUDY, **delta})[0] == 400, delta
            assert first['study']['synthetic'] and first['study']['geographicStatus'] == 'SYNTHETIC_UNVERIFIED'
            assert first['study']['audienceStatus'] == 'PROPOSED'
            other = self.post('browser-foundation', owner=1)
            assert other[0] == 201 and other[1]['id'] != study_id
            assert other[1]['ownerAccountId'] == self.users[1]['account']
            assert self.post('browser-foundation', {**STUDY, 'objective': 'Contradiction'})[0] == 409
            assert self.post('browser-foundation', {**STUDY, 'objective': 'Contradiction'}, owner=1)[0] == 409
            assert self.post('browser-foundation')[1] == first['study']
            # A signed session cannot override a revoked provider approval.
            user = self.users[19]
            sql('accounts_test', f"DELETE FROM accounts.approved_provider_identity WHERE subject='{user['subject']}'")
            assert request(self.api + '/api/v1/account', headers={'Authorization': 'Bearer ' + self.tokens[19]})[0] == 401
            sql('accounts_test', f"INSERT INTO accounts.approved_provider_identity VALUES ('{issuer}','{user['subject']}','email','{user['identity']}')")
            # No read/update product routes exist; knowing another study ID grants no access.
            assert request(self.api + '/api/v1/studies/' + study_id,
                           headers={'Authorization': 'Bearer ' + self.tokens[1]})[0] == 403
            with ThreadPoolExecutor(max_workers=8) as pool:
                responses = list(pool.map(lambda _: self.post('browser-foundation'), range(12)))
            assert all(status == 200 and study == first['study'] for status, study in responses)
            assert sql('studies_test', f"SELECT count(*) FROM studies.idempotency_receipt WHERE study_id='{study_id}'") == '1'
            assert sql('studies_test', f"SELECT count(*) FROM studies.study WHERE owner_account_id='{self.users[0]['account']}'") == '1'
            assert sql('studies_test', f"SELECT count(*) FROM studies.study WHERE owner_account_id='{self.users[1]['account']}'") == '1'
            sql('accounts_test', f"UPDATE accounts.account SET active=false WHERE id='{self.denied['account']}'")
            assert request(self.api + '/api/v1/account', headers={'Authorization': 'Bearer ' + self.tokens[-1]})[0] == 401
        case('real_validator_owner_isolation_input_validation_and_http_idempotency', access_and_validation)

        def duplicate_kafka():
            event = json.loads(sql('studies_test', f"SELECT event_body FROM studies.event_receipt WHERE event_id='{self.first['eventId']}'"))
            before = int(sql('studies_test', f"SELECT count(*) FROM studies.event_inbox WHERE record_key='{study_id}'"))
            run(['docker', 'exec', '-i', self.kafka, '/opt/kafka/bin/kafka-console-producer.sh',
                 '--bootstrap-server', 'localhost:29092', '--topic', 'uio.test.studies.StudyCreated.v1',
                 '--property', 'parse.key=true', '--property', 'key.separator=|'],
                input=''.join(study_id + '|' + json.dumps(event) + '\n' for _ in range(5)), capture_output=True, text=True)
            wait(lambda: int(sql('studies_test', f"SELECT count(*) FROM studies.event_inbox WHERE record_key='{study_id}'")) >= before + 5,
                 'Repeated Kafka records were not durably consumed')
            wait(lambda: sql('studies_test', "SELECT count(*) FROM studies.event_inbox WHERE delivery_state<>'DELIVERED'") == '0',
                 'Kafka replays were not settled')
            self.assert_single(self.first)
        case('repeated_real_kafka_records_keep_one_command_and_notification', duplicate_kafka)

        def duplicate_commands_callbacks():
            c['publish'](self.first, 8)
            wait(lambda: int(sql('automation_test', f"SELECT count(*) FROM execution_attempt WHERE command_id='{self.first['commandId']}'")) >= 3,
                 'Real duplicate n8n executions missing')
            outcome = json.loads(sql('automation_test', f"SELECT body FROM callback WHERE command_id='{self.first['commandId']}'"))
            # Use the exact production signing envelope, with a fresh nonce per retry.
            import hmac
            def callback(nonce, invalid=False):
                stamp = str(int(time.time()))
                raw = json.dumps(outcome).encode()
                prefix = f'v1\nPOST\n/api/v1/notification-outcomes\ntest\n{stamp}\n{nonce}\n'.encode()
                signature = hmac.new(c['secret'].encode(), prefix + raw, hashlib.sha256).hexdigest()
                return request(self.api + '/api/v1/notification-outcomes', outcome,
                    {'X-UIO-Timestamp': stamp, 'X-UIO-Nonce': nonce, 'X-UIO-Signature': '0' * 64 if invalid else signature})[0]
            nonce = str(uuid.uuid4())
            assert callback(nonce) == 200 and callback(nonce) == 409
            assert callback(str(uuid.uuid4()), True) == 401
            with ThreadPoolExecutor(max_workers=4) as pool:
                assert all(status == 200 for status in pool.map(lambda _: callback(str(uuid.uuid4())), range(8)))
            self.assert_single(self.first)
        case('duplicate_rabbit_commands_and_signed_callbacks_keep_one_logical_result', duplicate_commands_callbacks)

        def recovery():
            started = time.monotonic()
            # Brokers absent at commit; outbox and inbox retain the original identities.
            run(['docker', 'stop', '--time=3', self.kafka, c['rabbit']], capture_output=True)
            status, draft = self.post('broker-recovery')
            assert status == 201
            event = sql('studies_test', f"SELECT event_id FROM studies.outbox WHERE aggregate_id='{draft['id']}'")
            run(['docker', 'restart', c['studies']], capture_output=True)
            run(['docker', 'start', self.kafka], capture_output=True)
            wait(lambda: self.ready(c['studies_port']), 'MS-02 recovery')
            wait(lambda: sql('studies_test', f"SELECT count(*) FROM studies.notification_command WHERE event_id='{event}'") == '1',
                 'Original event did not recover', seconds=180)
            command = self.command_for(draft['id'])
            assert command['eventId'] == event
            assert sql('studies_test', f"SELECT delivery_state FROM studies.notification_command WHERE command_id='{command['commandId']}'") in ('PENDING', 'IN_FLIGHT')
            run(['docker', 'start', c['rabbit']], capture_output=True)
            wait(lambda: subprocess.run(['docker', 'exec', '--user', 'rabbitmq', c['rabbit'],
                'rabbitmq-diagnostics', '-q', 'ping'], capture_output=True).returncode == 0, 'RabbitMQ recovery readiness')
            # n8n can retain activation backoff after broker DNS disappears. Restart the
            # runtime explicitly; the queue, workflow and original command stay durable.
            run(['docker', 'restart', c['n8n']], capture_output=True)
            run(['docker', 'exec', c['n8n'], 'n8n', 'publish:workflow', '--id=uioStudyNotificationV1'], capture_output=True)
            run(['docker', 'exec', '-d', c['n8n'], 'sh', '-c', 'n8n start > /tmp/runtime.log 2>&1'], capture_output=True)
            wait(lambda: request(f'http://127.0.0.1:{c["n8n_port"]}/healthz/readiness')[0] == 200, 'n8n recovery readiness')
            c['completed'](command)
            assert self.post('broker-recovery')[1] == draft
            self.assert_single(command)
            self.traces.append(self.trace(command))
            # Callback outage after a real HTTP creation, then original durable callback retry.
            run(['docker', 'stop', '--time=3', c['adapter']], capture_output=True)
            status, delayed = self.post('callback-recovery')
            assert status == 201
            wait(lambda: sql('studies_test', f"SELECT count(*) FROM studies.notification_command WHERE body->'payload'->>'studyId'='{delayed['id']}'") == '1',
                 'Recovery command missing')
            run(['docker', 'start', c['adapter']], capture_output=True)
            command = self.command_for(delayed['id'])
            wait(lambda: request(c['destination'], headers=c['auth'])[0] == 200, 'Destination recovery readiness')
            # Bounded n8n attempts can dead-letter while the destination is offline.
            # Operator redelivery uses the exact committed command, even if an earlier
            # delivery is still in flight; the logical effect must remain singular.
            c['publish'](command)
            c['completed'](command)
            run(['docker', 'stop', '--time=3', c['accounts']], capture_output=True)
            # Replay the durable callback with the same body while the facade is down.
            sql('automation_test', f"UPDATE callback SET state='PENDING',attempts=0,next_attempt_at=now() WHERE command_id='{command['commandId']}'")
            wait(lambda: int(sql('automation_test', f"SELECT attempts FROM callback WHERE command_id='{command['commandId']}'")) >= 1,
                 'Callback outage was not exercised')
            run(['docker', 'restart', c['adapter']], capture_output=True)
            run(['docker', 'start', c['accounts']], capture_output=True)
            wait(lambda: self.ready(c['accounts_port']), 'MS-01 recovery')
            c['completed'](command)
            self.assert_single(command)
            self.traces.append(self.trace(command))
            self.recovery_seconds = time.monotonic() - started
        case('committed_http_request_recovers_after_brokers_services_and_callback_outage', recovery)

        case('bounded_interactive_load_and_complete_pipeline_drain', lambda: self.load(c))
        self.assert_single(self.first)
        self.traces.insert(0, self.trace(self.first))
        (folder / 'foundation-trace.json').write_text(json.dumps({
            'synthetic': True, 'environment': 'local disposable containers',
            'creationSurface': 'authenticated REST API' if self.api_only else 'existing browser login then REST API; no study-creation screen',
            'traces': self.traces, 'recoverySeconds': self.recovery_seconds,
            'scope': {'paidRuntimeCalls': False, 'runtimeNetworkInternal': self.internal_network,
                      'geography': 'SYNTHETIC_UNVERIFIED', 'audience': 'hypothesis',
                      'demandOrDemographicInference': False, 'surveyPublication': False},
        }, indent=2))
        self.record_executions(c)

    def ready(self, port):
        return self.request(f'http://127.0.0.1:{port}/actuator/health/readiness')[0] == 200

    def login(self, user):
        status, body = self.request(self.provider_url, {'email': user['email'], 'password': self.context['password']})
        assert status == 200
        return json.loads(body)['access_token']

    def post(self, key, body=None, owner=0, token=None):
        status, raw = self.request(self.api + '/api/v1/studies', STUDY if body is None else body,
            {'Authorization': 'Bearer ' + (self.tokens[owner] if token is None else token), 'Idempotency-Key': key})
        return status, json.loads(raw) if raw else None

    def command_for(self, study):
        return json.loads(self.sql('studies_test', f"SELECT body FROM studies.notification_command WHERE body->'payload'->>'studyId'='{study}'"))

    def assert_single(self, command):
        cid, event = command['commandId'], command['eventId']
        assert self.sql('studies_test', f"SELECT count(*) FROM studies.notification_command WHERE event_id='{event}'") == '1'
        for database, table in [('automation_test', 'notification'), ('automation_test', 'callback'),
                                ('studies_test', 'studies.notification_outcome')]:
            assert self.sql(database, f"SELECT count(*) FROM {table} WHERE command_id='{cid}'") == '1', table

    def trace(self, command):
        outcome = json.loads(self.sql('automation_test', f"SELECT body FROM callback WHERE command_id='{command['commandId']}'"))
        self.assert_single(command)
        persisted = json.loads(self.sql('studies_test', f"SELECT body FROM studies.notification_outcome WHERE command_id='{command['commandId']}'"))
        assert outcome == persisted, 'MS-02 outcome differs from the exact durable signed callback'
        kafka = json.loads(self.sql('studies_test', "SELECT json_agg(json_build_object('topic',topic,"
            "'partition',partition_id,'offset',record_offset,'state',delivery_state)) FROM studies.event_inbox "
            f"WHERE record_key='{command['payload']['studyId']}'"))
        assert kafka and all(record['state'] == 'DELIVERED' for record in kafka)
        return {'studyId': command['payload']['studyId'], 'eventId': command['eventId'],
                'commandId': command['commandId'], 'correlationId': command['correlationId'],
                'n8nExecutionId': outcome['executionId'], 'notificationId': outcome['notificationId'],
                'result': outcome['status'], 'persistedIn': 'MS-02 studies.notification_outcome',
                'persistedOutcomeMatchesCallback': True, 'kafkaRecords': kafka}

    def load(self, c):
        samples, stop = [], threading.Event()
        concurrency_lock = threading.Lock()
        active, peak = 0, 0
        for i in range(20):
            assert self.post('load-owner', owner=i)[0] == 201
        # No warm-up: first protected calls include cold JVM/JWKS/directory work after readiness.
        c['run'](['docker', 'restart', c['accounts']], capture_output=True)
        c['wait'](lambda: self.ready(c['accounts_port']), 'Cold MS-01 readiness')
        self.tokens = [self.login(user) for user in self.users]
        began = time.monotonic()
        def invoke(index, scheduled):
            nonlocal active, peak
            started = time.monotonic()
            with concurrency_lock:
                active += 1
                peak = max(peak, active)
            route = '/api/v1/studies' if index % 5 == 0 else '/api/v1/account'
            operation = 'create' if index % 100 == 0 else ('replay' if index % 5 == 0 else 'read')
            expected = 201 if operation == 'create' else 200
            try:
                if operation == 'create':
                    status, _ = self.post(f'load-created-{index}', owner=(index // 100) % 20)
                elif operation == 'replay':
                    status, _ = self.post('load-owner', owner=index % 20)
                else:
                    status, _ = self.request(self.api + route, headers={'Authorization': 'Bearer ' + self.tokens[index % 20]})
            except OSError:
                status = 0
            finally:
                with concurrency_lock:
                    active -= 1
            sample = {'route': route, 'operation': operation, 'status': status, 'expected': expected,
                      'seconds': time.monotonic() - started,
                      'queueSeconds': started - scheduled}
            samples.append(sample)
            if sum(row['status'] != row['expected'] for row in samples) >= 5 or sample['queueSeconds'] > 2:
                stop.set()
        maximum = self.duration * 5
        with ThreadPoolExecutor(max_workers=20) as pool:
            futures = []
            for index in range(maximum):
                if stop.is_set():
                    break
                scheduled = began + index / 5
                time.sleep(max(0, scheduled - time.monotonic()))
                # Renew isolated provider sessions before their real 15-minute expiry.
                if index and index % 3000 == 0:
                    self.tokens = [self.login(user) for user in self.users]
                futures.append(pool.submit(invoke, index, scheduled))
                if index and index % 300 == 0:
                    print(f'LOAD {index}/{maximum} scheduled requests', flush=True)
            for future in futures:
                future.result()
        if not stop.is_set():
            time.sleep(max(0, began + self.duration - time.monotonic()))
        elapsed = time.monotonic() - began
        def metrics(rows):
            if not rows:
                return {'requests': 0, 'p50Seconds': None, 'p95Seconds': None, 'maxSeconds': None,
                        'unexpectedErrors': 0}
            values = sorted(row['seconds'] for row in rows)
            return {'requests': len(rows), 'p50Seconds': values[math.ceil(len(values) * .5) - 1],
                'p95Seconds': values[math.ceil(len(values) * .95) - 1], 'maxSeconds': max(values),
                'unexpectedErrors': sum(row['status'] != row['expected'] for row in rows)}
        routes = {route: metrics([row for row in samples if row['route'] == route])
                  for route in ('/api/v1/account', '/api/v1/studies')}
        operations = {operation: metrics([row for row in samples if row['operation'] == operation])
                      for operation in ('read', 'replay', 'create')}
        errors = sum(row['status'] != row['expected'] for row in samples)
        drain_start = time.monotonic()
        c['wait'](lambda: self.sql('studies_test', 'SELECT count(*) FROM studies.outbox') ==
                  self.sql('studies_test', 'SELECT count(*) FROM studies.notification_outcome'), 'Load pipeline did not drain', seconds=180)
        totals = {table: int(self.sql(database, f'SELECT count(*) FROM {table}')) for database, table in (
            ('studies_test', 'studies.study'), ('studies_test', 'studies.outbox'),
            ('studies_test', 'studies.notification_command'), ('automation_test', 'notification'),
            ('studies_test', 'studies.notification_outcome'))}
        expected_studies = 24 + math.ceil(maximum / 100)
        passed = (len(samples) == maximum and not stop.is_set() and errors / len(samples) < .01
                  and all(row['requests'] and row['p95Seconds'] <= 2 and row['unexpectedErrors'] / row['requests'] < .01
                          for row in (*routes.values(), *operations.values()))
                  and set(totals.values()) == {expected_studies})
        report = {'classification': 'sustained local baseline' if self.duration == 900 else 'short local check',
                  'users': 20, 'maximumConcurrency': 20, 'targetRequestsPerSecond': 5,
                  'plannedSeconds': self.duration, 'elapsedSeconds': elapsed, 'maximumRequests': maximum,
                  'actualRequests': len(samples), 'unexpectedErrors': errors, 'routes': routes, 'operations': operations,
                  'actualRequestsPerSecond': len(samples) / elapsed, 'peakInFlightRequests': peak,
                  'httpTimeoutSeconds': 10, 'grpcDeadlineSeconds': 5,
                  'stopCriteria': '5 unexpected errors or scheduling delay >2 seconds; fixed request/time ceiling',
                  'stoppedEarly': stop.is_set(),
                  'mix': '80% account reads, 19% idempotent study replays, 1% new creates; 20 pre-created studies',
                  'maximumLogicalStudies': expected_studies,
                  'coldStart': 'MS-01 restarted; protected JVM/JWKS/directory paths receive no warm-up',
                  'pipelineDrainSeconds': time.monotonic() - drain_start, 'logicalTotals': totals,
                  'applicableTargetsPassed': passed, 'rnf001SustainedLocalEvidence': passed and self.duration == 900,
                  'rnf026': 'local automation only; QA saturation ramp and production checks pending authorized environments',
                  'samples': samples}
        (c['folder'] / 'load.json').write_text(json.dumps(report, indent=2))
        suite = ET.Element('testsuite', name='foundation.load.' + ('sustained' if self.duration == 900 else 'short'))
        for label, measured in (*routes.items(), *operations.items()):
            test = ET.SubElement(suite, 'testcase', classname='load', name=label, time=str(elapsed))
            if not measured['requests'] or measured['p95Seconds'] > 2 or measured['unexpectedErrors'] / measured['requests'] >= .01:
                ET.SubElement(test, 'failure', message='RNF-001 p95 or unexpected error threshold exceeded')
        test = ET.SubElement(suite, 'testcase', classname='load', name='volume_stop_and_pipeline_integrity')
        if not passed:
            ET.SubElement(test, 'failure', message='Bounded workload or logical cardinality failed')
        suite.set('tests', str(len(suite)))
        suite.set('failures', str(len(suite.findall('.//failure'))))
        ET.ElementTree(suite).write(c['folder'] / 'TEST-load.xml', encoding='utf-8', xml_declaration=True)
        assert passed, 'RNF-001 applicable thresholds or bounded workload correctness failed; inspect load.json'

    def record_executions(self, c):
        c['run'](['docker', 'stop', '--time=5', c['n8n']], capture_output=True)
        c['run'](['docker', 'cp', f'{c["n8n"]}:/home/node/.n8n/database.sqlite', str(c['folder'] / 'executions.sqlite')], capture_output=True)
        subprocess.run(['docker', 'cp', f'{c["n8n"]}:/home/node/.n8n/database.sqlite-wal', str(c['folder'] / 'executions.sqlite-wal')], capture_output=True)
        records = execution_records(c['folder'] / 'executions.sqlite')
        successes = {str(row[0]) for row in records if row[1] == 'success'}
        logical = json.loads(self.sql('automation_test', "SELECT json_agg(json_build_object('executionId',execution_id,'commandId',command_id)) FROM receipt"))
        assert all(row['executionId'] in successes for row in logical), 'Logical result lacks successful real n8n execution'
        (c['folder'] / 'n8n-executions.json').write_text(json.dumps({'executions': records, 'logicalRuns': logical}, indent=2))

    def finish(self, c):
        folder = c['folder']
        # An allowlist avoids exporting container environment variables or credential metadata.
        identities = []
        for container in c['containers']:
            result = subprocess.run(['docker', 'inspect', '--format', '{{.Image}}', container], capture_output=True, text=True)
            image_id = result.stdout.strip()
            if result.returncode == 0:
                inspect = subprocess.run(['docker', 'image', 'inspect', image_id, '--format', '{{json .RepoDigests}}'], capture_output=True, text=True)
                identities.append({'container': container, 'imageId': image_id,
                    'registryMetadataAvailable': inspect.returncode == 0,
                    'repoDigests': json.loads(inspect.stdout.strip() or 'null') if inspect.returncode == 0 else None})
        (folder / 'artifact-identities.json').write_text(json.dumps({
            'sourceSha': self.source_sha, 'sourceDirty': self.source_dirty,
            'images': identities, 'jars': {name: hashlib.sha256((folder / (name + '.jar')).read_bytes()).hexdigest()
            for name in ('studies', 'accounts-access') if (folder / (name + '.jar')).exists()}}, indent=2))
        for name in ('workflow.json', 'review.json'):
            (folder / name).unlink(missing_ok=True)
    def cleanup(self):
        if hasattr(self, 'ingress_network'):
            subprocess.run(['docker', 'network', 'rm', self.ingress_network], capture_output=True)
