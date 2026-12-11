"""Offline contracts and opt-in real three-member local broker tests."""
from contextlib import redirect_stdout
import base64
import io
import json
import os
import stat
import sys
import subprocess
import tempfile
import unittest
from types import SimpleNamespace
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent / 'brokers'))
import render
import cold_shutdown
import ec2_host
import probe_runtime


def references():
    return dict(account='000000000000', network_cidr='10.42.0.0/16', cluster_id='abcdefghijklmnopqrstuv', automation_host='rabbitmq.qa.internal',
        automation_cidrs=['10.42.192.0/20','10.42.208.0/20','10.42.224.0/20'],
        subnets=['subnet-aaa','subnet-bbb','subnet-ccc'], nlb_security_group='sg-aaa',
        members={f'{b}-{i}': dict(zone='us-east-1'+'abc'[i],
            secret_arn=f'arn:aws:secretsmanager:us-east-1:000000000000:secret:uio/qa/{b}-{i}-fixture',
            role_arn=f'arn:aws:iam::000000000000:role/qa-{b}-{i}') for b in render.IMAGES for i in range(3)})


class EC2BrokerMount(unittest.TestCase):
    def setUp(self):
        self.manifest = dict(member='kafka-0', volume_id='vol-0123456789abcdef0', filesystem='ext4',
                             filesystem_uuid='01234567-89ab-cdef-0123-456789abcdef', private_ip='10.42.128.8',
                             cluster_id='abcdefghijklmnopqrstuv')
        self.marker = {key: self.manifest[key]
                       for key in ('member', 'volume_id', 'filesystem_uuid', 'cluster_id')}
        self.disk = dict(name='/dev/nvme3n1', type='disk', serial='vol0123456789abcdef0',
                         fstype='ext4', uuid=self.manifest['filesystem_uuid'], mountpoints=[None])
        self.calls = []
        temp = self.enterContext(tempfile.TemporaryDirectory())
        self.parent = Path(temp) / 'mounts'
        self.mount = self.parent / 'kafka-0'
        self.record = dict(source=self.disk['name'], fstype='ext4', target=str(self.mount),
                           options='rw,nodev,nosuid,noexec,relatime')
        self.records = []
        self.enterContext(patch.object(ec2_host, 'DATA_ROOT', self.parent))
        # Windows fixtures cannot assign Linux owners. Keep all checks for
        # filesystem type and explicitly assert the ownership contract below.
        self.ownership = self.enterContext(patch.object(ec2_host, 'checked_path', side_effect=self.check_path))

    @staticmethod
    def check_path(path, kind, *args, **kwargs):
        if not kind(path.lstat().st_mode):
            raise ValueError('Unexpected test path type')

    def run_host(self, *args):
        self.calls.append(args)
        match args[0]:
            case 'lsblk':
                return json.dumps(dict(blockdevices=[self.disk, dict(self.disk, name='/dev/nvme0n1',
                                                                   serial='vol0ffffffffffffffff')]))
            case 'findmnt':
                return json.dumps(dict(filesystems=self.records))
            case 'mount':
                self.disk['mountpoints'] = [str(self.mount)]
                self.records.append(self.record)
                (self.mount / '.uio-broker.json').write_text(json.dumps(self.marker))
                (self.mount / 'data').mkdir()
                return ''
        self.fail(f'Unexpected command: {args}')

    def test_renumbered_nvme_mounts_then_revalidates_and_reuses_it(self):
        data = ec2_host.mount_data(self.manifest, self.run_host)
        self.assertEqual(data, self.mount / 'data')
        self.ownership.assert_any_call(data, stat.S_ISDIR, 1000, 1000)
        self.ownership.assert_any_call(self.mount / '.uio-broker.json', stat.S_ISREG)
        self.assertEqual(ec2_host.mount_data(self.manifest, self.run_host), data)
        mounts = [args for args in self.calls if args[0] == 'mount']
        self.assertEqual(mounts, [('mount', '-t', 'ext4', '-o', 'rw,nodev,nosuid,noexec',
                                  '--', '/dev/nvme3n1', str(self.mount))])

    def test_invalid_serial_uuid_or_filesystem_never_mounts(self):
        original = self.disk.copy()
        for change in (dict(serial='another-volume'), dict(uuid='wrong'), dict(fstype=None), dict(type='part')):
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.disk = original | change
                ec2_host.mount_data(self.manifest, self.run_host)
        self.assertTrue(self.calls)
        self.assertEqual({args[0] for args in self.calls}, {'lsblk'})

    def test_refuses_a_volume_mounted_elsewhere_or_a_foreign_mount_at_the_target(self):
        self.disk['mountpoints'] = ['/somewhere/else']
        with self.assertRaisesRegex(ValueError, 'already in use'):
            ec2_host.mount_data(self.manifest, self.run_host)
        self.disk['mountpoints'] = [None]
        self.records.append(self.record | {'source': '/dev/nvme5n1'})
        with self.assertRaisesRegex(ValueError, 'already in use'):
            ec2_host.mount_data(self.manifest, self.run_host)
        self.assertNotIn('mount', [args[0] for args in self.calls])

    def test_rejects_bad_mount_options_crossed_identity_and_nested_data_mount(self):
        self.record['options'] = 'rw,nodev,nosuid'
        with self.assertRaisesRegex(ValueError, 'safety options'):
            ec2_host.mount_data(self.manifest, self.run_host)
        self.record['options'] += ',noexec'
        marker = self.mount / '.uio-broker.json'
        marker.write_text(json.dumps(self.marker | {'member': 'kafka-1'}))
        with self.assertRaisesRegex(ValueError, 'identity'):
            ec2_host.mount_data(self.manifest, self.run_host)
        marker.write_text(json.dumps(self.marker))
        self.records.append(self.record | {'target': str(self.mount / 'data')})
        with self.assertRaisesRegex(ValueError, 'directly'):
            ec2_host.mount_data(self.manifest, self.run_host)

    def test_launcher_never_calls_docker_when_the_mount_is_refused(self):
        with (patch.object(ec2_host, 'verify_network'),
              patch.object(ec2_host, 'staged_private'),
              patch.object(ec2_host, 'mount_data', side_effect=ValueError('Disk mismatch'))):
            with self.assertRaisesRegex(ValueError, 'Disk mismatch'):
                ec2_host.start(self.manifest, self.run_host)
        self.assertEqual(self.calls, [])

    def test_runtime_publishes_only_private_broker_ports_and_requires_guard(self):
        for broker, ports in (('kafka', (9093, 9094, 9095)), ('rabbitmq', (5671, 4369, 25672))):
            manifest = self.manifest | {'member': f'{broker}-0'}
            if broker == 'rabbitmq':
                manifest['cluster_id'] = None
            args = ec2_host.docker_args(manifest, '/cfg', '/tmpfs/private', '/mounted/data')
            self.assertEqual([args[i+1] for i, flag in enumerate(args) if flag == '--publish'],
                             [f'10.42.128.8:{port}:{port}' for port in ports])
            self.assertIn('--pull=never', args)
            self.assertIn('--restart=no', args)
            self.assertIn('--read-only', args)
            self.assertIn(render.IMAGES[broker], args)
            self.assertIn(f'type=bind,src=/mounted/data,dst={ec2_host.LAYOUT[broker][2]},bind-recursive=disabled',
                          args)
            self.assertIn(f'{broker}-0.messaging.qa.internal', args)
        def unsafe_network(*args):
            if args[0] == 'ip':
                return json.dumps([{'addr_info': [{'local': '10.42.128.8'}]}])
            if args[-1] == 'FORWARD':
                return '-P FORWARD DROP\n-A FORWARD -j DOCKER-USER\n-A FORWARD -j DOCKER-FORWARD'
            return '-N DOCKER-USER\n-A DOCKER-USER -j RETURN\n-A DOCKER-USER -d 169.254.169.254/32 -j DROP'
        with self.assertRaisesRegex(ValueError, 'metadata'):
            ec2_host.verify_network('10.42.128.8', unsafe_network)
        def protected_network(*args):
            if args[-1] == 'DOCKER-USER':
                return '-A DOCKER-USER -d 169.254.169.254/32 -j REJECT --reject-with icmp-port-unreachable'
            return unsafe_network(*args)
        ec2_host.verify_network('10.42.128.8', protected_network)


