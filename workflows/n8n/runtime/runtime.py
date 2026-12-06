"""n8n infrastructure adapter: owned receipts, controlled destination and callback outbox.

No access to application databases; MS-01 is the only callback route to MS-02.
"""
import hashlib
import hmac
import html
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import ssl
import tempfile
import threading
import time
import urllib.error
import urllib.request
from urllib.parse import urlparse
import uuid

from jsonschema import Draft202012Validator, FormatChecker
import psycopg
from psycopg.conninfo import conninfo_to_dict
from psycopg.rows import dict_row
from psycopg.types.json import Jsonb

ENV = os.environ['UIO_ENVIRONMENT']
TOKEN = os.environ['AUTOMATION_TOKEN']
SECRET = os.environ['UIO_NOTIFICATION_CALLBACK_SECRET']
DSN = os.environ['AUTOMATION_DB_URL']
CALLBACK_URL = os.environ['CALLBACK_URL']
if not re.fullmatch(r'[a-z][a-z0-9-]{0,31}', ENV) or min(len(TOKEN), len(SECRET)) < 32:
    raise ValueError('Invalid automation configuration')
callback_target = urlparse(CALLBACK_URL)
if (not callback_target.hostname or callback_target.username or callback_target.query or callback_target.fragment
        or callback_target.path != '/api/v1/notification-outcomes'
        or callback_target.scheme not in (('http', 'https') if ENV in ('local', 'test') else ('https',))):
    raise ValueError('Invalid callback target; nonlocal environments require HTTPS')
VALIDATOR = Draft202012Validator(json.loads(Path(__file__).with_name('command.schema.json').read_text()),
                                format_checker=FormatChecker())


def tls_configuration():
    db_root = None
    callback_context = ssl.create_default_context()
    if ENV not in ('local', 'test') and 'AUTOMATION_DB_TLS_CA' in os.environ:
        # ECS injects the CA by value. Only the mounted root is accepted by the client.
        db_root = tempfile.TemporaryDirectory(prefix='uio-db-tls-')
        root = Path(db_root.name) / 'rds-ca.pem'
        root.write_text(os.environ['AUTOMATION_DB_TLS_CA'], encoding='ascii')
        root.chmod(0o400)
        ssl.create_default_context(cafile=str(root))
        parameters = conninfo_to_dict(DSN)
        if parameters.get('sslmode') != 'verify-full' or 'sslrootcert' in parameters:
            raise ValueError('Expected verify-full with the injected automation database CA')
        callback_context.load_verify_locations(cadata=os.environ['UIO_CALLBACK_TLS_CA'])
    return db_root, callback_context


DB_ROOT, CALLBACK_CONTEXT = tls_configuration()


def connection():
    tls = {'sslrootcert': str(Path(DB_ROOT.name) / 'rds-ca.pem')} if DB_ROOT else {}
    return psycopg.connect(DSN, row_factory=dict_row, connect_timeout=3, **tls,
                          options='-c statement_timeout=5000 -c lock_timeout=3000')


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(',', ':'))


def quarantine(raw, reason):
    with connection() as db:
        db.execute('INSERT INTO quarantine(body_hash, reason) VALUES (%s, %s)',
                   (hashlib.sha256(raw).hexdigest(), reason))


def receive(data):
    command = data['command']
    raw = canonical(command).encode()
    try:
        VALIDATOR.validate(command)
        assert command['environment'] == ENV
        expected = uuid.UUID(bytes=hashlib.md5(
            f"NotifyStudyRegistered:v1:{ENV}:{command['eventId']}".encode()).digest(), version=3)
        assert command['commandId'] == str(expected)
        execution = str(data['executionId'])
        assert re.fullmatch(r'[0-9]{1,32}', execution)
        properties = data['properties']
        assert properties['messageId'] == command['commandId']
        assert properties['correlationId'] == command['correlationId']
        assert properties['contentType'] == 'application/json' and properties['deliveryMode'] == 2
        assert properties['headers']['environment'] == ENV
        assert properties['headers']['eventId'] == command['eventId']
        assert properties['headers']['schemaVersion'] == 1
    except Exception as error:
        quarantine(raw, 'INVALID_COMMAND')
        raise ValueError('INVALID_COMMAND') from error
    with connection() as db:
        db.execute('INSERT INTO receipt(environment, command_id, command, execution_id) VALUES (%s,%s,%s,%s) '
                   'ON CONFLICT DO NOTHING', (ENV, command['commandId'], Jsonb(command), execution))
        row = db.execute('SELECT * FROM receipt WHERE environment=%s AND command_id=%s FOR UPDATE',
                         (ENV, command['commandId'])).fetchone()
        conflict = row['command'] != command
        if not conflict:
            db.execute('INSERT INTO execution_attempt VALUES (%s,%s,%s) ON CONFLICT DO NOTHING',
                       (ENV, command['commandId'], execution))
    if conflict:
        quarantine(raw, 'COMMAND_ID_CONFLICT')
        raise ValueError('COMMAND_ID_CONFLICT')
    return {'commandId': command['commandId']}


