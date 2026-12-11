import unittest
from unittest.mock import patch

import review_plan


class TargetChecks(unittest.TestCase):
    account = "0" * 12

    def check(self, changes=None):
        replies = {
            "get-caller-identity": {"Account": self.account, "Arn": f"arn:aws:sts::{self.account}:assumed-role/voclabs/test"},
            "get-bucket-location": {"LocationConstraint": None},
            "get-bucket-tagging": {"TagSet": [
                {"Key": "Project", "Value": "UIO-Market-Intelligence"},
                {"Key": "Environment", "Value": "qa"},
                {"Key": "Service", "Value": "terraform-state"},
            ]},
            "get-bucket-versioning": {"Status": "Enabled"},
            "get-public-access-block": {"PublicAccessBlockConfiguration": {
                key: True for key in ("BlockPublicAcls", "IgnorePublicAcls", "BlockPublicPolicy", "RestrictPublicBuckets")
            }},
        }
        replies.update(changes or {})

        def reply(service, operation, *args):
            if service == "s3api":
                self.assertEqual(args, ("--bucket", "fixture", "--expected-bucket-owner", self.account))
            return replies[operation]

        with patch.object(review_plan, "read_aws", side_effect=reply):
            review_plan.verify_target(self.account, "fixture")

    def test_approved_binding(self):
        self.check()

    def test_foreign_or_unprotected_target(self):
        for operation, value in [
            ("get-caller-identity", {"Account": "1" * 12, "Arn": "other"}),
            ("get-caller-identity", {"Account": self.account, "Arn": "wrong-role"}),
            ("get-bucket-location", {"LocationConstraint": "us-west-2"}),
            ("get-bucket-tagging", {"TagSet": []}),
            ("get-bucket-versioning", {"Status": "Suspended"}),
            ("get-public-access-block", {"PublicAccessBlockConfiguration": {}}),
        ]:
            with self.subTest(operation=operation, value=value), self.assertRaises(ValueError):
                self.check({operation: value})

    def test_cli_pins_profile_and_region(self):
        with patch("review_plan.subprocess.run") as run:
            run.return_value.returncode = 0
            run.return_value.stdout = "{}"
            review_plan.read_aws("sts", "get-caller-identity")
            command = run.call_args.args[0]
            self.assertEqual(command[command.index("--profile") + 1], "default")
            self.assertEqual(command[command.index("--region") + 1], "us-east-1")


class ExistingReleaseChecks(unittest.TestCase):
    host_ami = "ami-" + "1" * 17

    def state(self, owners=("accounts-access", "studies"), enabled=True):
        return {"values": {"outputs": {"application_release_enabled": {"value": enabled}},
                           "root_module": {"resources": [
                               {"mode": "managed", "type": "aws_instance",
                                "address": f'aws_instance.application["{owner}"]',
                                "values": {"ami": self.host_ami}}
                               for owner in owners]}}}

    def test_only_existing_owner_hosts_on_the_accepted_ami_can_update(self):
        review_plan.verify_release_update_state(self.state(), self.host_ami)
        for state, image in (
            ({}, self.host_ami),
            (self.state(enabled=False), self.host_ami),
            (self.state(owners=("accounts-access",)), self.host_ami),
            (self.state(owners=("accounts-access", "studies", "other")), self.host_ami),
            (self.state(), "ami-" + "2" * 17),
        ):
            with self.subTest(state=state, image=image), self.assertRaisesRegex(ValueError, "two existing QA owner hosts"):
                review_plan.verify_release_update_state(state, image)