class BrokerContracts(unittest.TestCase):
    def test_cold_backup_rejects_kill_oom_running_and_runtime_errors(self):
        for change in ({'ExitCode':137}, {'ExitCode':1}, {'OOMKilled':True},
                       {'Running':True}, {'Error':'runtime failure'}, {'Status':'dead'}):
            state = dict(ExitCode=0, Running=False, OOMKilled=False, Error='', Status='exited') | change
            def docker(*args):
                return SimpleNamespace(stdout=json.dumps([{'State':state}]))
            with self.subTest(change=change), self.assertRaisesRegex(AssertionError, 'Cold backup refused: kafka-0'):
                cold_shutdown.stopped_inspections(docker, {'kafka-0':'synthetic-kafka-0'})

    def test_shutdown_budget_exceeds_kafka_internal_deadline_and_checks_all_members(self):
        calls = []
        names = {f'{b}-{i}':f'synthetic-{b}-{i}' for b in render.IMAGES for i in range(3)}
        def docker(*args, **kwargs):
            calls.append((args, kwargs))
            return SimpleNamespace(stdout=json.dumps([{'State':dict(
                ExitCode=143 if 'kafka' in args[-1] else 0, Running=False, OOMKilled=False, Error='', Status='exited')}]))
        self.assertEqual(set(cold_shutdown.stop_for_cold_copy(docker, names)), set(names))
        stops = [c for c in calls if c[0][0]=='stop']
        self.assertEqual(len(stops), 6)
        for args, kwargs in stops:
            seconds = int(args[2])
            if 'kafka' in args[-1]: self.assertGreater(seconds, 300)
            self.assertGreater(kwargs['timeout'], seconds)
        self.assertEqual([c[0][-1] for c in calls if c[0][0]=='inspect'], list(names.values()))

    def test_render_preserves_six_claims_and_platform_placement(self):
        items = render.render(references())['items']
        sets = [x for x in items if x['kind'] == 'StatefulSet']
        self.assertEqual(len(sets), 6)
        for item in sets:
            pod = item['spec']['template']['spec']
            self.assertEqual(item['spec']['replicas'], 1)
            self.assertEqual(pod['nodeSelector']['uio.example/service'], 'platform')
            self.assertEqual(pod['serviceAccountName'], item['metadata']['name'])
            self.assertFalse(pod['automountServiceAccountToken'])
            self.assertTrue(pod['containers'][0]['securityContext']['readOnlyRootFilesystem'])
            self.assertIn('@sha256:', pod['containers'][0]['image'])
        claims = [x for x in items if x['kind'] == 'PersistentVolumeClaim']
        self.assertEqual({x['metadata']['name'] for x in claims}, set(references()['members']))
        self.assertTrue(all(x['spec']['resources']['requests']['storage'] == '20Gi' for x in claims))
        self.assertEqual(next(x for x in items if x['kind'] == 'StorageClass')['reclaimPolicy'], 'Retain')

    def test_rejects_incomplete_crossed_or_shared_owner_references(self):
        variants = []
        for field, value in [('cluster_id','bad'), ('automation_host','public.example.com'),
                ('automation_cidrs',['0.0.0.0/0']*3), ('automation_cidrs',['10.42.48.0/20','10.42.64.0/20','10.42.80.0/20']),
                ('subnets',['subnet-aaa']*3), ('password','secret')]:
            c = references()
            c[field] = value
            variants.append(c)
        for field, value in [('secret_arn', references()['members']['rabbitmq-0']['secret_arn']),
                ('role_arn', references()['members']['kafka-1']['role_arn']), ('zone','us-east-1b')]:
            c = references()
            c['members']['kafka-0'][field] = value
            variants.append(c)
        for c in variants:
            with self.subTest(c=c), self.assertRaises(ValueError):
                render.render(c)

    def test_tls_and_authorization_are_required_for_all_listeners(self):
        for i in range(3):
            kafka = render.kafka_config(i)
            self.assertIn('CLIENT:SSL,BROKER:SSL,CONTROLLER:SSL', kafka)
            self.assertIn('ssl.endpoint.identification.algorithm=https', kafka)
            self.assertIn('ssl.client.auth=required', kafka)
            self.assertIn('allow.everyone.if.no.acl.found=false', kafka)
            self.assertIn('min.insync.replicas=2', kafka)
            self.assertIn('default.replication.factor=3', kafka)
            self.assertNotIn('User:uio-qa-studies;', kafka)
        self.assertIn('listeners.tcp = none', render.rabbit_config())
        self.assertIn('ssl_options.fail_if_no_peer_cert = true', render.rabbit_config())
        self.assertIn('verify_peer', render.peer_config())
        self.assertIn('fail_if_no_peer_cert,true', render.peer_config())

    def test_secret_mounts_are_owner_scoped_read_only_without_sync(self):
        items = render.render(references())['items']
        self.assertNotIn('Secret', {x['kind'] for x in items})
        for provider in [x for x in items if x['kind'] == 'SecretProviderClass']:
            self.assertNotIn('secretObjects', provider['spec'])
            source = json.loads(provider['spec']['parameters']['objects'])[0]
            self.assertIn('/'+provider['metadata']['name']+'-', source['objectName'])
            self.assertTrue(all(x['filePermission'] == '0440' for x in source['jmesPath']))
        for item in [x for x in items if x['kind'] == 'StatefulSet']:
            pod = item['spec']['template']['spec']
            self.assertTrue(next(v for v in pod['volumes'] if v['name'] == 'private')['csi']['readOnly'])
            self.assertTrue(next(v for v in pod['containers'][0]['volumeMounts'] if v['name'] == 'private')['readOnly'])

    def test_ecs_endpoint_is_private_tcp_passthrough_with_bounded_ingress(self):
        items = render.render(references())['items']
        service = next(x for x in items if x['kind'] == 'Service' and x['metadata']['name'] == 'rabbitmq-ecs')
        a = service['metadata']['annotations']
        self.assertEqual(a['service.beta.kubernetes.io/aws-load-balancer-scheme'], 'internal')
        self.assertEqual(a['service.beta.kubernetes.io/aws-load-balancer-nlb-target-type'], 'ip')
        self.assertNotIn('service.beta.kubernetes.io/aws-load-balancer-ssl-cert', a)
        self.assertIn('preserve_client_ip.enabled=true', a.values())
        self.assertEqual(service['spec']['ports'], [dict(name='amqps', port=5671, targetPort=5671, protocol='TCP')])

    def test_queue_contract_matches_existing_publisher_and_n8n(self):
        d = render.definitions()
        self.assertEqual([q['arguments']['x-queue-type'] for q in d['queues']], ['quorum','quorum'])
        self.assertEqual(d['queues'][0]['arguments']['x-delivery-limit'], 5)
        self.assertEqual(d['queues'][0]['arguments']['x-dead-letter-strategy'], 'at-least-once')
        n8n = d['permissions'][1]
        self.assertEqual(n8n['configure'], '^$')
        self.assertEqual(n8n['write'], '^$')
        self.assertNotIn('users', d)


