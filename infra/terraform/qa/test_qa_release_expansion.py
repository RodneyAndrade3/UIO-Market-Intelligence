"""Cloud-free regressions for the explicitly approved four-service release."""

import copy
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import deploy_qa_expansion as release
import qa_release_gate as gate


SHA = "e" * 40
ACCOUNT = "000000004171"
DOMAIN = "uio-qa.internal"


class ReleaseGateTests(unittest.TestCase):
    def env(self):
        return {"GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_REF": "refs/heads/qa",
                "GITHUB_REPOSITORY": gate.REPOSITORY, "GITHUB_SHA": SHA,
                "REQUESTED_QA_SHA": SHA, "UIO_QA_EXPANSION_RELEASE_SHA": SHA}

    def test_only_approved_dispatch_of_live_qa_head_can_enter(self):
        self.assertEqual(gate.require_approved_head(self.env(), lambda _: {"object": {"sha": SHA}}), SHA)
        for field, bad in [("GITHUB_EVENT_NAME", "push"), ("GITHUB_REF", "refs/heads/main"),
                           ("GITHUB_REPOSITORY", "another/fork"), ("GITHUB_SHA", ""),
                           ("REQUESTED_QA_SHA", "f" * 40), ("UIO_QA_EXPANSION_RELEASE_SHA", "")]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                gate.require_approved_head(dict(self.env(), **{field: bad}), lambda _: self.fail("unexpected API"))
        with self.assertRaisesRegex(ValueError, "no longer the current"):
            gate.require_approved_head(self.env(), lambda _: {"object": {"sha": "f" * 40}})

    def test_no_artifacts_from_untrusted_failed_or_stale_builds(self):
        good = {"id": 100, "head_sha": SHA, "head_branch": "qa", "event": "push",
                "head_repository": {"full_name": gate.REPOSITORY}, "status": "completed", "conclusion": "success"}
        self.assertEqual(gate.successful_build(SHA, lambda _: {"workflow_runs": [good]}), 100)
        for field, bad in [("head_sha", "f" * 40), ("head_branch", "dev"), ("event", "pull_request"),
                           ("head_repository", {}), ("status", "in_progress"), ("conclusion", "failure")]:
            with self.subTest(field=field), self.assertRaises(ValueError):
                gate.successful_build(SHA, lambda _: {"workflow_runs": [dict(good, **{field: bad})]})
        with self.assertRaises(ValueError):
            gate.successful_build(SHA, lambda _: {"workflow_runs": [good, dict(good, id=101, conclusion="failure")]})


class ExpansionInventoryTests(unittest.TestCase):
    def approved(self):
        return {"environment": "qa", "expected_account_id": ACCOUNT, "aws_region": "us-east-1",
                "data_key_arn": f"arn:aws:kms:us-east-1:{ACCOUNT}:key/00000000-0000-0000-0000-000000000001",
                "owners": {
                    owner: {"instance_id": "i-" + str(i) * 17, "private_dns": f"{owner}.{DOMAIN}",
                            "ecr_repository_name": f"uio/qa/{owner}", "ssm_release_document": f"uio-qa-{owner}-release",
                            "ssm_release_document_version": "1", "ssm_release_document_hash": "c" * 64,
                            "runtime_secret_arn": f"arn:aws:secretsmanager:us-east-1:{ACCOUNT}:secret:uio/qa/{owner}-fixture",
                            "bundle_version": "a" * 32}
                    for i, owner in enumerate(release.EXPANSION_OWNERS, start=1)
                }}

    def test_inventory_rejects_cross_owner_mismatches(self):
        good = self.approved()
        self.assertEqual(release.validate_manifest(good, ACCOUNT, DOMAIN), good["owners"])
        owner = "geography-competition"
        for field, value in [("private_dns", "malicious.example"), ("ssm_release_document", "AWS-RunShellScript"),
                             ("ssm_release_document_version", "$LATEST"), ("ssm_release_document_hash", "anything"),
                             ("runtime_secret_arn", f"arn:aws:secretsmanager:us-east-1:{ACCOUNT}:secret:uio/qa/studies-abc"),
                             ("instance_id", good["owners"]["sources-evidence"]["instance_id"])]:
            bad = copy.deepcopy(good)
            bad["owners"][owner][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                release.validate_manifest(bad, ACCOUNT, DOMAIN)
        with self.assertRaises(ValueError):
            release.validate_manifest(good, "111111111111", DOMAIN)

    def test_send_command_is_pinned_to_the_reviewed_document_and_instance(self):
        spec = self.approved()["owners"]["geography-competition"]
        digest = "sha256:" + "d" * 64
        with patch.object(release, "read_aws", return_value={"Command": {"CommandId": "fixture"}}) as aws:
            self.assertEqual(release.send_release(spec, digest, lambda: SHA), "fixture")
            arguments = aws.call_args.args
            self.assertEqual(arguments[:4], ("ssm", "send-command", "--instance-ids", spec["instance_id"]))
            for flag, value in [("--document-name", spec["ssm_release_document"]), ("--document-version", "1"),
                                ("--document-hash", spec["ssm_release_document_hash"]),
                                ("--document-hash-type", "Sha256")]:
                self.assertEqual(arguments[arguments.index(flag) + 1], value)
            parameters = json.loads(arguments[arguments.index("--parameters") + 1])
            self.assertEqual(parameters, {"ImageDigest": [digest], "BundleVersion": [spec["bundle_version"]]})
        with patch.object(release, "read_aws") as aws, self.assertRaises(ValueError):
            def stale():
                raise ValueError("stale")
            release.send_release(spec, digest, stale)
        aws.assert_not_called()

    def test_approval_is_required_before_the_first_aws_operation(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(release, "read_aws") as aws:
            with self.assertRaises(ValueError):
                release.run({}, Path(folder), Path(folder), {})
            aws.assert_not_called()


if __name__ == "__main__":
    unittest.main()
