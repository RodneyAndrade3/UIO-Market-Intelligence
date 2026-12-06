"""Test the opt-in launcher and evidence for the restored MS-02 event."""
import base64
from copy import deepcopy
import hashlib
import importlib.util
import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from uuid import UUID

from test_ec2 import ROOT, bundle, config, host
from verify_studies_relay import QUEUE, TOPIC, database_snapshot, evidence_sql, verify, verify_baseline


spec = importlib.util.spec_from_file_location('studies_messaging', ROOT / 'runtime-ec2/studies_messaging.py')
launcher = importlib.util.module_from_spec(spec)
with patch.dict(sys.modules, partial_host_service=host):
    spec.loader.exec_module(launcher)


class StudiesBrokerLaunch(unittest.TestCase):
    def fixture(self, owner='studies'):
        value = bundle(owner)
        value['broker'] = {
            'rabbit_password': 'synthetic-rabbit-password-' * 2,
            'stores': {name: {'base64': base64.b64encode(b'\x30synthetic-fixture').decode(),
                              'password': 'synthetic-store-password-' * 2} for name in launcher.STORES},
        }
        return value

    def test_uses_only_private_brokers_and_preserves_owner_db_tls(self):
        original = self.fixture()
        base, stores = launcher.prepare_bundle(original, config())
        app = json.loads(base['application'])
        self.assertEqual(app['spring'], json.loads(original['application'])['spring'])
        self.assertEqual(app['uio']['delivery'], {'enabled': True})
        self.assertEqual(app['uio']['qa-stage'], 'full')
        self.assertEqual(app['MESSAGING_PROFILE'], 'mtls')
        self.assertEqual(app['KAFKA_BOOTSTRAP_SERVERS'],
                         'kafka-0.messaging.qa.internal:9093,kafka-1.messaging.qa.internal:9093,'
                         'kafka-2.messaging.qa.internal:9093')
        self.assertEqual((app['RABBITMQ_HOST'], app['RABBITMQ_PORT']), ('rabbitmq-0.messaging.qa.internal', 5671))
        self.assertEqual(set(stores), set(launcher.STORES.values()))
        for setting, filename in launcher.STORES.items():
            self.assertEqual(app[setting], host.TLS + filename)
        with patch.object(host.os, 'uname', return_value=SimpleNamespace(nodename='synthetic-host'), create=True):
            cmd = launcher.docker_command(config(), Path('/run/uio-qa/fixture'))
        self.assertIn('UIO_DELIVERY_ENABLED=true', cmd)
        self.assertIn('MESSAGING_PROFILE=mtls', cmd)
        self.assertNotIn('synthetic-rabbit-password', ' '.join(cmd))
        self.assertNotIn('synthetic-store-password', ' '.join(cmd))

    def test_rejects_accounts_and_arbitrary_broker_configuration(self):
        with self.assertRaises(ValueError):
            launcher.prepare_bundle(self.fixture('accounts-access'), config('accounts-access'))
        for override in ({'RABBITMQ_HOST': 'foreign.invalid'}, {'stores': {}}, {'rabbit_password': 'short'}):
            value = self.fixture()
            value['broker'].update(override)
            with self.subTest(override=list(override)), self.assertRaises(ValueError):
                launcher.prepare_bundle(value, config())


class RestoredEventEvidence(unittest.TestCase):
    def snapshots(self):
        event_id = 'e0dec666-2688-44c3-ae25-49c31e3365fb'
        study_id = '0bb2b50c-1144-44bc-bd18-dec5b2c6daa2'
        event = {'eventId': event_id, 'aggregateId': study_id, 'correlationId': study_id,
                 'eventType': 'StudyCreated', 'schemaVersion': 1, 'environment': 'qa',
                 'payload': {'study': {'ownerAccountId': '34d34d83-0049-4847-87c4-d4c70fab068d'}}}
        before = {'db': {'fact': event, 'outbox': {'state': 'PENDING', 'leased': False, 'published': False},
                         'pending_outbox': 1, 'receipts': [], 'inbox': [], 'commands': [], 'outcomes': 0},
                  'kafka_end_offsets': {'0': 0, '1': 0, '2': 0},
                  'rabbit_queues': {name: {'ready': 0, 'unacknowledged': 0, 'consumers': 0}
                                    for name in (QUEUE, QUEUE + '.failed')}}
        after = deepcopy(before)
        command_id = str(UUID(bytes=hashlib.md5(f'NotifyStudyRegistered:v1:qa:{event_id}'.encode()).digest(), version=3))
        command = {'commandId': command_id, 'commandType': 'NotifyStudyRegistered', 'environment': 'qa',
                   'schemaVersion': 1, 'eventId': event_id, 'correlationId': study_id,
                   'recipient': 'n8n.study-registration.v1',
                   'payload': {'studyId': study_id, 'ownerAccountId': event['payload']['study']['ownerAccountId']}}
        after['db'].update(outbox={'state': 'DELIVERED', 'leased': False, 'published': True},
                           pending_outbox=0, receipts=[event],
                           inbox=[{'topic': TOPIC, 'partition': 1, 'offset': 0, 'key': study_id,
                                   'state': 'DELIVERED', 'body': json.dumps(event)}],
                           commands=[{'id': command_id, 'body': command, 'state': 'DELIVERED', 'dispatched': True}])
        after['kafka_end_offsets']['1'] = 1
        after['rabbit_queues'][QUEUE]['ready'] = 1
        for snapshot in (before, after):
            snapshot['db'] = database_snapshot(snapshot['db'])
        return before, after

    def test_accepts_one_original_event_and_one_queued_command(self):
        before, after = self.snapshots()
        verify_baseline(before)
        self.assertEqual(verify(before, after), {'original_event_preserved': True, 'kafka_records_added': 1,
                                                'logical_commands': 1, 'rabbit_commands_ready': 1,
                                                'automation_consumers': 0})
        self.assertIn('BEGIN TRANSACTION READ ONLY;', evidence_sql(before['db']['fact']['eventId']))

    def test_rejects_duplicate_physical_or_logical_deliveries(self):
        before, after = self.snapshots()
        for change in (
            lambda x: x['kafka_end_offsets'].update({'1': 2}),
            lambda x: x['rabbit_queues'][QUEUE].update(ready=2),
            lambda x: x['db']['commands'].extend(x['db']['commands']),
        ):
            candidate = deepcopy(after)
            change(candidate)
            with self.assertRaises(ValueError):
                verify(before, candidate)

    def test_rejects_missing_original_and_unexpected_automation(self):
        before, after = self.snapshots()
        after['rabbit_queues'][QUEUE]['consumers'] = 1
        with self.assertRaises(ValueError):
            verify(before, after)
        before['db']['outbox']['leased'] = True
        with self.assertRaises(ValueError):
            verify_baseline(before)
