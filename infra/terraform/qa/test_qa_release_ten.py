"""Cloud-free boundary and regression checks for the ten-service manual dispatch."""
from contextlib import ExitStack, nullcontext
from copy import deepcopy
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

import ci_credentials
import deploy_qa_ten as deploy
import deploy_qa_expansion as expansion
import qa_release_gate as gate
from qa_acceptance import AcceptanceError
from test_qa_acceptance import ACCOUNT, ENV, SOURCE, STUDY


def environment():
    owner = dict(STUDY, email="qa@example.test", subject=str(uuid4()), password="private-synthetic",
                 publishable_key="sb_publishable_synthetic")
    outsider = {"email": "outsider@example.test", "subject": str(uuid4()),
                "account_id": str(uuid4()), "password": "private-foreign"}
    return dict(ENV, GITHUB_REF="refs/heads/qa", GITHUB_REPOSITORY=gate.REPOSITORY, GITHUB_EVENT_NAME="workflow_dispatch",
                REQUESTED_QA_SHA=SOURCE, UIO_QA_TEN_RELEASE_SHA=SOURCE, ALLOW_SYNTHETIC_TEN_ACCEPTANCE="true",
                CI_RUN_ID="42", QA_RELEASE_SCOPE="ten", QA_ACTION="stage", GITHUB_RUN_ID="75",
                UIO_QA_TEN_FIXTURE="private", UIO_QA_ACCEPTANCE_FIXTURE=json.dumps(owner),
                UIO_QA_FOUR_SERVICE_FIXTURE=json.dumps({"allow_synthetic_writes": True,
                                                       "study_id": STUDY["study_id"], "outsider": outsider}))


HOSTS = {owner: "i-" + format(i, "x") * 17 for i, owner in enumerate(deploy.OWNERS, 1)}
DIGESTS = {owner: "sha256:" + format(i, "x") * 64 for i, owner in enumerate(deploy.OWNERS, 1)}


def records():
    common = {"environment": "qa", "expected_account_id": ACCOUNT, "aws_region": "us-east-1",
              "data_key_arn": f"arn:aws:kms:us-east-1:{ACCOUNT}:key/00000000-0000-0000-0000-000000000001",
              "enable_commercial_services": True, "enable_surveys": True, "enable_ten_services": True}

    def inventory(owners):
        return dict(common, owners={owner: {
            "instance_id": HOSTS[owner], "private_dns": f"{owner}.{deploy.DOMAIN}",
            "ecr_repository_name": f"uio/qa/{owner}", "ssm_release_document": f"uio-qa-{owner}-release",
            "ssm_release_document_version": "2", "ssm_release_document_hash": "c" * 64,
            "runtime_secret_arn": f"arn:aws:secretsmanager:us-east-1:{ACCOUNT}:secret:uio/qa/{owner}-application-abc123",
            "db_port": 5432, "db_name": deploy.DATABASES[owner],
            "db_address": f"uio-qa-{owner}.fake.us-east-1.rds.amazonaws.com",
            **({"journal_db_name": "suppression_db", "journal_db_port": 5432,
                "journal_db_address": "uio-qa-suppression.fake.us-east-1.rds.amazonaws.com"}
               if owner == deploy.AUDIT else {}),
            "bundle_version": "a" * 32,
        } for owner in owners})

    baseline = dict(common, qa_stage="partial", iam_mode="academy", enable_application_release=True,
                    private_domain=deploy.DOMAIN, enable_qa_four_service_gateway=True,
                    qa_auth={"issuer": "private-issuer"}, app_digests={k: DIGESTS[k] for k in deploy.BASE_OWNERS})
    approved = inventory(expansion.EXPANSION_OWNERS)
    four = dict(common, source_commit=SOURCE, baseline_source_commit=SOURCE, owners=deepcopy(approved["owners"]),
                app_digests={k: DIGESTS[k] for k in deploy.FOUR})
    return {deploy.BASELINE: baseline, f"qa/ec2/releases/{SOURCE}.json": deepcopy(baseline),
            expansion.APPROVED_KEY: approved, expansion.ACCEPTED_KEY: four, deploy.APPROVED: inventory(deploy.NEW)}