class BrokerProbeRuntimeContracts(unittest.TestCase):
    def test_cached_images_need_no_registry_download(self):
        calls = []
        def runner(command, **kwargs):
            calls.append(command)
            self.assertEqual(kwargs['timeout'], 15)
            return SimpleNamespace(returncode=0)
        probe_runtime.prepare_images(runner)
        self.assertEqual(len(calls), 3)
        self.assertTrue(all(command[1:3] == ['image', 'inspect'] for command in calls))

    def test_cold_downloads_have_a_separate_budget_and_fixed_digests(self):
        calls = []
        def runner(command, **kwargs):
            calls.append(command)
            self.assertIn('@sha256:', command[-1])
            if command[1] == 'pull':
                self.assertEqual(kwargs['timeout'], 180)
                self.assertGreater(kwargs['timeout'], probe_runtime.PROBE_SECONDS)
                return SimpleNamespace(returncode=0)
            return SimpleNamespace(returncode=1)
        with redirect_stdout(io.StringIO()):
            probe_runtime.prepare_images(runner)
        self.assertEqual(len([command for command in calls if command[1] == 'pull']), 3)

    def test_download_timeout_is_not_reported_as_a_connection_failure(self):
        def runner(command, **kwargs):
            if command[1] == 'pull':
                raise subprocess.TimeoutExpired(command, kwargs['timeout'])
            return SimpleNamespace(returncode=1)
        with redirect_stdout(io.StringIO()), self.assertRaisesRegex(AssertionError, 'image preparation timed out'):
            probe_runtime.prepare_images(runner)

    def test_probe_timeout_cleans_only_its_named_client_without_printing_credentials(self):
        calls = []
        def runner(command, **kwargs):
            calls.append(command)
            if command[1] == 'run':
                self.assertIn('--pull=never', command)
                self.assertEqual(kwargs['timeout'], 40)
                raise subprocess.TimeoutExpired(command, 40, stderr='synthetic-private-value')
            return SimpleNamespace(returncode=0)
        name = 'uio-rabbit-probe-synthetic-timeout'
        with self.assertRaisesRegex(AssertionError, 'execution timed out after image preparation') as error:
            probe_runtime.run_probe(['fixture-image'], {'PROBE_PASS':'synthetic-private-value'}, name, True, runner)
        self.assertNotIn('synthetic-private-value', str(error.exception))
        self.assertEqual(calls[-1], ['docker','rm','-f','-v',name])

    def test_probe_success_and_expected_security_rejection_are_distinct(self):
        for code, stdout, stderr, expected in [(0,'PROBE_OK\n','',True),(1,'','PROBE_REJECTED\n',False)]:
            calls = []
            def runner(command, **kwargs):
                calls.append(command)
                return SimpleNamespace(returncode=code,stdout=stdout,stderr=stderr)
            with self.subTest(expected=expected):
                probe_runtime.run_probe(['fixture-image'], {}, 'uio-rabbit-probe-synthetic-result', expected, runner)
                self.assertEqual(calls[-1][1], 'rm')

    def test_runtime_errors_or_timeouts_cannot_pass_as_security_rejections(self):
        for code, stdout, stderr, expected in [(125,'','Docker unavailable',False),
                (2,'','PROBE_TIMEOUT\n',False),(1,'','module load error',False),(0,'','',True)]:
            calls = []
            def runner(command, **kwargs):
                calls.append(command)
                return SimpleNamespace(returncode=code,stdout=stdout,stderr=stderr)
            with self.subTest(code=code, expected=expected), self.assertRaises(AssertionError):
                probe_runtime.run_probe(['fixture-image'], {}, 'uio-rabbit-probe-synthetic-error', expected, runner)
            self.assertEqual(calls[-1][1], 'rm')

    def test_cleanup_refuses_unowned_container_names(self):
        def forbidden(*args, **kwargs):
            self.fail('Unowned container must not be run or deleted')
        with self.assertRaises(ValueError):
            probe_runtime.run_probe([], {}, 'existing-user-container', True, forbidden)


