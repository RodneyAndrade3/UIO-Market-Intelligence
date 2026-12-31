"""Cloud-free checks for the manual seven-service release and its closed owner set."""

from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch

import ci_credentials
import deploy_qa_expansion as expansion
import deploy_qa_seven as release
import qa_release_gate as gate
from test_qa_acceptance import ENV, SOURCE

ACCOUNT = "000000003748"
HOSTS = {owner: f"i-{i:017x}" for i, owner in enumerate(release.OWNERS)}
DIGESTS = {owner: f"sha256:{i:064x}" for i, owner in enumerate(release.OWNERS)}
RUN = dict(id=73, head_sha=SOURCE, head_branch="qa", event="workflow_dispatch", status="completed",
           head_repository={"full_name": gate.REPOSITORY}, conclusion="success",
           path=".github/workflows/qa-four-service-release.yml")


def environment(action="stage", **changes):
    env = dict(ENV, UIO_QA_ACCOUNT_ID=ACCOUNT, GITHUB_REF="refs/heads/qa", GITHUB_REPOSITORY=gate.REPOSITORY,
               GITHUB_EVENT_NAME="workflow_dispatch", REQUESTED_QA_SHA=SOURCE, UIO_QA_SEVEN_RELEASE_SHA=SOURCE,
               UIO_QA_SEVEN_ENABLED="true", ALLOW_SYNTHETIC_SEVEN_ACCEPTANCE="true", QA_ACTION=action,
               QA_RELEASE_SCOPE="seven", GITHUB_RUN_ID="75", CI_RUN_ID="42", GH_TOKEN="test")
    if action != "stage":
        env.update(GITHUB_RUN_ID="76", QA_STAGE_RUN_ID="75", QA_PROVISIONED="true", UIO_QA_SEVEN_APPROVED_STAGE="75")
    return {**env, **changes}


def inventories():
    common = dict(environment="qa", expected_account_id=ACCOUNT, aws_region="us-east-1",
                  data_key_arn=f"arn:aws:kms:us-east-1:{ACCOUNT}:key/00000000-0000-0000-0000-000000000001",
                  enable_commercial_services=True, enable_surveys=True)

    def inventory(owners):
        return dict(common, owners={owner: dict(
            instance_id=HOSTS[owner], private_dns=f"{owner}.{release.DOMAIN}", ecr_repository_name="uio/qa/" + owner,
            ssm_release_document=f"uio-qa-{owner}-release", ssm_release_document_version="2",
            ssm_release_document_hash="c" * 64, bundle_version="a" * 32,
            runtime_secret_arn=f"arn:aws:secretsmanager:us-east-1:{ACCOUNT}:secret:uio/qa/{owner}-application-abc123",
            db_port=5432, db_name=release.DATABASES[owner], db_address=f"uio-qa-{owner}.fake.us-east-1.rds.amazonaws.com"
        ) for owner in owners})

    baseline = dict(common, qa_stage="partial", iam_mode="academy", enable_application_release=True,
                    private_domain=release.DOMAIN, enable_qa_four_service_gateway=True,
                    qa_auth={"issuer": "private-issuer"}, app_digests={k: DIGESTS[k] for k in release.BASE_OWNERS})
    approved = inventory(expansion.EXPANSION_OWNERS)
    four = dict(environment="qa", expected_account_id=ACCOUNT, source_commit=SOURCE, baseline_source_commit=SOURCE,
                owners=deepcopy(approved["owners"]), app_digests={k: DIGESTS[k] for k in release.FOUR})
    return {release.BASELINE: baseline, f"qa/ec2/releases/{SOURCE}.json": deepcopy(baseline),
            expansion.APPROVED_KEY: approved, expansion.ACCEPTED_KEY: four, release.APPROVED: inventory(release.NEW)}


