"""Acceptance checks for n8n delivery and its signed callback on QA EC2."""
from copy import deepcopy
from datetime import datetime, timezone
import importlib.util
import sys
import unittest
from unittest.mock import patch
from uuid import NAMESPACE_URL, uuid5

from test_ec2 import ROOT, bundle, config, host
import test_studies_relay
from verify_n8n_delivery import adapter_sql, verify
from verify_studies_relay import QUEUE


spec = importlib.util.spec_from_file_location('accounts_callback', ROOT / 'runtime-ec2/accounts_callback.py')
launcher = importlib.util.module_from_spec(spec)
with patch.dict(sys.modules, partial_host_service=host):
    spec.loader.exec_module(launcher)


class CallbackReleaseChecks(unittest.TestCase):
    def test_callback_key_is_only_in_the_validated_ms01_configuration(self):
        original = bundle('accounts-access')
        secret = 'x' * 48
        original['callbackKey'] = secret
        app = launcher.bundle_validator(host.validate_bundle)(original, config('accounts-access'))
        self.assertEqual(app['UIO_NOTIFICATION_CALLBACK_SECRET'], secret)
        self.assertEqual(app['uio']['delivery'], {'enabled': False})
        self.assertEqual(set(original), set(host.FILES))

    def test_invalid_key_or_wrong_owner_is_rejected(self):
        with self.assertRaises(ValueError):
            launcher.bundle_validator(host.validate_bundle)(
                dict(bundle('accounts-access'), callbackKey='short'), config('accounts-access'))
        with self.assertRaises(ValueError):
            launcher.bundle_validator(host.validate_bundle)(dict(bundle(), callbackKey='x' * 48), config())


class N8nDeliveryEvidence(unittest.TestCase):
    def snapshots(self):
        _, relay_completed = test_studies_relay.RestoredEventEvidence().snapshots()
        before = relay_completed
        after = deepcopy(before)
        after['rabbit_queues'][QUEUE].update(ready=0, consumers=1)
        command = before['db']['commands'][0]['body']
        notification = str(uuid5(NAMESPACE_URL, f"uio:qa:{command['commandId']}"))
        body = {key: command[key] for key in ('commandId', 'eventId', 'correlationId', 'environment')}
        body.update(schemaVersion=1, status='NOTIFIED', executionId='1', notificationId=notification,
                    completedAt=datetime(2026, 12, 6, tzinfo=timezone.utc).isoformat())
        after['db'].update(outcomes=1, outcome_conflicts=0, outcome_bodies=[deepcopy(body)])
        after['invalid_signature_http_status'] = 401
        adapter = {'receipts': [{'command': command, 'state': 'NOTIFIED', 'execution_id': '1'}],
                   'executions': ['1'], 'notifications': [notification], 'quarantined': 0,
                   'callbacks': [{'body': body, 'state': 'DELIVERED', 'http_status': 200,
                                  'attempts': 1, 'leased': False}]}
        return before, after, adapter

    def test_proves_one_execution_and_same_result_in_ms02(self):
        before, after, adapter = self.snapshots()
        self.assertEqual(verify(before, after, adapter)['persisted_ms02_outcomes'], 1)
        query = adapter_sql(before['db']['commands'][0]['id'])
        self.assertTrue(query.startswith('BEGIN TRANSACTION READ ONLY;'))
        self.assertIn('FROM execution_attempt', query)

    def test_resists_duplicate_execution_callback_retry_and_false_positive(self):
        for change in (
            lambda a, b: b['executions'].append('2'),
            lambda a, b: b['callbacks'][0].update(attempts=2),
            lambda a, b: a['db'].update(outcomes=0),
            lambda a, b: a.update(invalid_signature_http_status=200),
            lambda a, b: a['db']['outcome_bodies'][0].update(notificationId='other'),
            lambda a, b: a['rabbit_queues'][QUEUE].update(ready=1),
        ):
            with self.subTest(change=change), self.assertRaises(ValueError):
                before, after, adapter = self.snapshots()
                change(after, adapter)
                verify(before, after, adapter)
