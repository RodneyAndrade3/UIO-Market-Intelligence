import base64
import copy
import json
import os
from pathlib import Path
import secrets
import shutil
import stat
import subprocess
import tempfile
import time
import unittest
import uuid

import validate_messaging

ROOT = Path(__file__).resolve().parents[3]
MODULE = ROOT / 'infra/terraform/modules/application-placement'
N8N = ROOT / 'workflows/n8n/qa/messaging.cjs'


def bundle():
    config = dict(uio={'environment': 'qa', 'delivery': {'enabled': True}}, MESSAGING_PROFILE='mtls',
                  KAFKA_REPLICATION_FACTOR=3, KAFKA_MIN_INSYNC_REPLICAS=2,
                  KAFKA_BOOTSTRAP_SERVERS=','.join(f'kafka-{i}.kafka.uio-qa-messaging.svc.cluster.local:9093' for i in range(3)),
                  RABBITMQ_HOST='rabbitmq.uio-qa-messaging.svc.cluster.local', RABBITMQ_PORT=5671,
                  RABBITMQ_VHOST='uio-qa', RABBITMQ_USER='uio-qa-studies', RABBITMQ_PASSWORD='synthetic-only')
    result = {field: 'synthetic-only' for field in ('tlsCert', 'tlsKey', 'caCert', 'rdsCa')}
    for field, entry in validate_messaging.FILES.items():
        config[entry['property']] = '/run/uio-messaging/' + entry['file']
        config[entry['password']] = 'synthetic-only'
        # Serialization fixture only; PKCS#12 cryptography is checked by MS-02 at startup.
        result[field] = base64.b64encode(b'\x30synthetic-store').decode()
    result['application'] = json.dumps(config)
    return result


