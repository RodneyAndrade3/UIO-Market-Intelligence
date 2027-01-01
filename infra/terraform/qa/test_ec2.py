"""Offline EC2 QA boundary, private configuration and real synthetic PKI checks."""
import copy
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import review_plan

ROOT = Path(__file__).parent
spec = importlib.util.spec_from_file_location('host_service', ROOT / 'runtime-ec2/host_service.py')
host = importlib.util.module_from_spec(spec)
spec.loader.exec_module(host)
expansion_spec = importlib.util.spec_from_file_location('accounts_expansion', ROOT / 'runtime-ec2/accounts_expansion.py')
expansion = importlib.util.module_from_spec(expansion_spec)
with patch.dict(sys.modules, partial_host_service=host):
    expansion_spec.loader.exec_module(expansion)


def config(owner='studies'):
    return dict(owner=owner, hostname=owner + '.uio-qa.internal', studies_hostname='studies.uio-qa.internal',
                db_host=owner + '.db.example.invalid', region='us-east-1', log_group='/uio/qa/' + owner,
                image='000000000000.dkr.ecr.us-east-1.amazonaws.com/uio/qa/' + owner + '@sha256:' + 'a' * 64,
                auth=dict(issuer='https://identity.example.invalid/auth/v1',
                          jwks_uri='https://identity.example.invalid/auth/v1/.well-known/jwks.json',
                          audience='authenticated', user_uri='https://identity.example.invalid/auth/v1/user'))


def bundle(owner='studies'):
    cfg = config(owner)
    grpc = {'port': 9091, 'certificate': host.TLS + 'tls.crt', 'private-key': host.TLS + 'tls.key',
            'trust-certificate': host.TLS + 'ca.crt'}
    uio = {'environment': 'qa', 'qa-stage': 'partial', 'delivery': {'enabled': False}}
    server = {'port': 8080}
    if owner == 'accounts-access':
        grpc['host'] = cfg['studies_hostname']
        uio['studies'] = grpc
        uio['auth'] = {k.replace('_', '-'): v for k, v in cfg['auth'].items()}
        uio['auth']['publishable-key'] = 'synthetic-public-fixture'
        server['ssl'] = {'enabled': True, 'certificate': host.TLS + 'tls.crt',
                         'certificate-private-key': host.TLS + 'tls.key'}
    else:
        uio['grpc'] = grpc
    db_name = 'accounts_db' if owner == 'accounts-access' else 'studies_db'
    application = {'spring': {'application': {'name': owner}, 'datasource': {
        'url': 'jdbc:postgresql://${UIO_DB_HOST}/' + db_name + '?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt',
        'username': 'synthetic_owner', 'password': 'synthetic-private-fixture'}},
        'server': server, 'uio': uio, 'MESSAGING_PROFILE': 'qa-partial'}
    return {'application': json.dumps(application), **{key: 'synthetic PEM fixture' for key in host.FILES if key != 'application'}}