@unittest.skipUnless(os.environ.get('UIO_QA_BROKER_TEST') == '1', 'Enable real local three-member broker tests explicitly')
class BrokerCluster(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # A cold image pull must not consume the store/probe execution timeout.
        probe_runtime.prepare_images()

    def test_memory_store_reload_and_invalid_material(self):
        with tempfile.TemporaryDirectory(prefix='uio-broker-decode-') as tmp:
            folder = Path(tmp)
            # Linux mkdtemp uses 0700; the synthetic inputs must be readable by
            # the non-root container UID, just like the real drill's fixture.
            folder.chmod(0o755)
            for name in ('keystore','truststore'):
                (folder/(name+'.p12.b64')).write_bytes(base64.b64encode(b'synthetic-store-bytes'))
                (folder/(name+'.p12.b64')).chmod(0o644)
            command = ['docker','run','--rm','--pull=never','--network','none','--user','1000:1000','--read-only',
                '--tmpfs','/run/uio-broker:rw,size=8388608,uid=1000','-v',str(folder)+':/run/uio-private:ro',
                '-v',str(render.HERE)+':/etc/uio:ro','--entrypoint','bash',render.IMAGES['kafka'],'-ec',
                'bash /etc/uio/kafka-prepare.sh; bash /etc/uio/kafka-prepare.sh; test "$(stat -c %a /run/uio-broker/keystore.p12)" = 440; cmp /run/uio-broker/keystore.p12 /run/uio-broker/truststore.p12']
            good = subprocess.run(command, capture_output=True, text=True, timeout=30)
            self.assertEqual(good.returncode, 0, good.stderr)
            (folder/'truststore.p12.b64').write_text('invalid synthetic base64')
            self.assertNotEqual(subprocess.run(command, capture_output=True, timeout=30).returncode, 0)
            (folder/'truststore.p12.b64').unlink()
            self.assertNotEqual(subprocess.run(command, capture_output=True, timeout=30).returncode, 0)

    def test_real_tls_quorum_loss_persistence_and_recovery(self):
        import local_cluster
        local_cluster.verify()


if __name__ == '__main__':
    unittest.main()