class ReleaseBoundaries(unittest.TestCase):
    def test_workflow_limits_credentialed_steps_to_manual_qa(self):
        workflows = Path(__file__).resolve().parents[3] / ".github/workflows"
        workflow = (workflows / "qa-seven-service-release.yml").read_text()
        public, protected = workflow.split("\n  delivery:")
        self.assertNotIn("secrets.", public)
        self.assertNotIn("environment: qa", public)
        self.assertNotIn("\n  push:", public)
        self.assertIn("uio-qa-service-deployment", public)
        self.assertIn("cancel-in-progress: false", public)
        self.assertIn("options: [stage, bootstrap, release, verify]", public)
        self.assertIn("inputs.provisioned && inputs.stage_run_id != ''", protected)
        self.assertIn("inputs.allow_acceptance", protected)
        self.assertIn("owner: [products-prices, suppliers-quotes, surveys]", public)
        self.assertIn(release.FOUR_JOB, (workflows / release.FOUR_WORKFLOW).read_text())
        for guard in ("github.event_name == 'workflow_dispatch'", "github.ref == 'refs/heads/qa'",
                      "vars.UIO_QA_SEVEN_ENABLED == 'true'", "vars.UIO_QA_TEN_ENABLED != 'true'",
                      "needs.journey.result == 'success'", "needs.images.result == 'success'", "environment: qa",
                      "run-id: ${{ steps.gate.outputs.ci-run-id }}", "run-id: ${{ inputs.stage_run_id }}"):
            self.assertIn(guard, protected)
        for forbidden in ("terraform apply", "audit-retention", "analysis", "reports", "UIO_QA_TEN_RELEASE_SHA"):
            self.assertNotIn(forbidden, workflow)

    def test_automatic_baseline_is_disabled_for_seven_service_mode(self):
        workflow = (Path(__file__).resolve().parents[3] / ".github/workflows/service-ci.yml").read_text()
        condition = workflow.split("  deploy-qa:", 1)[1].split("    needs:", 1)[0]
        self.assertIn("vars.UIO_QA_BASELINE_AUTODEPLOY == 'true'", condition)
        self.assertIn("vars.UIO_QA_SEVEN_ENABLED != 'true'", condition)
        self.assertIn("github.ref == 'refs/heads/qa'", condition)
        self.assertIn("group: uio-qa-service-deployment", workflow)

    def test_latest_four_job_must_actually_have_passed(self):
        for change in (dict(head_sha="b" * 40), dict(status="queued"), dict(conclusion="failure"),
                       dict(head_repository={"full_name": "fork"}), dict(event="push"), dict(path="other")):
            api = Mock(return_value={"workflow_runs": [RUN, dict(RUN, id=74, **change)]})
            with self.subTest(change=change), self.assertRaises(ValueError):
                release.successful_four(SOURCE, api)
        for conclusion in ("skipped", "failure", "success"):
            api = Mock(side_effect=[{"workflow_runs": [RUN]}, {"jobs": [
                {"name": release.FOUR_JOB, "conclusion": conclusion}]}])
            if conclusion == "success":
                release.successful_four(SOURCE, api)
            else:
                with self.assertRaises(ValueError):
                    release.successful_four(SOURCE, api)
            api.assert_called_with("actions/runs/73/jobs")

    def test_approval_is_exclusive_and_precedes_credentials(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(gate, "urlopen") as opened:
            opened.return_value.__enter__.return_value.read.return_value = json.dumps({"object": {"sha": SOURCE}})
            ctx = environment(RUNNER_TEMP=tmp, GITHUB_ENV=str(Path(tmp) / "job"), AWS_ACCESS_KEY_ID="test",
                              AWS_SECRET_ACCESS_KEY="test", AWS_SESSION_TOKEN="test", UIO_QA_EXPANSION_RELEASE_SHA=SOURCE)
            for change in (dict(UIO_QA_SEVEN_RELEASE_SHA=""), dict(ALLOW_SYNTHETIC_SEVEN_ACCEPTANCE="false"),
                           dict(GITHUB_REF="refs/heads/dev"), dict(GITHUB_EVENT_NAME="pull_request")):
                with self.subTest(change=change), patch.dict(os.environ, {**ctx, **change}, clear=True):
                    with self.assertRaises(ValueError):
                        ci_credentials.main()
                    self.assertFalse((Path(tmp) / "uio-qa-aws-credentials").exists())
            with patch.dict(os.environ, ctx, clear=True):
                ci_credentials.main()
                self.assertTrue((Path(tmp) / "uio-qa-aws-credentials").exists())

    def test_exact_inventories_only(self):
        for key, field, value in ((expansion.APPROVED_KEY, "enable_ten_services", True),
                                  (release.APPROVED, "enable_ten_services", "false"),
                                  (release.APPROVED, "enable_surveys", False),
                                  (release.APPROVED, "enable_commercial_services", False),
                                  (expansion.ACCEPTED_KEY, "baseline_source_commit", "c" * 40),
                                  (expansion.ACCEPTED_KEY, "owners", {})):
            docs = inventories()
            docs[key][field] = value
            with self.subTest(key=key, field=field), self.assertRaises(ValueError):
                release.validate_inventory(docs, ACCOUNT, SOURCE)
        docs = inventories()
        docs[release.APPROVED]["owners"]["analysis"] = {}
        with self.assertRaises(ValueError):
            release.validate_inventory(docs, ACCOUNT, SOURCE)


class PhaseTests(unittest.TestCase):
    def setUp(self):
        self.folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.docs = inventories()
        self.enterContext(patch.dict(os.environ, GH_TOKEN="fixture"))

        def mock(module, name, **kwargs):
            return self.enterContext(patch.object(module, name, **kwargs))

        opened = mock(gate, "urlopen")
        opened.return_value.__enter__.return_value.read.return_value = json.dumps({"object": {"sha": SOURCE}})
        self.four = mock(release, "successful_four")
        self.source = mock(release, "github", return_value=dict(RUN, id=75, path=".github/workflows/qa-seven-service-release.yml"))
        mock(release, "successful_build", return_value=42)
        self.acceptance = mock(release, "acceptance_module").return_value
        self.acceptance.verify.return_value = {"status": "passed", "source_commit": SOURCE}
        self.cloud = mock(release, "read_aws", side_effect=self.cloud_call)
        mock(release, "get_object", side_effect=self.read)
        mock(expansion, "find_host", side_effect=lambda owner, account: HOSTS[owner])
        mock(expansion, "verify_existing_owner")
        self.installed = mock(release, "verify_installed_image")
        self.running = mock(expansion, "verify_running")
        mock(release, "registry_login")
        self.publish = mock(expansion, "publish_image", side_effect=lambda owner, *args: DIGESTS[owner])
        self.commands = mock(expansion, "send_release", side_effect=lambda spec, digest, current: current())
        self.wait = mock(expansion, "wait_for_commands")
        self.saved = []
        self.receipt = self.folder / "qa-seven-release.json"
        for owner, digest in DIGESTS.items():
            path = self.folder / ("docker-" + owner)
            path.mkdir()
            (path / "source-sha.txt").write_text(SOURCE)
            (path / "image.tar.gz").write_bytes(owner.encode())
            (path / "SHA256SUMS").write_text(hashlib.sha256(owner.encode()).hexdigest() + "  image.tar.gz")
            (path / "inspect.json").write_text(json.dumps([dict(Id=digest, RepoTags=[f"uio/{owner}:ci"])]))

    def read(self, bucket, key, account, private):
        if key == release.ACCEPTED and key not in self.docs:
            raise ValueError("NoSuchKey")
        doc = self.docs[key]
        return doc, release.fingerprint(doc)

    def cloud_call(self, service, operation, *args):
        if service == "sts":
            return {"Account": ACCOUNT, "Arn": f"arn:aws:sts::{ACCOUNT}:assumed-role/voclabs/test"}
        self.assertEqual((service, operation), ("s3api", "put-object"))
        self.assertEqual(args[args.index("--key") + 1], "qa/ec2/seven/accepted-runtime.json")
        self.assertIn("--if-none-match", args)
        self.assertIn("aws:kms", args)
        self.saved.append(json.loads(Path(args[args.index("--body") + 1]).read_text()))

    def phase(self, name="stage", **kwargs):
        report = {}
        release.run(environment(name, **kwargs), self.folder, self.folder, self.folder, report)
        self.assertNotIn("private", json.dumps(report))
        if name == "stage":
            self.receipt.write_text(json.dumps(report))
        return report

    def test_dispatch_and_artifact_failures_before_cloud(self):
        for change in (dict(UIO_QA_SEVEN_ENABLED="false"), dict(UIO_QA_TEN_ENABLED="true"),
                       dict(QA_RELEASE_SCOPE="ten"), dict(UIO_QA_ACCOUNT_ID="000000002681"),
                       dict(CI_RUN_ID="41"), dict(QA_STAGE_RUN_ID="75")):
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.phase(**change)
        for change in (dict(QA_PROVISIONED="false"), dict(UIO_QA_SEVEN_APPROVED_STAGE="76")):
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.phase("release", **change)
        self.source.return_value = RUN
        with self.assertRaises(ValueError):
            self.phase("verify")
        (self.folder / "docker-surveys" / "image.tar.gz").write_bytes(b"changed")
        with self.assertRaises(ValueError):
            self.phase()
        self.cloud.assert_not_called()

    def test_stale_receipt_or_missing_owner_stops_before_installation(self):
        self.phase()
        original = json.loads(self.receipt.read_text())
        for key, value in (("stage_run", "77"), ("ci_run_id", "40"), ("source_commit", "c" * 40),
                           ("app_digests", {}), ("images", {})):
            self.receipt.write_text(json.dumps({**original, key: value}))
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.phase("release")
        self.commands.assert_not_called()
        self.assertFalse(self.saved)

    def test_stage_bootstrap_then_verify(self):
        self.assertEqual(self.phase()["status"], "staged")
        self.assertEqual([c.args[0] for c in self.publish.call_args_list], list(release.NEW))
        self.assertEqual([c.args[0] for c in self.installed.call_args_list], list(release.FOUR))
        self.commands.assert_not_called()
        self.assertEqual(self.phase("bootstrap")["status"], "healthy_unaccepted")
        self.assertEqual([c.args[0]["instance_id"] for c in self.commands.call_args_list], [HOSTS[k] for k in release.NEW])
        self.acceptance.verify.assert_not_called()
        self.assertFalse(self.saved)
        self.commands.reset_mock()
        self.assertEqual(self.phase("verify")["status"], "passed")
        self.commands.assert_not_called()
        self.assertEqual(self.saved[0]["app_digests"], DIGESTS)
        self.assertEqual(self.acceptance.verify.call_args.args[0], HOSTS)
        settings = self.running.call_args.kwargs["owner_env"]
        self.assertEqual(set(settings), set(release.OWNERS[2:]))
        gateway = self.running.call_args.args[4]
        self.assertIn("UIO_SURVEYS_ENABLED=true", gateway)
        for prefix, name in zip(("PRICES", "SUPPLIERS", "SURVEYS"), release.NEW, strict=True):
            self.assertIn(f"UIO_{prefix}_HOST={name}.uio-qa.internal", gateway)
            self.assertIn(f"UIO_{prefix}_PORT=9091", gateway)
            self.assertIn("STUDIES_GRPC_HOST=studies.uio-qa.internal", settings[name])
            if name != "surveys":
                self.assertIn(f"{prefix}_GRPC_HOST={name}.uio-qa.internal", settings["sources-evidence"])
                self.assertIn(f"{prefix}_GRPC_PORT=9091", settings["sources-evidence"])
                self.assertIn("EVIDENCE_GRPC_HOST=sources-evidence.uio-qa.internal", settings[name])
        self.assertIn("GEOGRAPHY_GRPC_HOST=geography-competition.uio-qa.internal", settings["products-prices"])

    def test_unmatched_four_image_stops_before_publication(self):
        self.installed.side_effect = ValueError("Unexpected registry image")
        with self.assertRaises(ValueError):
            self.phase()
        self.publish.assert_not_called()
        self.commands.assert_not_called()

    def test_inventory_drift_or_previous_installation_blocks_bootstrap(self):
        self.phase()
        self.docs[release.ACCEPTED] = dict(environment="qa", expected_account_id=ACCOUNT, app_digests=DIGESTS)
        with self.assertRaises(ValueError):
            self.phase("bootstrap")
        self.docs[release.APPROVED]["owners"]["surveys"]["bundle_version"] = "b" * 32
        with self.assertRaises(ValueError):
            self.phase("release")
        self.commands.assert_not_called()

    def test_partial_release_and_stale_acceptance_never_record_success(self):
        self.phase()
        self.wait.side_effect = [None, ValueError("MS-06")]
        with self.assertRaises(ValueError):
            self.phase("release")
        self.acceptance.verify.assert_not_called()
        self.wait.side_effect = None
        self.acceptance.verify.return_value = {"status": "passed", "source_commit": "b" * 40}
        with self.assertRaises(ValueError):
            self.phase("release")
        self.assertFalse(self.saved)
        self.acceptance.verify.return_value = {"status": "passed", "source_commit": SOURCE}
        self.assertEqual(self.phase("release")["released"], list(release.NEW))
        self.assertEqual(len(self.saved), 1)