class OwnerBundleChecks(unittest.TestCase):
    def test_gateway_only_adds_private_clients_to_the_shared_owner_launcher(self):
        cfg = config('accounts-access')
        cfg['expansion_gateway'] = dict(geography_hostname='geography-competition.uio-qa.internal',
                                        evidence_hostname='sources-evidence.uio-qa.internal', callback_enabled=True)
        folder = Path('/run/uio-qa/synthetic')
        with patch.object(host.os, 'uname', return_value=SimpleNamespace(nodename='fixture'), create=True):
            original = host.docker_command(cfg, folder)
            extended = expansion.connect_gateways(host.docker_command)(cfg, folder)
        self.assertEqual(extended[:len(original) - 1], original[:-1])
        self.assertEqual(extended[-1], original[-1])
        self.assertIn('UIO_GEOGRAPHY_ENABLED=true', extended)
        self.assertIn('UIO_GEOGRAPHY_HOST=geography-competition.uio-qa.internal', extended)
        self.assertIn('UIO_EVIDENCE_HOST=sources-evidence.uio-qa.internal', extended)
        self.assertIn('UIO_EVIDENCE_PORT=9091', extended)
        self.assertNotIn('UIO_GEOGRAPHY_ENABLED=true', original)
        for changed in (dict(cfg, owner='studies'), dict(cfg, expansion_gateway={
                **cfg['expansion_gateway'], 'geography_hostname': 'unapproved.example'})):
            with self.assertRaises(ValueError):
                expansion.gateway_environment(changed)

    def test_commercial_clients_require_the_reviewed_private_domain_and_gateway(self):
        spec = importlib.util.spec_from_file_location('commercial', ROOT / 'runtime-ec2/accounts_commercial.py')
        commercial = importlib.util.module_from_spec(spec)
        with patch.dict(sys.modules, accounts_expansion=expansion):
            spec.loader.exec_module(commercial)
        cfg = config('accounts-access')
        cfg['expansion_gateway'] = dict(geography_hostname='geography-competition.uio-qa.internal',
                                        evidence_hostname='sources-evidence.uio-qa.internal', callback_enabled=True)
        targets = dict(prices_hostname='products-prices.uio-qa.internal',
                       suppliers_hostname='suppliers-quotes.uio-qa.internal')
        launch = expansion.connect_gateways(commercial.commercial_command(lambda *_: ['docker', 'run', 'image']))
        for invalid in [None, {}, dict(targets, prices_hostname='products-prices.other.internal'),
                        dict(targets, suppliers_hostname='public.example'), dict(targets, extra='host')]:
            with self.assertRaises(ValueError):
                launch(dict(cfg, commercial_gateway=invalid), None)
        args = launch(dict(cfg, commercial_gateway=targets), None)
        self.assertFalse(any("SURVEYS" in arg for arg in args))
        for invalid in [None, {}, {"hostname": "surveys.other.internal"}, {"hostname": "public.example"}]:
            with self.assertRaises(ValueError):
                launch(dict(cfg, commercial_gateway=targets, survey_gateway=invalid), None)
        args = launch(dict(cfg, commercial_gateway=targets, survey_gateway={"hostname": "surveys.uio-qa.internal"}), None)
        self.assertIn("UIO_SURVEYS_ENABLED=true", args)
        self.assertIn("UIO_SURVEYS_HOST=surveys.uio-qa.internal", args)
        self.assertIn("UIO_SURVEYS_PORT=9091", args)
        self.assertFalse(any("ENROLLMENT" in arg for arg in args))
        enabled = dict(cfg, commercial_gateway=targets, verified_email_registration=True)
        with self.assertRaises(ValueError):
            launch(enabled, None)
        enabled["survey_gateway"] = {"hostname": "surveys.uio-qa.internal"}
        for invalid in ("true", 1, False, None):
            with self.assertRaises(ValueError):
                launch(dict(enabled, verified_email_registration=invalid), None)
        self.assertEqual([arg for arg in launch(enabled, None) if "ENROLLMENT" in arg],
                         ["UIO_AUTH_EMAIL_ENROLLMENT=true"])
        self.assertNotIn("UIO_AUDIT_ENABLED=true", args)
        cfg.update(commercial_gateway=targets, survey_gateway={"hostname": "surveys.uio-qa.internal"})
        peers = {"analysis": "ANALYSIS", "reports": "REPORTS", "audit-retention": "AUDIT"}
        routes = {name: name + ".uio-qa.internal" for name in peers}
        for bad in ({}, {**routes, "reports": "public.example"}, {**routes, "other": "db.uio-qa.internal"}):
            with self.assertRaises(ValueError):
                launch(dict(cfg, ten_gateway=bad), None)
        args = launch(dict(cfg, ten_gateway=routes), None)
        for owner, key in peers.items():
            self.assertIn(f"UIO_{key}_ENABLED=true", args)
            self.assertIn(f"UIO_{key}_HOST={routes[owner]}", args)
            self.assertIn(f"UIO_{key}_PORT=9091", args)
        self.assertEqual(args[-1], 'image')
        for key, service in [('PRICES', 'products-prices'), ('SUPPLIERS', 'suppliers-quotes'),
                             ('EVIDENCE', 'sources-evidence'), ('GEOGRAPHY', 'geography-competition')]:
            self.assertIn(f'UIO_{key}_HOST={service}.uio-qa.internal', args)
            self.assertIn(f'UIO_{key}_PORT=9091', args)

    def test_both_owner_contracts_accept_the_explicit_runtime_db_placeholder(self):
        for owner in ('accounts-access', 'studies'):
            host.validate_bundle(bundle(owner), config(owner))

    def test_delivery_environment_identity_and_configuration_overrides_are_rejected(self):
        def set_path(document, path, value):
            for key in path[:-1]:
                document = document[key]
            document[path[-1]] = value
        changes = [
            (['uio', 'environment'], 'local'), (['uio', 'qa-stage'], 'full'),
            (['uio', 'delivery', 'enabled'], True), (['MESSAGING_PROFILE'], 'mtls'),
            (['spring', 'config'], {'import': 'https://foreign.example.invalid/private.yaml'}),
            (['spring', 'datasource.url'], 'jdbc:postgresql://foreign/studies_db'),
            (['spring', 'datasource', 'hikari'], {'data-source-properties': {'sslmode': 'disable'}}),
            (['spring', 'application', 'name'], 'accounts-access'),
            (['KAFKA_BOOTSTRAP_SERVERS'], 'broker.example.invalid:9092'),
            (['UIO_NOTIFICATION_CALLBACK_SECRET'], 'synthetic-callback-fixture'),
            (['uio', 'grpc', 'trust-certificate'], '/tmp/foreign.crt'),
        ]
        for path, value in changes:
            b = bundle()
            application = json.loads(b['application'])
            set_path(application, path, value)
            b['application'] = json.dumps(application)
            with self.subTest(path=path), self.assertRaises(ValueError):
                host.validate_bundle(b, config())
        b = bundle('accounts-access')
        app = json.loads(b['application'])
        app['uio']['auth']['issuer'] = 'https://foreign.example.invalid/auth/v1'
        b['application'] = json.dumps(app)
        with self.assertRaises(ValueError):
            host.validate_bundle(b, config('accounts-access'))

    def test_wrong_owner_database_insecure_tls_and_admin_credentials_are_rejected(self):
        for field, value in [
            ('url', 'jdbc:postgresql://foreign.example.invalid/studies_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt'),
            ('url', 'jdbc:postgresql://${UIO_DB_HOST}/accounts_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt'),
            ('url', 'jdbc:postgresql://${UIO_DB_HOST}/studies_db?sslmode=require'),
            ('url', 'jdbc:postgresql://${UIO_DB_HOST}/studies_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt&sslfactory=foreign'),
            ('username', 'uio_admin'), ('username', 'postgres'), ('password', ''),
        ]:
            b = bundle()
            app = json.loads(b['application'])
            app['spring']['datasource'][field] = value
            b['application'] = json.dumps(app)
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                host.validate_bundle(b, config())

    def test_plaintext_facade_or_crossed_grpc_is_rejected(self):
        for section, field, value in [('ssl', 'enabled', False), ('grpc', 'host', 'foreign.internal')]:
            b = bundle('accounts-access')
            app = json.loads(b['application'])
            target = app['server']['ssl'] if section == 'ssl' else app['uio']['studies']
            target[field] = value
            b['application'] = json.dumps(app)
            with self.assertRaises(ValueError):
                host.validate_bundle(b, config('accounts-access'))

    def test_container_receives_only_nonsecret_references_and_private_health(self):
        with patch.object(host.os, 'uname', return_value=SimpleNamespace(nodename='synthetic-host'), create=True):
            args = host.docker_command(config(), Path('/run/uio-qa/synthetic'))
        self.assertIn('127.0.0.1:8080:8080', args)
        self.assertIn('9091:9091', args)
        self.assertNotIn('8080:8080', args)
        self.assertIn('10001:10001', args)
        self.assertIn('--read-only', args)
        self.assertIn('AWS_EC2_METADATA_DISABLED=true', args)
        self.assertIn('UIO_DELIVERY_ENABLED=false', args)
        self.assertIn('UIO_DB_HOST=studies.db.example.invalid', args)
        self.assertNotIn('synthetic-private-fixture', ' '.join(args))

    def test_unhealthy_container_stops_and_exits_for_systemd_recovery(self):
        with patch.object(host.subprocess, 'Popen') as start, patch.object(host, 'command', return_value=b'unhealthy') as run, patch.object(host.time, 'sleep'):
            process = start.return_value
            process.poll.return_value = None
            with self.assertRaises(ValueError):
                host.supervise(['docker', 'run', 'synthetic'])
            self.assertIn(unittest.mock.call(['docker', 'stop', '--time', '30', 'uio-qa']), run.call_args_list)
            process.terminate.assert_called_once()


