"""Exercise the private staging path against an in-memory S3 API."""
import hashlib
import io
import json
from pathlib import Path
import tarfile
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import qa_web_stage as web

ACCOUNT = "000000003748"
SHA = "ab" * 20
BUCKET = f"uio-qa-{ACCOUNT}-web-nginx"
ARN = f"arn:aws:s3:::{BUCKET}"


class Staging(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dist = Path(tmp.name).resolve()
        (self.dist / "assets").mkdir()
        (self.dist / "index.html").write_text('<script type="module" src="/assets/main.js"></script>')
        (self.dist / "assets/main.js").write_text("export default 1")
        self.objects = {}
        self.writes = []
        self.replies = {
            "get-caller-identity": {"Account": ACCOUNT},
            "get-bucket-location": {"LocationConstraint": None},
            "get-bucket-tagging": {"TagSet": [{"Key": k, "Value": v} for k, v in {
                "Project": "UIO-Market-Intelligence", "Environment": "qa", "Component": "web-nginx",
                "ManagedBy": "external", "Owner": "qa"}.items()]},
            "get-public-access-block": {"PublicAccessBlockConfiguration": dict.fromkeys(
                ["BlockPublicAcls", "IgnorePublicAcls", "BlockPublicPolicy", "RestrictPublicBuckets"], True)},
            "get-bucket-ownership-controls": {"OwnershipControls": {"Rules": [
                {"ObjectOwnership": "BucketOwnerEnforced"}]}},
            "get-bucket-versioning": {"Status": "Enabled"},
            "get-bucket-encryption": {"ServerSideEncryptionConfiguration": {"Rules": [
                {"ApplyServerSideEncryptionByDefault": {"SSEAlgorithm": "AES256"}}]}},
            "get-bucket-policy-status": {"PolicyStatus": {"IsPublic": False}},
            "get-bucket-policy": {"Policy": json.dumps({"Statement": [{
                "Effect": "Deny", "Principal": "*", "Action": "s3:*",
                "Resource": [ARN, ARN + "/*"], "Condition": {"Bool": {"aws:SecureTransport": "false"}}
            }]})},
        }
        client = patch.object(web, "aws", self.aws)
        client.start()
        self.addCleanup(client.stop)

    def aws(self, service, op, *args):
        if service != "sts":
            self.assertEqual(service, "s3api")
            self.assertEqual(args[:4], ("--bucket", BUCKET, "--expected-bucket-owner", ACCOUNT))
        if op == "list-objects-v2":
            return {"Contents": [{"Key": k} for k in self.objects]}
        if op == "put-object":
            key = args[args.index("--key") + 1]
            self.assertNotIn(key, self.objects)
            self.assertEqual(args[args.index("--if-none-match") + 1], "*")
            self.writes.append(key)
            self.objects[key] = {"ChecksumSHA256": args[args.index("--checksum-sha256") + 1],
                                 "VersionId": "v" + str(len(self.writes))}
            return self.objects[key]
        if op == "head-object":
            return self.objects[args[args.index("--key") + 1]]
        return self.replies[op]

    def test_package_and_read_only_default(self):
        package = web.package(self.dist)
        self.assertEqual(package, web.package(self.dist))
        manifest = json.loads(package["manifest.json"])
        self.assertEqual(manifest["bundle_sha256"], hashlib.sha256(package["bundle.tar.gz"]).hexdigest())
        with tarfile.open(fileobj=io.BytesIO(package["bundle.tar.gz"]), mode="r:gz") as tar:
            self.assertEqual({entry.name: hashlib.sha256(tar.extractfile(entry).read()).hexdigest()
                              for entry in tar}, manifest["files"])
        self.assertEqual(web.stage(self.dist, ACCOUNT, SHA)["versions"], {})
        self.assertFalse(self.writes)

    def test_recover_partial_upload_and_refuse_mismatched_content(self):
        result = web.stage(self.dist, ACCOUNT, SHA, True)
        self.assertEqual(result["versions"], {"bundle.tar.gz": "v1", "manifest.json": "v2"})
        self.assertEqual(web.stage(self.dist, ACCOUNT, SHA, True), result)
        self.assertEqual(len(self.writes), 2)
        del self.objects[self.writes[-1]]
        self.assertEqual(web.stage(self.dist, ACCOUNT, SHA, True)["versions"]["manifest.json"], "v3")
        self.objects[self.writes[0]]["ChecksumSHA256"] = "corrupt"
        with self.assertRaises(web.Refused):
            web.stage(self.dist, ACCOUNT, SHA, True)
        self.assertEqual(len(self.writes), 3)

    def test_fail_closed_before_write(self):
        for op, invalid in [
            ("get-caller-identity", {"Account": "000000004309"}),
            ("get-bucket-tagging", {"TagSet": []}),
            ("get-bucket-policy-status", {"PolicyStatus": {"IsPublic": True}}),
            ("get-bucket-location", {"LocationConstraint": "us-west-2"}),
            ("get-bucket-policy", {"Policy": '{"Statement":[{"Effect":"Allow"}]}'}),
            ("get-bucket-versioning", {"Status": "Suspended"}),
            ("get-public-access-block", {"PublicAccessBlockConfiguration": {}}),
        ]:
            with self.subTest(op), patch.dict(self.replies, {op: invalid}), self.assertRaises(web.Refused):
                web.stage(self.dist, ACCOUNT, SHA, True)
        for target in ("000000004309", "3748"):
            with self.assertRaises(web.Refused):
                web.stage(self.dist, target, SHA, True)
        (self.dist / ".env").write_text("synthetic")
        with self.assertRaises(web.Refused):
            web.stage(self.dist, ACCOUNT, SHA, True)
        self.assertFalse(self.writes)
