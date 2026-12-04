"""Offline contracts and opt-in real three-member local broker tests."""
import base64
import json
import os
import sys
import subprocess
import tempfile
import unittest
from types import SimpleNamespace
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / 'brokers'))
import render
import cold_shutdown


def references():
    return dict(account='000000000000', network_cidr='10.42.0.0/16', cluster_id='abcdefghijklmnopqrstuv', automation_host='rabbitmq.qa.internal',
        automation_cidrs=['10.42.192.0/20','10.42.208.0/20','10.42.224.0/20'],
        subnets=['subnet-aaa','subnet-bbb','subnet-ccc'], nlb_security_group='sg-aaa',
        members={f'{b}-{i}': dict(zone='us-east-1'+'abc'[i],
            secret_arn=f'arn:aws:secretsmanager:us-east-1:000000000000:secret:uio/qa/{b}-{i}-fixture',
            role_arn=f'arn:aws:iam::000000000000:role/qa-{b}-{i}') for b in render.IMAGES for i in range(3)})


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


@unittest.skipUnless(os.environ.get('UIO_QA_BROKER_TEST') == '1', 'Enable real local three-member broker tests explicitly')
class BrokerCluster(unittest.TestCase):
    def test_memory_store_reload_and_invalid_material(self):
        with tempfile.TemporaryDirectory(prefix='uio-broker-decode-') as tmp:
            folder = Path(tmp)
            # Linux mkdtemp uses 0700; the synthetic inputs must be readable by
            # the non-root container UID, just like the real drill's fixture.
            folder.chmod(0o755)
            for name in ('keystore','truststore'):
                (folder/(name+'.p12.b64')).write_bytes(base64.b64encode(b'synthetic-store-bytes'))
                (folder/(name+'.p12.b64')).chmod(0o644)
            command = ['docker','run','--rm','--network','none','--user','1000:1000','--read-only',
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