class Ec2PlanChecks(unittest.TestCase):
    def document(self):
        return {'planned_values': {'root_module': {'resources': [
            {'mode': 'managed', 'type': 'aws_instance', 'values': {
                'associate_public_ip_address': False, 'tags': {'Service': owner}}}
            for owner in ('accounts-access', 'studies')]}}}

    def test_ec2_family_uses_own_keys_and_rejects_other_existing_family_layers(self):
        for layer in ('runtime', 'retained'):
            self.assertEqual(review_plan.state_key(layer, 'partial', 'ec2'), f'qa/ec2/{layer}/terraform.tfstate')
            for old_stage in ('full', 'partial'):
                for old_layer in ('runtime', 'retained'):
                    key = review_plan.state_key(old_layer, old_stage)
                    with patch.object(review_plan, 'read_aws', return_value={'Contents': [{'Key': key}]}):
                        with self.assertRaises(ValueError):
                            review_plan.verify_stage_slot('0'*12, 'synthetic', layer, 'partial', 'ec2')

    def test_existing_state_cannot_be_adopted_by_stage_or_topology(self):
        state = {'values': {'outputs': {'qa_stage': {'value': 'partial'}},
                            'root_module': {'resources': [{'mode': 'managed'}]}}}
        for topology in (None, 'eks'):
            state['values']['outputs']['qa_topology'] = {'value': topology}
            with self.assertRaises(ValueError):
                review_plan.verify_stage_state(state, 'partial', 'ec2')
        state['values']['outputs']['qa_topology'] = {'value': 'ec2'}
        review_plan.verify_stage_state(state, 'partial', 'ec2')

    def test_only_exactly_two_private_owner_hosts_are_accepted(self):
        good = self.document()
        review_plan.verify_plan(good, 'partial', topology='ec2')
        variants = []
        for value in (True, None):
            d = copy.deepcopy(good)
            d['planned_values']['root_module']['resources'][0]['values']['associate_public_ip_address'] = value
            variants.append(d)
        extra = copy.deepcopy(good)
        extra['planned_values']['root_module']['resources'].append(copy.deepcopy(extra['planned_values']['root_module']['resources'][0]))
        variants.append(extra)
        crossed = copy.deepcopy(good)
        crossed['planned_values']['root_module']['resources'][0]['values']['tags']['Service'] = 'studies'
        variants.append(crossed)
        for kind in ('aws_eks_cluster', 'aws_ecs_service', 'aws_autoscaling_group', 'aws_launch_template', 'aws_msk_cluster', 'aws_mq_broker'):
            d = copy.deepcopy(good)
            d['planned_values']['root_module']['resources'].append({'mode': 'managed', 'type': kind})
            variants.append(d)
        for d in variants:
            with self.assertRaises(ValueError):
                review_plan.verify_plan(d, 'partial', topology='ec2')
        review_plan.verify_plan({}, 'partial', topology='ec2', layer='retained')

    def test_partial_cli_selects_ec2_directory_and_family_key_without_apply(self):
        for layer in ('runtime', 'retained'):
            with tempfile.TemporaryDirectory() as tmp:
                variables = Path(tmp) / 'private.tfvars'
                variables.write_text('')
                env = {'UIO_QA_ACCOUNT_ID': '0'*12, 'UIO_QA_STATE_BUCKET': 'synthetic',
                       'UIO_QA_STATE_KEY_ARN': 'arn:aws:kms:us-east-1:'+'0'*12+':key/synthetic'}
                with patch.dict(os.environ, env, clear=True), patch.object(sys, 'argv', ['review_plan.py', layer, str(variables), '--stage', 'partial']), patch.object(review_plan, 'verify_target'), patch.object(review_plan, 'verify_stage_slot'), patch.object(review_plan, 'verify_plan'), patch.object(review_plan.subprocess, 'run', return_value=SimpleNamespace(stdout='{}')) as run:
                    review_plan.main()
                    commands = [call.args[0] for call in run.call_args_list]
                    directory = layer + '-ec2'
                    self.assertTrue(all(command[1] == '-chdir=' + str(ROOT / directory) for command in commands))
                    self.assertIn(f'-backend-config=key=qa/ec2/{layer}/terraform.tfstate', commands[0])
                    plan = next(command for command in commands if command[2] == 'plan')
                    if layer == 'retained': self.assertIn('-var=qa_topology=ec2', plan)
                    self.assertFalse(any('apply' in command or 'destroy' in command for command in commands))