def notify(command_id):
    with connection() as db:
        row = db.execute('SELECT * FROM receipt WHERE environment=%s AND command_id=%s FOR UPDATE',
                         (ENV, command_id)).fetchone()
        if not row:
            raise ValueError('UNKNOWN_RECEIPT')
        # Deterministic destination key also survives a response lost after commit.
        notification_id = str(uuid.uuid5(uuid.NAMESPACE_URL, f'uio:{ENV}:{command_id}'))
        db.execute('INSERT INTO notification VALUES (%s,%s,%s,%s,now()) ON CONFLICT DO NOTHING',
                   (ENV, command_id, notification_id, 'Synthetic internal study registration received'))
        outcome = {key: row['command'][key] for key in ('environment', 'commandId', 'eventId', 'correlationId')}
        outcome.update(schemaVersion=1, executionId=row['execution_id'], notificationId=notification_id,
                       status='NOTIFIED', completedAt=db.execute(
                           'SELECT created_at FROM notification WHERE environment=%s AND command_id=%s',
                           (ENV, command_id)).fetchone()['created_at'].isoformat())
        db.execute('INSERT INTO callback(environment,command_id,body) VALUES (%s,%s,%s) ON CONFLICT DO NOTHING',
                   (ENV, command_id, canonical(outcome)))
        db.execute("UPDATE receipt SET state='NOTIFIED' WHERE environment=%s AND command_id=%s", (ENV, command_id))
    return {'commandId': command_id, 'notificationId': notification_id, 'callback': 'QUEUED'}


def deliver_once():
    token = uuid.uuid4()
    with connection() as db:
        # Exhausted expired leases remain reviewable, including an uncertain final HTTP attempt.
        db.execute("UPDATE callback SET state='FAILED', lease_token=NULL, lease_until=NULL "
                   "WHERE state='IN_FLIGHT' AND lease_until < now() AND attempts >= 5")
        row = db.execute("SELECT * FROM callback WHERE attempts < 5 AND "
                         "((state='PENDING' AND next_attempt_at <= now()) OR "
                         "(state='IN_FLIGHT' AND lease_until < now())) "
                         "ORDER BY next_attempt_at FOR UPDATE SKIP LOCKED LIMIT 1").fetchone()
        if not row:
            return
        db.execute("UPDATE callback SET state='IN_FLIGHT', attempts=attempts+1, lease_token=%s, "
                   "lease_until=now()+interval '15 seconds' WHERE environment=%s AND command_id=%s",
                   (token, row['environment'], row['command_id']))
    timestamp, nonce, body = str(int(time.time())), str(uuid.uuid4()), row['body'].encode()
    prefix = f'v1\nPOST\n/api/v1/notification-outcomes\n{ENV}\n{timestamp}\n{nonce}\n'.encode()
    signature = hmac.new(SECRET.encode(), prefix + body, hashlib.sha256).hexdigest()
    request = urllib.request.Request(CALLBACK_URL, data=body, method='POST', headers={
        'Content-Type': 'application/json', 'X-UIO-Timestamp': timestamp,
        'X-UIO-Nonce': nonce, 'X-UIO-Signature': signature})
    try:
        with urllib.request.urlopen(request, timeout=7, context=CALLBACK_CONTEXT) as response:
            status = response.status
    except urllib.error.HTTPError as error:
        status = error.code
    except OSError:
        status = 0  # Uncertain: retry the SAME logical outcome with a fresh nonce.
    attempts = row['attempts'] + 1
    state = 'DELIVERED' if status == 200 else ('FAILED' if attempts >= 5 or status in (400, 401, 409) else 'PENDING')
    with connection() as db:
        db.execute("UPDATE callback SET state=%s, last_status=%s, next_attempt_at=now()+(%s * interval '1 second'), "
                   "lease_token=NULL, lease_until=NULL WHERE environment=%s AND command_id=%s AND lease_token=%s",
                   (state, status, min(2 ** attempts, 30), ENV, row['command_id'], token))


def worker():
    while True:
        try:
            deliver_once()
        except Exception:
            print('CALLBACK_WORKER_RETRY', flush=True)  # No bodies, secrets or provider error strings.
        time.sleep(1)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def respond(self, status, value, content_type='application/json'):
        body = value.encode() if isinstance(value, str) else canonical(value).encode()
        self.send_response(status)
        self.send_header('Content-Type', content_type)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def authorized(self):
        return hmac.compare_digest(self.headers.get('Authorization', '').encode(), ('Bearer ' + TOKEN).encode())

    def do_GET(self):
        if not self.authorized():
            self.respond(401, {'code': 'UNAUTHORIZED'})
            return
        with connection() as db:
            rows = db.execute('SELECT command_id, notification_id, message FROM notification ORDER BY created_at').fetchall()
        self.respond(200, '<!doctype html><title>Controlled notifications</title><h1>Controlled notifications</h1>' +
                     ''.join(f'<p>{html.escape(str(r))}</p>' for r in rows), 'text/html; charset=utf-8')

    def do_POST(self):
        if not self.authorized():
            self.respond(401, {'code': 'UNAUTHORIZED'})
            return
        try:
            size = int(self.headers.get('Content-Length', '0'))
            if not 0 < size <= 16384:
                raise ValueError('INVALID_BODY')
            data = json.loads(self.rfile.read(size))
            if self.path == '/receive':
                result = receive(data)
            elif self.path == '/notify':
                result = notify(str(uuid.UUID(data['commandId'])))
            else:
                self.respond(404, {'code': 'NOT_FOUND'})
                return
            self.respond(200, result)
        except (ValueError, KeyError, TypeError):
            self.respond(409, {'code': 'REJECTED'})
        except Exception:
            self.respond(503, {'code': 'RETRY'})


if __name__ == '__main__':
    with connection() as database:
        database.execute(Path(__file__).with_name('schema.sql').read_text())
    threading.Thread(target=worker, daemon=True).start()
    ThreadingHTTPServer(('0.0.0.0', 8090), Handler).serve_forever()
