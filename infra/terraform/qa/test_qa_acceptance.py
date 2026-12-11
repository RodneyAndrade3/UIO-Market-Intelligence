import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from xml.etree import ElementTree

import qa_acceptance
import qa_api_acceptance


ACCOUNT = "123456784171"
SOURCE = "a" * 40
REQUEST = {
    "businessIdea": "Test coffee shop",
    "objective": "Verify synthetic replay",
    "geographicReference": "synthetic:quito-pilot",
    "geographicVersion": 1,
    "proposedAudience": "Test owners",
}
STUDY = {
    "account_id": "00000000-0000-4000-8000-000000000001",
    "study_id": "00000000-0000-4000-8000-000000000002",
    "idempotency_key": "00000000-0000-4000-8000-000000000003",
    "request": REQUEST,
}
ENV = {
    "UIO_QA_ACCOUNT_ID": ACCOUNT,
    "UIO_QA_RELEASE_BUCKET": "uio-qa-recovery-test",
    "UIO_QA_RELEASE_MANIFEST_KEY": "qa/ec2/releases/accepted-runtime.json",
    "UIO_QA_ACCEPTANCE_FIXTURE": "private-fixture-marker",
    "GITHUB_ACTIONS": "true",
    "GITHUB_SHA": SOURCE,
}


class QaAcceptanceBoundaryTest(unittest.TestCase):
    def test_actions_rejects_non_qa_and_writes_sanitized_failure(self):
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp)
            with patch.dict("os.environ", dict(ENV, GITHUB_REF="refs/heads/dev"), clear=True), \
                    patch("sys.argv", ["qa_acceptance.py", "--output", temp]), \
                    patch.object(qa_acceptance, "read_object") as aws_read, \
                    self.assertRaises(SystemExit):
                qa_acceptance.main()
            aws_read.assert_not_called()
            report = (output / "qa-acceptance.json").read_text(encoding="utf-8")
            self.assertEqual(json.loads(report)["error"], "qa_branch_required")
            self.assertNotIn(ENV["UIO_QA_ACCEPTANCE_FIXTURE"], report)
            suite = ElementTree.parse(output / "qa-acceptance-junit.xml").getroot()
            self.assertEqual((suite.get("failures"), suite.get("skipped")), ("1", "3"))

    def test_missing_existing_receipt_blocks_all_api_requests(self):
        manifest = {
            "environment": "qa", "expected_account_id": ACCOUNT,
            "enable_application_release": True,
            "app_digests": {"studies": "study-image", "accounts-access": "accounts-image"},
            "qa_auth": {"issuer": "qa-issuer"},
        }
        with patch.dict("os.environ", dict(ENV, GITHUB_REF="refs/heads/qa"), clear=True), \
                patch("sys.argv", ["qa_acceptance.py", "--output", "unused-directory"]), \
                patch.object(qa_acceptance, "read_object", return_value=manifest), \
                patch.object(qa_acceptance, "hosts", return_value={"studies": "study-host"}), \
                patch.object(qa_acceptance, "checked_fixture", return_value=STUDY), \
                patch.object(qa_acceptance, "sign_in", return_value="private-token-marker"), \
                patch.object(qa_acceptance, "host_test", return_value={"database": {"receipts": 0, "events": 0}}) as host, \
                patch.object(qa_acceptance, "write_reports") as reports, self.assertRaises(SystemExit):
            qa_acceptance.main()
        host.assert_called_once()
        self.assertEqual(host.call_args.args[1], "proof")
        report = reports.call_args.args[1]
        self.assertEqual(report["error"], "existing_synthetic_fixture_required")
        self.assertNotIn("private-token-marker", json.dumps(report))

    def test_authenticated_checks_reuse_the_single_existing_key(self):
        operations = []

        def request(method, path, token=None, key=None, payload=None):
            operations.append((method, path, token, key, payload))
            return {
                1: (401, {}, None),
                2: (200, {"accountId": STUDY["account_id"], "roles": ["STUDY_OWNER"]}, None),
                3: (200, {"id": STUDY["study_id"], "synthetic": True}, "true"),
                4: (409, {}, None),
            }[len(operations)]

        result = qa_api_acceptance.exercise(request, "synthetic-session", STUDY)
        self.assertEqual([item[0] for item in operations], ["GET", "GET", "POST", "POST"])
        self.assertEqual([item[3] for item in operations[2:]], [STUDY["idempotency_key"]] * 2)
        self.assertEqual((result["study_replay"], result["study_conflict"]), (200, 409))


if __name__ == "__main__":
    unittest.main()
