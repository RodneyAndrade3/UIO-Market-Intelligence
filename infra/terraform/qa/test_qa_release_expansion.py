"""Cloud-free regressions for the explicitly approved four-service release."""

import copy
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import deploy_qa_expansion as release
import qa_release_gate as gate


SHA = "e" * 40
ACCOUNT = "000000003748"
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

    def test_seven_dispatch_needs_its_own_scope_opt_in_and_protected_commit(self):
        env = dict(self.env(), QA_RELEASE_SCOPE="seven", ALLOW_SYNTHETIC_SEVEN_ACCEPTANCE="true",
                   UIO_QA_SEVEN_ENABLED="true", UIO_QA_SEVEN_RELEASE_SHA=SHA, UIO_QA_TEN_RELEASE_SHA=SHA)
        self.assertEqual(gate.require_approved_head(env, lambda _: {"object": {"sha": SHA}}, seven=True), SHA)
        for change in ({"UIO_QA_SEVEN_RELEASE_SHA": ""}, {"UIO_QA_SEVEN_ENABLED": "false"},
                       {"UIO_QA_TEN_ENABLED": "TRUE"}, {"ALLOW_SYNTHETIC_SEVEN_ACCEPTANCE": "false"},
                       {"QA_RELEASE_SCOPE": "four"}, {"GITHUB_REF": "refs/heads/dev"}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                gate.require_approved_head(dict(env, **change), lambda _: self.fail("unexpected API"), seven=True)
        for flags in ({}, {"ten": True, "seven": True}):
            with self.assertRaises(ValueError):
                gate.require_approved_head(env, lambda _: self.fail("unexpected API"), **flags)
        with self.assertRaises(ValueError):
            gate.require_approved_head(dict(env, QA_RELEASE_SCOPE="ten", ALLOW_SYNTHETIC_TEN_ACCEPTANCE="true"),
                                       lambda _: self.fail("unexpected API"), ten=True)

    def test_retired_lab_and_other_account_with_same_suffix_are_rejected(self):
        env = dict(self.env(), UIO_QA_RELEASE_MANIFEST_KEY=release.BASELINE,
                   UIO_QA_ACCOUNT_ID="000000004171", UIO_QA_RELEASE_BUCKET="uio-qa-recovery-fixture")
        with patch.object(release, "require_approved_head", return_value=SHA), patch.object(release, "read_aws") as aws:
            for retired in ("000000004171", "000000002681", "000000004309"):
                with self.subTest(retired=retired), self.assertRaisesRegex(ValueError, "approved QA account"):
                    release.run(dict(env, UIO_QA_ACCOUNT_ID=retired), None, None, {})
            aws.assert_not_called()
            env["UIO_QA_ACCOUNT_ID"] = ACCOUNT
            other = "123456783748"
            aws.return_value = {"Account": other, "Arn": f"arn:aws:sts::{other}:assumed-role/voclabs/test"}
            with self.assertRaisesRegex(ValueError, "different account"):
                release.run(env, None, None, {})
            aws.assert_called_once_with("sts", "get-caller-identity")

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

    def test_approved_baseline_commit_must_be_in_qa_history(self):
        old = "d" * 40
        with patch.object(release.subprocess, "run") as ancestry:
            self.assertEqual(release.reviewed_baseline_source({}, SHA), SHA)
            with self.assertRaisesRegex(ValueError, "full baseline"):
                release.reviewed_baseline_source({"baseline_source_commit": "../archive"}, SHA)
            ancestry.assert_not_called()
            ancestry.return_value = subprocess.CompletedProcess([], 0)
            self.assertEqual(release.reviewed_baseline_source({"baseline_source_commit": old}, SHA), old)
            ancestry.assert_called_once_with(["git", "merge-base", "--is-ancestor", old, SHA],
                                             capture_output=True, check=False, timeout=10)
            ancestry.return_value = subprocess.CompletedProcess([], 1)
            with self.assertRaisesRegex(ValueError, "outside the current QA history"):
                release.reviewed_baseline_source({"baseline_source_commit": old}, SHA)

    def test_baseline_reuses_the_two_approved_digests_and_only_allows_gateway_enablement(self):
        archived = {"environment": "qa", "expected_account_id": ACCOUNT, "qa_stage": "partial",
                    "iam_mode": "academy", "enable_application_release": True, "private_domain": DOMAIN,
                    "app_digests": {owner: "sha256:" + str(i) * 64
                                    for i, owner in enumerate(release.BASE_OWNERS, start=1)},
                    "application_secrets": {"accounts-access": {"version_id": "protected-fixture-version"}}}
        live = {**archived, "enable_qa_four_service_gateway": True}
        release.verify_baseline(live, archived, ACCOUNT)
        release.verify_baseline(live, live, ACCOUNT)
        for change in ({"enable_qa_four_service_gateway": False}, {"private_domain": "other.internal"},
                       {"app_digests": dict.fromkeys(release.BASE_OWNERS, "sha256:" + "a" * 64)},
                       {"application_secrets": {"accounts-access": {"version_id": "a-different-version"}}}):
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, "accepted QA baseline"):
                release.verify_baseline({**live, **change}, archived, ACCOUNT)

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
