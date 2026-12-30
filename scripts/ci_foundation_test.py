"""Exercise the CI entry point without downloading a browser or starting containers."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

from foundation_acceptance import Foundation, STUDY


class ApiStudyTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.ctx = dict(folder=Path(folder.name), destination='http://127.0.0.1:8090',
                        auth={'Authorization': 'Bearer synthetic-destination'},
                        wait=lambda check, message: self.assertTrue(check(), message))
        self.runner = Foundation(100, api_only=True)
        self.runner.api = 'http://127.0.0.1:8080'
        self.runner.tokens = ['synthetic-owner']
        self.page = '<p>Synthetic internal study registration received</p>'
        self.runner.request = Mock(return_value=(200, self.page))
        self.study = {'id': 'study', 'ownerAccountId': self.runner.users[0]['account']}
        opener = patch('foundation_acceptance.urllib.request.urlopen')
        self.open = opener.start()
        self.addCleanup(opener.stop)
        self.response = self.open.return_value.__enter__.return_value
        self.response.status = 201
        self.response.headers = {'X-Correlation-Id': 'trace'}
        self.response.read.return_value = json.dumps(self.study).encode()

    def test_authenticated_creation_keeps_replay_key_and_correlation(self):
        result = self.runner.api_study(self.ctx)
        self.assertEqual(result, {'study': self.study, 'correlationId': 'trace'})
        req = self.open.call_args.args[0]
        self.assertEqual(req.full_url, self.runner.api + '/api/v1/studies')
        self.assertEqual(req.get_header('Authorization'), 'Bearer synthetic-owner')
        self.assertEqual(req.get_header('Idempotency-key'), 'browser-foundation')
        self.assertEqual(json.loads(req.data), STUDY)
        self.runner.request.assert_called_once_with(self.ctx['destination'], headers=self.ctx['auth'])
        self.assertEqual((self.ctx['folder'] / 'controlled-notifications.html').read_text(), self.page)
        self.assertFalse((self.ctx['folder'] / 'browser-study.json').exists())

    def test_rejects_replayed_first_creation(self):
        self.response.status = 200
        with self.assertRaises(AssertionError):
            self.runner.api_study(self.ctx)

    def test_rejects_duplicate_notifications(self):
        self.runner.request.return_value = (200, self.page * 2)
        with self.assertRaises(AssertionError):
            self.runner.api_study(self.ctx)