class StudiesMessagingChecks(unittest.TestCase):
    def test_exact_store_paths_and_secure_properties(self):
        self.assertEqual(validate_messaging.validate(bundle()), dict(owner='studies', stores=4, replication=3, minIsr=2))

    def test_private_document_must_match_rendered_endpoint_references(self):
        contract = {'studies_environment': {'UIO_DELIVERY_ENABLED': 'true', 'MESSAGING_PROFILE': 'mtls',
                                           'RABBITMQ_HOST': 'rabbitmq.uio-qa-messaging.svc.cluster.local'}}
        validate_messaging.validate(bundle(), contract)
        contract['studies_environment']['RABBITMQ_HOST'] = 'another.uio-qa-messaging.svc.cluster.local'
        with self.assertRaises(ValueError):
            validate_messaging.validate(bundle(), contract)

    def test_missing_material_and_foreign_owner_fields_fail(self):
        for field in bundle():
            bad = bundle()
            bad.pop(field)
            with self.subTest(field=field), self.assertRaises(ValueError):
                validate_messaging.validate(bad)
        bad = bundle()
        bad['n8nClientKey'] = 'must-not-be-in-studies'
        with self.assertRaises(ValueError):
            validate_messaging.validate(bad)

    def test_wrong_references_passwords_ports_and_quorum_fail(self):
        changes = {'MESSAGING_PROFILE': 'local-isolated', 'KAFKA_REPLICATION_FACTOR': 1,
                   'KAFKA_MIN_INSYNC_REPLICAS': 1, 'RABBITMQ_PORT': 5672, 'RABBITMQ_USER': 'uio-qa-n8n',
                   'RABBITMQ_HOST': 'public.example.com', 'RABBITMQ_PASSWORD': ''}
        for entry in validate_messaging.FILES.values():
            changes[entry['property']] = '/run/another-owner/stores.p12'
            changes[entry['password']] = ''
        for field, value in changes.items():
            bad = bundle()
            config = json.loads(bad['application'])
            config[field] = value
            bad['application'] = json.dumps(config)
            with self.subTest(field=field), self.assertRaises(ValueError):
                validate_messaging.validate(bad)

    def test_corrupt_or_empty_encoded_stores_fail_without_values(self):
        for value in ('', 'not-base64-secret', base64.b64encode(b'not-DER').decode()):
            bad = bundle()
            bad['kafkaKeystoreBase64'] = value
            with self.assertRaises(ValueError) as error:
                validate_messaging.validate(bad)
            self.assertNotIn(value, str(error.exception)) if value else None

    def test_init_decoder_handles_missing_corrupt_files_and_preserves_bytes(self):
        shell = shutil.which('sh') or 'C:/Program Files/Git/bin/sh.exe'
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            source, target = folder / 'source', folder / 'target'
            source.mkdir()
            target.mkdir()
            env = dict(os.environ, UIO_MESSAGING_SOURCE_DIR=source.as_posix(), UIO_MESSAGING_TARGET_DIR=target.as_posix())
            command = [shell, str(MODULE / 'prepare-messaging-stores.sh'), *[entry['file'] for entry in validate_messaging.FILES.values()]]
            for entry in validate_messaging.FILES.values():
                (source / entry['encoded']).write_text(base64.b64encode(b'\x30synthetic-bytes').decode())
            def run():
                return subprocess.run(command, env=env, capture_output=True)
            self.assertEqual(run().returncode, 0)
            for entry in validate_messaging.FILES.values():
                output = target / entry['file']
                self.assertEqual(output.read_bytes(), b'\x30synthetic-bytes')
                if os.name != 'nt':
                    self.assertEqual(stat.S_IMODE(output.stat().st_mode), 0o440)
            input_file = source / next(iter(validate_messaging.FILES.values()))['encoded']
            input_file.unlink()
            self.assertNotEqual(run().returncode, 0)
            input_file.write_text('not-base64-secret')
            rejected = run()
            self.assertNotEqual(rejected.returncode, 0)
            self.assertNotIn(b'not-base64-secret', rejected.stderr)

    def test_property_names_still_exist_in_dependency_client(self):
        client = (ROOT / 'services/studies/src/main/java/ec/uio/studies/adapters/out/MessagingSettings.java').read_text()
        for entry in validate_messaging.FILES.values():
            broker, suffix = entry['property'].split('_TLS_')
            self.assertIn('"' + broker + '"', client)
            self.assertIn('"_TLS_' + suffix + '"', client)