class ReleaseTests(unittest.TestCase):
    def test_ten_dispatch_credentials_must_be_approved_separately(self):
        env = environment()
        with tempfile.TemporaryDirectory() as tmp:
            ctx = dict(env, RUNNER_TEMP=tmp, GITHUB_ENV=str(Path(tmp) / "job"),
                       AWS_ACCESS_KEY_ID="test", AWS_SECRET_ACCESS_KEY="test", AWS_SESSION_TOKEN="test")
            with patch.dict(os.environ, ctx, clear=True), patch.object(gate, "urlopen") as opened:
                os.environ["GH_TOKEN"] = "fixture"
                opened.return_value.__enter__.return_value.read.return_value = json.dumps({"object": {"sha": SOURCE}})
                os.environ["UIO_QA_EXPANSION_RELEASE_SHA"] = SOURCE
                del os.environ["UIO_QA_TEN_RELEASE_SHA"]
                with self.assertRaises(ValueError):
                    ci_credentials.main()
                self.assertFalse((Path(tmp) / "uio-qa-aws-credentials").exists())
                os.environ["UIO_QA_TEN_RELEASE_SHA"] = SOURCE
                ci_credentials.main()
                self.assertTrue((Path(tmp) / "uio-qa-aws-credentials").is_file())
                self.assertNotIn("aws_secret_access_key", (Path(tmp) / "job").read_text())

    def test_reject_wrong_dispatch_before_cloud(self):
        for change in ({"GITHUB_REF": "refs/heads/main"}, {"GITHUB_EVENT_NAME": "push"},
                       {"REQUESTED_QA_SHA": "d" * 40}, {"ALLOW_SYNTHETIC_TEN_ACCEPTANCE": "false"},
                       {"CI_RUN_ID": "43"}, {"UIO_QA_ACCOUNT_ID": "000000004171"}, {"QA_RELEASE_SCOPE": "four"},
                       {"QA_ACTION": "release"}, {"QA_ACTION": "stage", "QA_STAGE_RUN_ID": "34"},
                       {"QA_ACTION": "release", "QA_STAGE_RUN_ID": "73", "UIO_QA_TEN_APPROVED_STAGE": "74",
                        "QA_PROVISIONED": "true"}):
            with self.subTest(change=change), ExitStack() as stack:
                stack.enter_context(patch.dict(os.environ, GH_TOKEN="fixture"))
                cloud = stack.enter_context(patch.object(deploy, "read_aws"))
                opened = stack.enter_context(patch.object(gate, "urlopen"))
                opened.return_value.__enter__.return_value.read.return_value = json.dumps({"object": {"sha": SOURCE}})
                stack.enter_context(patch.object(deploy, "successful_build", return_value=42))
                stack.enter_context(patch.object(deploy, "acceptance_module"))
                with self.assertRaises(ValueError):
                    deploy.run(dict(environment(), **change), None, None, None, {})
                cloud.assert_not_called()

    def test_release_requires_successful_staging_from_qa(self):
        good = {"head_sha": SOURCE, "head_branch": "qa", "event": "workflow_dispatch",
                "head_repository": {"full_name": gate.REPOSITORY}, "status": "completed",
                "conclusion": "success", "path": ".github/workflows/qa-ten-service-release.yml"}
        with patch.object(deploy, "require_approved_head", return_value=SOURCE), patch.object(deploy, "github") as request:
            for k, v in [("head_sha", "d" * 40), ("event", "push"), ("head_branch", "dev"), ("path", "other"),
                         ("head_repository", {"full_name": "fork"}), ("status", "queued"), ("conclusion", "failure")]:
                request.return_value = {**good, k: v}
                with self.subTest(k=k), self.assertRaises(ValueError):
                    deploy.approve(dict(environment(), QA_ACTION="release", QA_STAGE_RUN_ID="75",
                                        QA_PROVISIONED="true", UIO_QA_TEN_APPROVED_STAGE="75"))

    def test_suppression_database_is_separate_and_private(self):
        for key, value in (("journal_db_port", 5433), ("journal_db_name", "audit_db"),
                           ("journal_db_address", "uio-qa-audit-retention.fake.us-east-1.rds.amazonaws.com"),
                           ("journal_db_address", "db.example.org")):
            docs = records()
            docs[deploy.APPROVED]["owners"][deploy.AUDIT][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                deploy.validate_inventory(docs, ACCOUNT, SOURCE)

    def test_inventory_is_opted_in_current_and_owner_bound(self):
        for path, field, value in ((deploy.BASELINE, "enable_commercial_services", False),
                                   (expansion.APPROVED_KEY, "enable_commercial_services", False),
                                   (deploy.APPROVED, "enable_commercial_services", False),
                                   (deploy.APPROVED, "enable_surveys", False),
                                   (deploy.APPROVED, "enable_ten_services", False),
                                   (expansion.ACCEPTED_KEY, "source_commit", "f" * 40),
                                   (expansion.ACCEPTED_KEY, "baseline_source_commit", "f" * 40),
                                   (expansion.ACCEPTED_KEY, "owners", {}),
                                   (deploy.APPROVED, "owners", {})):
            with self.subTest(path=path, field=field), self.assertRaises(ValueError):
                docs = records()
                docs[path][field] = value
                deploy.validate_inventory(docs, ACCOUNT, SOURCE)
        docs = records()
        docs[deploy.APPROVED]["owners"][deploy.PRICES]["ssm_release_document"] = "AWS-RunShellScript"
        with self.assertRaises(ValueError):
            deploy.validate_inventory(docs, ACCOUNT, SOURCE)

    def test_wrong_database_and_unpinned_owner_bundle_are_rejected(self):
        for field, value in (("db_name", "evidence_db"), ("db_port", 8080), ("bundle_version", "AWSCURRENT"),
                             ("runtime_secret_arn", f"arn:aws:secretsmanager:us-east-1:{ACCOUNT}:secret:uio/qa/{deploy.PRICES}-wrong-abc123")):
            with self.subTest(field=field), self.assertRaises(ValueError):
                docs = records()
                docs[deploy.APPROVED]["owners"][deploy.PRICES][field] = value
                deploy.validate_inventory(docs, ACCOUNT, SOURCE)

    def test_existing_immutable_tags_on_partial_retry_require_the_exact_image(self):
        owner = deploy.PRICES
        digest = DIGESTS[owner]
        for expected in (digest, DIGESTS[deploy.SUPPLIERS]):
            response = {"images": [{"imageId": {"imageDigest": digest}, "imageManifest": json.dumps(
                {"schemaVersion": 2, "config": {"digest": digest}})}]}
            with patch.object(expansion, "docker", side_effect=[b"", json.dumps([{"Id": expected}])]) as docker, \
                    patch.object(expansion, "read_aws", side_effect=[{"imageDetails": [{"imageDigest": digest}]}, response]):
                with self.assertRaises(ValueError) if expected != digest else nullcontext():
                    result = expansion.publish_image(owner, expected, "archive", "registry", SOURCE, "auth",
                                                     lambda: self.fail("immutable tag must never be pushed again"))
                    self.assertEqual(result, digest)
                self.assertEqual(docker.call_count, 2)

    def test_stage_then_release(self):
        for failure in ("account", "image", "inventory_drift", "partial", "acceptance", "mismatched_stage", "health", "bootstrap", "verify", "missing_receipt", None):
            with self.subTest(failure=failure), ExitStack() as stack:
                folder = Path(stack.enter_context(tempfile.TemporaryDirectory()))
                docs = records()
                received, saved, checks = [], [], []

                def mock(module, name, **kwargs):
                    return stack.enter_context(patch.object(module, name, **kwargs))

                def read(_, key, *args):
                    if key == deploy.ACCEPTED:
                        raise ValueError("NoSuchKey")
                    received.append(key)
                    changed = failure == "inventory_drift" and received.count(key) > 1
                    return docs[key], "changed" if changed else "original"

                def cloud(service, operation, *args):
                    if service == "sts":
                        account = "000000003748" if failure == "account" else ACCOUNT
                        return {"Account": account, "Arn": f"arn:aws:sts::{account}:assumed-role/voclabs/test"}
                    self.assertEqual((service, operation), ("s3api", "put-object"))
                    self.assertEqual(args[args.index("--key") + 1], deploy.ACCEPTED)
                    self.assertIn("--if-none-match", args)
                    self.assertIn("aws:kms", args)
                    saved.append(json.loads(Path(args[args.index("--body") + 1]).read_text()))

                def invoke(spec, digest, current):
                    current()
                    self.assertIn(spec["instance_id"], {HOSTS[k] for k in deploy.NEW})
                    return "command"

                def running(*a, **kw):
                    checks.append((a, kw))
                    if failure == "health" and len(a[1]) == 10:
                        raise ValueError("Unhealthy")

                mock(deploy, "require_approved_head", return_value=SOURCE)
                mock(deploy, "successful_build", return_value=42)
                mock(deploy, "verify_artifact", side_effect=lambda _, owner, *a, **kw: DIGESTS[owner])
                mock(deploy, "read_aws", side_effect=cloud)
                mock(deploy, "get_object", side_effect=read)
                mock(expansion, "find_host", side_effect=lambda owner, account: HOSTS[owner])
                mock(expansion, "verify_existing_owner")
                mock(deploy, "verify_installed_image", side_effect=ValueError if failure == "image" else None)
                mock(expansion, "verify_running", side_effect=running)
                login = mock(deploy, "registry_login")
                publish = mock(expansion, "publish_image", side_effect=lambda owner, *a: DIGESTS[owner])
                command = mock(expansion, "send_release", side_effect=invoke)
                mock(expansion, "wait_for_commands", side_effect=[None, ValueError("MS-06")] if failure == "partial" else None)
                acceptance = mock(deploy, "acceptance_module").return_value
                if failure == "acceptance":
                    acceptance.verify.side_effect = AcceptanceError("denied")
                acceptance.verify.return_value = {"status": "passed", "source_commit": SOURCE}
                if failure == "missing_receipt":
                    acceptance.verify.return_value = {"status": "failed", "source_commit": SOURCE}
                report = {}
                early = failure in ("account", "image", "inventory_drift")
                with self.assertRaises(ValueError) if early else nullcontext():
                    deploy.run(environment(), folder, folder, folder, report)
                command.assert_not_called()
                self.assertFalse(saved)
                if early:
                    login.assert_not_called()
                    continue
                self.assertEqual(report["status"], "staged")
                self.assertNotIn("private", json.dumps(report))
                self.assertEqual(publish.call_count, 6)
                if failure == "mismatched_stage":
                    report["inventory"] = "stale"
                (folder / "qa-ten-release.json").write_text(json.dumps(report))
                mock(deploy, "github", return_value={"head_sha": SOURCE, "head_branch": "qa",
                     "event": "workflow_dispatch", "head_repository": {"full_name": gate.REPOSITORY},
                     "path": ".github/workflows/qa-ten-service-release.yml", "status": "completed", "conclusion": "success"})
                report = {}
                env = dict(environment(), QA_ACTION="release", QA_STAGE_RUN_ID="75", QA_PROVISIONED="true",
                           UIO_QA_TEN_APPROVED_STAGE="75", GITHUB_RUN_ID="76")
                if failure in ("bootstrap", "verify"):
                    env["QA_ACTION"] = failure
                failed = failure not in (None, "verify", "bootstrap")
                with self.assertRaises((ValueError, AcceptanceError)) if failed else nullcontext():
                    deploy.run(env, folder, folder, folder, report)
                self.assertEqual(command.call_count, {"partial": 2, "mismatched_stage": 0, "verify": 0}.get(failure, 6))
                self.assertEqual(publish.call_count, 6)
                self.assertEqual(set(checks[0][0][1]), set(deploy.FOUR))
                for name in ("PRICES", "SURVEYS", "ANALYSIS", "REPORTS", "AUDIT"):
                    self.assertIn(f"UIO_{name}_PORT=9091", checks[0][0][4])
                settings = checks[0][1]["owner_env"]
                self.assertIn("SUPPLIERS_GRPC_PORT=9091", settings["sources-evidence"])
                self.assertIn("UIO_AUDIT_QA_ENABLED=true", settings["audit-retention"])
                if failure == "bootstrap":
                    self.assertEqual(report["stage"], "fixtures_required_before_acceptance")
                    acceptance.verify.assert_not_called()
                    self.assertEqual(report["status"], "healthy_unaccepted")
                    self.assertFalse(report["accepted"])
                    self.assertFalse(saved)
                    continue
                if failed:
                    self.assertFalse(saved)
                else:
                    acceptance.verify.assert_called_once()
                    self.assertEqual(saved[0]["app_digests"], DIGESTS)
                    self.assertEqual(report["status"], "passed")
                    self.assertNotIn("private", json.dumps(report))


class WorkflowBoundaries(unittest.TestCase):
    workflows = Path(__file__).resolve().parents[3] / ".github" / "workflows"

    def test_manual_release_jobs_are_not_available_on_pull_requests(self):
        for scope in ("ten", "four"):
            with self.subTest(scope=scope):
                workflow = (self.workflows / f"qa-{scope}-service-release.yml").read_text()
                self.assertIn("branches: [dev]", workflow)
                self.assertNotIn("  push:", workflow)
                validation, protected = workflow.split("  validation:", 1)[1].split("\n\n", 1)
                self.assertIn("github.event_name == 'pull_request'", validation)
                self.assertNotIn("secrets.", validation)
                self.assertNotIn("environment:", validation)
                self.assertIn("uio-qa-service-deployment", workflow)
                self.assertIn("environment: qa", protected)
                self.assertIn("github.ref == 'refs/heads/qa'", protected)
                self.assertIn("github.event_name == 'workflow_dispatch'", protected)
                self.assertNotIn("terraform apply", protected)
                if scope == "ten":
                    self.assertIn("vars.UIO_QA_TEN_ENABLED == 'true'", protected)
                    self.assertIn("vars.UIO_QA_SEVEN_ENABLED != 'true'", protected)
                    self.assertIn("needs.journey.result == 'success'", protected)
                    self.assertIn("needs.images.result == 'success'", protected)
                    for owner in deploy.OWNERS:
                        self.assertIn(owner, protected)
                    self.assertIn("run-id: ${{ steps.gate.outputs.ci-run-id }}", protected)
                    self.assertIn("run-id: ${{ inputs.stage_run_id }}", protected)
                    self.assertNotIn("--provision", protected)

    def test_automatic_baseline_is_opt_in_and_excludes_ten_service_mode(self):
        service = (self.workflows / "service-ci.yml").read_text()
        condition = service.split("  deploy-qa:", 1)[1].split("    needs:", 1)[0]
        self.assertIn("needs.changes.outputs.qa-baseline-deploy == 'true' &&", condition)
        self.assertIn("vars.UIO_QA_BASELINE_AUTODEPLOY == 'true' && vars.UIO_QA_TEN_ENABLED != 'true'", condition)
        self.assertIn("vars.UIO_QA_SEVEN_ENABLED != 'true'", condition)
        self.assertIn("github.ref == 'refs/heads/qa'", condition)
        self.assertIn("group: uio-qa-service-deployment", service)