class RealCertificateChecks(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.openssl = shutil.which('openssl') or ('C:/Program Files/Git/usr/bin/openssl.exe' if os.name == 'nt' else None)
        if not cls.openssl or not Path(cls.openssl).is_file():
            raise unittest.SkipTest('OpenSSL is required for the real synthetic EC2 PKI checks.')
        cls.temp = tempfile.TemporaryDirectory(prefix='uio-qa-ec2-pki-')
        cls.folder = Path(cls.temp.name)
        def openssl(*args): subprocess.run([cls.openssl, *args], cwd=cls.folder, check=True, capture_output=True)
        openssl('req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', 'ca.key', '-out', 'ca.crt',
                '-days', '2', '-subj', '/CN=synthetic-ec2-test-ca', '-addext', 'basicConstraints=critical,CA:TRUE')
        for name, san in [('accounts-access', 'DNS:accounts-access.uio-qa.internal,URI:spiffe://uio/ms-01'),
                          ('studies', 'DNS:studies.uio-qa.internal')]:
            openssl('req', '-newkey', 'rsa:2048', '-nodes', '-keyout', name+'.key', '-out', name+'.csr', '-subj', '/CN=synthetic-'+name)
            (cls.folder/(name+'.ext')).write_text('basicConstraints=critical,CA:FALSE\nsubjectAltName='+san+'\nextendedKeyUsage=serverAuth,clientAuth\n')
            openssl('x509', '-req', '-in', name+'.csr', '-CA', 'ca.crt', '-CAkey', 'ca.key', '-CAcreateserial',
                    '-out', name+'.crt', '-days', '2', '-extfile', name+'.ext')

    @classmethod
    def tearDownClass(cls): cls.temp.cleanup()

    def verify(self, owner, wrong_key=False, wrong_hostname=False, missing_spiffe=False):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            name = 'studies' if missing_spiffe else owner
            (folder/'tls.crt').write_bytes((self.folder/(name+'.crt')).read_bytes())
            key_name = ('accounts-access' if name == 'studies' else 'studies') if wrong_key else name
            (folder/'tls.key').write_bytes((self.folder/(key_name+'.key')).read_bytes())
            (folder/'ca.crt').write_bytes((self.folder/'ca.crt').read_bytes())
            cfg = config(owner)
            if missing_spiffe: cfg['hostname'] = 'studies.uio-qa.internal'
            if wrong_hostname: cfg['hostname'] = 'foreign.internal'
            original = host.command
            def execute(args, **kwargs):
                args[0] = self.openssl
                return original(args, **kwargs)
            with patch.object(host, 'command', side_effect=execute):
                host.verify_certificates(folder, cfg)

    def test_owned_dns_and_workload_identity_are_verified_with_real_certificates(self):
        for owner in ('accounts-access', 'studies'): self.verify(owner)
        for bad in ({'wrong_key': True}, {'wrong_hostname': True}, {'missing_spiffe': True}):
            with self.subTest(bad=bad), self.assertRaises((ValueError, subprocess.CalledProcessError)):
                self.verify('accounts-access', **bad)