class N8nMessagingChecks(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temporary = tempfile.TemporaryDirectory()
        cls.folder = Path(cls.temporary.name)
        cls.password = secrets.token_urlsafe(32)
        executable = shutil.which('openssl') or 'C:/Program Files/Git/usr/bin/openssl.exe'
        env = dict(os.environ, UIO_TEST_KEY_PASSWORD=cls.password)
        def openssl(*args):
            subprocess.run([executable, *args], cwd=cls.folder, env=env, check=True, capture_output=True)
        openssl('req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', 'ca.key', '-out', 'ca.crt',
                '-days', '2', '-subj', '/CN=synthetic-qa-ca', '-addext', 'basicConstraints=critical,CA:TRUE')
        for name, cn in (('n8n', 'uio-qa-n8n'), ('studies', 'uio-qa-studies')):
            openssl('req', '-newkey', 'rsa:2048', '-passout', 'env:UIO_TEST_KEY_PASSWORD', '-keyout', name + '.key',
                    '-out', name + '.csr', '-subj', '/CN=' + cn)
            (cls.folder / 'client.ext').write_text('basicConstraints=critical,CA:FALSE\nextendedKeyUsage=clientAuth\n')
            openssl('x509', '-req', '-in', name + '.csr', '-CA', 'ca.crt', '-CAkey', 'ca.key', '-CAcreateserial',
                    '-out', name + '.crt', '-days', '2', '-extfile', 'client.ext')
        cls.env = dict(UIO_ENVIRONMENT='qa', UIO_N8N_MESSAGING_PROFILE='mtls-external',
                       UIO_N8N_RABBITMQ_HOST='rabbitmq.qa.internal', UIO_N8N_RABBITMQ_PORT='5671', UIO_N8N_RABBITMQ_VHOST='uio-qa',
                       UIO_N8N_RABBITMQ_CA=(cls.folder / 'ca.crt').read_text(),
                       UIO_N8N_RABBITMQ_CLIENT_CERT=(cls.folder / 'n8n.crt').read_text(),
                       UIO_N8N_RABBITMQ_CLIENT_KEY=(cls.folder / 'n8n.key').read_text(), UIO_N8N_RABBITMQ_KEY_PASSPHRASE=cls.password)

    @classmethod
    def tearDownClass(cls):
        cls.temporary.cleanup()

    def node(self, value):
        code = "const m=require(process.argv[1]);const env=JSON.parse(require('fs').readFileSync(0,'utf8'));try{const c=m.credential(env);console.log(JSON.stringify({ssl:c.data.ssl,external:c.data.passwordless,username:c.data.username}));}catch(e){console.error(e.message);process.exitCode=1;}"
        return subprocess.run(['node', '-e', code, str(N8N)], input=json.dumps(value), text=True, capture_output=True)

    def test_own_mtls_external_identity_and_server_validation(self):
        result = self.node(self.env)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout), dict(ssl=True, external=True, username=''))

    def test_missing_fields_plaintext_and_disabled_verification_fail(self):
        for field in self.env:
            bad = dict(self.env)
            bad.pop(field)
            with self.subTest(field=field):
                self.assertNotEqual(self.node(bad).returncode, 0)
        for field, value in [('NODE_TLS_REJECT_UNAUTHORIZED', '0'), ('UIO_N8N_RABBITMQ_PORT', '5672'),
                             ('UIO_N8N_RABBITMQ_HOST', 'public.example.com'), ('UIO_N8N_MESSAGING_PROFILE', 'plaintext')]:
            with self.subTest(field=field):
                self.assertNotEqual(self.node(dict(self.env, **{field: value})).returncode, 0)

    def test_wrong_key_password_material_and_other_owner_identity_fail_safely(self):
        for field, value in [('UIO_N8N_RABBITMQ_KEY_PASSPHRASE', 'wrong-password'), ('UIO_N8N_RABBITMQ_CA', 'invalid-secret-ca'),
                             ('UIO_N8N_RABBITMQ_CLIENT_KEY', (self.folder / 'studies.key').read_text()),
                             ('UIO_N8N_RABBITMQ_CLIENT_CERT', (self.folder / 'studies.crt').read_text())]:
            result = self.node(dict(self.env, **{field: value}))
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn(value, result.stderr)
            self.assertNotIn(self.password, result.stderr)

    def test_rendered_workflow_changes_only_credential_binding(self):
        original = json.loads((ROOT / 'workflows/n8n/study-registration.v1.json').read_text())
        code = "const m=require(process.argv[1]);const w=JSON.parse(require('fs').readFileSync(0,'utf8'));console.log(JSON.stringify(m.bindWorkflow(w)));"
        result = subprocess.run(['node', '-e', code, str(N8N)], input=json.dumps(original), text=True, capture_output=True, check=True)
        rendered = json.loads(result.stdout)
        self.assertEqual(rendered['nodes'][0].pop('credentials'), {'rabbitmq': {'id': 'uioQaRabbitMq', 'name': 'UIO QA RabbitMQ'}})
        self.assertEqual(rendered, original)
        bad = copy.deepcopy(original)
        bad['nodes'][0]['parameters']['options']['acknowledge'] = 'immediately'
        self.assertNotEqual(subprocess.run(['node', '-e', code, str(N8N)], input=json.dumps(bad), text=True, capture_output=True).returncode, 0)

    @unittest.skipUnless(os.environ.get('UIO_QA_N8N_IMAGE_TEST') == '1', 'Enable the isolated QA image smoke test explicitly')
    def test_packaged_image_imports_credential_and_restarts_without_activation(self):
        suffix = uuid.uuid4().hex[:12]
        image, volume = 'uio/n8n-qa:synthetic-' + suffix, 'uio-qa-n8n-' + suffix
        env = dict(os.environ, **self.env, N8N_ENCRYPTION_KEY=secrets.token_urlsafe(32), N8N_DIAGNOSTICS_ENABLED='false')
        def run(arguments, **kwargs):
            return subprocess.run(['docker', *arguments], env=env, text=True, capture_output=True, **kwargs)
        built = run(['build', '-f', 'workflows/n8n/qa/Dockerfile', '-t', image, '.'], cwd=ROOT)
        self.assertEqual(built.returncode, 0, built.stderr)
        try:
            created = run(['volume', 'create', volume])
            self.assertEqual(created.returncode, 0, created.stderr)
            arguments = ['run', '--rm', '--network', 'none', '-v', volume + ':/home/node/.n8n']
            for key in [*self.env, 'N8N_DIAGNOSTICS_ENABLED', 'N8N_ENCRYPTION_KEY']:
                arguments.extend(['-e', key])
            for _ in range(2):
                result = run([*arguments, image, '--version'])
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn('2.49.8', result.stdout)
                self.assertNotIn('PRIVATE KEY', result.stdout + result.stderr)
                self.assertNotIn(self.password, result.stdout + result.stderr)
            # Query only metadata in the isolated n8n DB, never export decrypted credentials.
            code = "const{DatabaseSync}=require('node:sqlite');const db=new DatabaseSync('/home/node/.n8n/database.sqlite',{readOnly:true});const count=db.prepare(\"SELECT count(*) n FROM credentials_entity WHERE id='uioQaRabbitMq'\").get().n;const active=db.prepare('SELECT count(*) n FROM workflow_entity WHERE active=1').get().n;console.log(JSON.stringify({count,active}));"
            metadata = run(['run', '--rm', '--network', 'none', '-v', volume + ':/home/node/.n8n', '--entrypoint', 'node', image, '-e', code])
            self.assertEqual(metadata.returncode, 0, metadata.stderr)
            self.assertEqual(json.loads(metadata.stdout), dict(count=1, active=0))
        finally:
            run(['volume', 'rm', volume])
            run(['image', 'rm', image])

    @unittest.skipUnless(os.environ.get('UIO_QA_N8N_IMAGE_TEST') == '1', 'Enable the isolated QA image smoke test explicitly')
    def test_native_n8n_amqps_verifies_server_and_uses_external_identity(self):
        suffix = uuid.uuid4().hex[:12]
        image, network, broker = 'uio/n8n-qa:tls-' + suffix, 'uio-qa-tls-' + suffix, 'uio-qa-rabbit-' + suffix
        server = self.folder / 'server'
        server.mkdir()
        executable = shutil.which('openssl') or 'C:/Program Files/Git/usr/bin/openssl.exe'
        def openssl(*args):
            subprocess.run([executable, *args], cwd=self.folder, check=True, capture_output=True)
        openssl('req', '-newkey', 'rsa:2048', '-nodes', '-keyout', 'server/server.key', '-out', 'server/server.csr', '-subj', '/CN=synthetic-rabbit')
        (server / 'server.ext').write_text('basicConstraints=critical,CA:FALSE\nextendedKeyUsage=serverAuth\nsubjectAltName=DNS:rabbitmq.qa.internal\n')
        openssl('x509', '-req', '-in', 'server/server.csr', '-CA', 'ca.crt', '-CAkey', 'ca.key', '-CAcreateserial',
                '-out', 'server/server.crt', '-days', '2', '-extfile', 'server/server.ext')
        openssl('req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', 'wrong-ca.key', '-out', 'wrong-ca.crt',
                '-days', '2', '-subj', '/CN=synthetic-wrong-ca', '-addext', 'basicConstraints=critical,CA:TRUE')
        shutil.copy2(self.folder / 'ca.crt', server / 'ca.crt')
        (server / 'rabbitmq.conf').write_text('listeners.tcp = none\nlisteners.ssl.default = 5671\n'
            'ssl_options.cacertfile = /pki/ca.crt\nssl_options.certfile = /pki/server.crt\nssl_options.keyfile = /pki/server.key\n'
            'ssl_options.verify = verify_peer\nssl_options.fail_if_no_peer_cert = true\n'
            'auth_mechanisms.1 = EXTERNAL\nssl_cert_login_from = common_name\n')
        for file in server.iterdir():
            file.chmod(0o644)
        env = dict(os.environ, **self.env, RABBITMQ_DEFAULT_PASS=secrets.token_urlsafe(32))
        def run(arguments, **kwargs):
            return subprocess.run(['docker', *arguments], env=env, text=True, capture_output=True, **kwargs)
        try:
            built = run(['build', '-f', 'workflows/n8n/qa/Dockerfile', '-t', image, '.'], cwd=ROOT)
            self.assertEqual(built.returncode, 0, built.stderr)
            created = run(['network', 'create', '--internal', network])
            self.assertEqual(created.returncode, 0, created.stderr)
            started = run(['run', '-d', '--name', broker, '--network', network,
                '--network-alias', 'rabbitmq.qa.internal', '--network-alias', 'wrong.qa.internal',
                '-v', str(server) + ':/pki:ro', '-v', str(server / 'rabbitmq.conf') + ':/etc/rabbitmq/rabbitmq.conf:ro',
                '-e', 'RABBITMQ_DEFAULT_USER=uio-qa-n8n', '-e', 'RABBITMQ_DEFAULT_PASS', '-e', 'RABBITMQ_DEFAULT_VHOST=uio-qa',
                '--entrypoint', 'sh', 'rabbitmq:4.2.1-management-alpine', '-ec',
                'rabbitmq-plugins enable --offline rabbitmq_auth_mechanism_ssl >/dev/null && exec docker-entrypoint.sh rabbitmq-server'])
            self.assertEqual(started.returncode, 0, started.stderr)
            deadline = time.monotonic() + 120
            while time.monotonic() < deadline:
                if run(['exec', '--user', 'rabbitmq', broker, 'rabbitmq-diagnostics', '-q', 'check_running']).returncode == 0:
                    break
                time.sleep(1)
            else:
                self.fail('Synthetic AMQPS broker did not become ready')
            code = "const m=require('/opt/uio/qa/messaging.cjs');const{rabbitmqConnect}=require('/usr/local/lib/node_modules/n8n/node_modules/n8n-nodes-base/dist/nodes/RabbitMQ/GenericFunctions.js');const timer=setTimeout(()=>process.exit(2),10000);rabbitmqConnect(m.credential(process.env).data).then(async c=>{await c.close();clearTimeout(timer);console.log('AMQPS verified');}).catch(e=>{clearTimeout(timer);console.error('AMQPS rejected',e.code||e.name);process.exitCode=1;});"
            arguments = ['run', '--rm', '--network', network, '--entrypoint', 'node']
            for key in self.env:
                arguments.extend(['-e', key])
            good = run([*arguments, image, '-e', code], timeout=30)
            self.assertEqual(good.returncode, 0, good.stderr)
            self.assertIn('AMQPS verified', good.stdout)
            for field, value in [('UIO_N8N_RABBITMQ_HOST', 'wrong.qa.internal'),
                                 ('UIO_N8N_RABBITMQ_CA', (self.folder / 'wrong-ca.crt').read_text())]:
                env[field] = value
                rejected = run([*arguments, image, '-e', code], timeout=30)
                self.assertEqual(rejected.returncode, 1, rejected.stderr)
                self.assertIn('AMQPS rejected', rejected.stderr)
                self.assertNotIn(self.password, rejected.stdout + rejected.stderr)
                env[field] = self.env[field]
        finally:
            run(['rm', '-f', '-v', broker])
            run(['network', 'rm', network])
            run(['image', 'rm', image])


if __name__ == '__main__':
    unittest.main()
