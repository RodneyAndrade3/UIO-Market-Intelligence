"""Regression checks for the private QA acceptance runner."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import qa_acceptance
import qa_api_acceptance as host

KEY = "00000000-0000-4000-8000-000000000019"
ACCOUNT = "00000000-0000-4000-8000-000000000020"
STUDY = "00000000-0000-4000-8000-000000000021"
FIXTURE = {"account_id": ACCOUNT, "idempotency_key": KEY, "study_id": STUDY,
           "request": {"businessIdea": "Synthetic fixture", "objective": "Private replay",
                       "geographicReference": "synthetic:quito-pilot", "geographicVersion": 1, "proposedAudience": ""}}


class QaApiAcceptanceTests(unittest.TestCase):
    def test_replay_is_gated_by_the_approved_account(self):
        paths = []

        def response(method, path, session=None, **_):
            paths.append((method, path))
            return (401, {}, None) if session is None else (200, {"accountId": STUDY, "roles": ["STUDY_OWNER"]}, None)

        with self.assertRaisesRegex(ValueError, "authenticated_account_binding"):
            host.exercise(response, "synthetic", FIXTURE)
        self.assertEqual(paths, [("GET", host.ACCOUNT_PATH)] * 2)

    def test_study_calls_use_one_existing_key(self):
        calls = iter([(401, {}, None), (200, {"accountId": ACCOUNT, "roles": ["STUDY_OWNER"]}, None),
                      (200, {"id": STUDY, "synthetic": True}, "true"), (409, {}, None)])

        def response(method, path, session=None, key=None, payload=None):
            if method == "POST":
                self.assertEqual((path, key, session), (host.STUDY_PATH, KEY, "token"))
                self.assertEqual(payload["geographicReference"], "synthetic:quito-pilot")
            return next(calls)

        result = host.exercise(response, "token", FIXTURE)
        self.assertEqual((result["study_replay"], result["study_conflict"]), (200, 409))

    def test_valid_load_only_dispatches_account_reads(self):
        def response(method, path, session):
            self.assertEqual((method, path, session), ("GET", host.ACCOUNT_PATH, "token"))
            return 200, {"accountId": ACCOUNT}, None

        with patch.multiple(host, DURATION=1, RATE=4, MAX_REQUESTS=4):
            result = host.bounded_reads(response, "token", ACCOUNT)
        self.assertTrue(result["passed"])
        self.assertEqual((result["sent"], result["unexpected_errors"]), (4, 0))

    def test_rejects_unapproved_key_without_writing_it_to_evidence(self):
        fixture = {**FIXTURE, "subject": KEY, "email": "qa@example.invalid", "password": "synthetic",
                   "publishable_key": "sb_secret_do_not_emit"}
        with self.assertRaisesRegex(qa_acceptance.AcceptanceError, "supabase_publishable_key_required"):
            qa_acceptance.checked_fixture(json.dumps(fixture))
        with TemporaryDirectory() as temp:
            path = Path(temp)
            qa_acceptance.write_reports(path, {"steps": {"release": "passed", "fixture_integrity": "failed"},
                                               "status": "failed", "error": "supabase_publishable_key_required"})
            for report in path.iterdir():
                self.assertNotIn(fixture["publishable_key"], report.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
