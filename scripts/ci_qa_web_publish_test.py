"""Offline QA web publisher checks. Never invoke the AWS executable."""
import base64
from contextlib import redirect_stderr, redirect_stdout
import hashlib
import io
import json
from pathlib import Path
import stat
from types import SimpleNamespace
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import qa_web_publish as web


ACCOUNT = "000000003748"
HOST = "qa-api.sintetico.ec"
DIST = "EXAMPLE123456"
ARN = f"arn:aws:cloudfront::{ACCOUNT}:distribution/{DIST}"
BUCKET = f"uio-qa-{ACCOUNT}-web"
SCRIPT = "assets/index-Du74F6Hk.js"
INDEX = f'<script type="module" crossorigin src="/{SCRIPT}"></script>'
SHA = "ae" * 20


def responses():
    web_origin = {"Id": "uio-qa-web", "DomainName": BUCKET + ".s3.us-east-1.amazonaws.com",
                  "OriginAccessControlId": "OACEXAMPLE", "S3OriginConfig": {"OriginAccessIdentity": ""}}
    api_origin = {"Id": "uio-qa-ms01", "DomainName": HOST, "CustomOriginConfig": {
        "OriginProtocolPolicy": "https-only", "HTTPSPort": 443, "OriginSslProtocols": {"Items": ["TLSv1.2"]}}}
    default = {"TargetOriginId": "uio-qa-web", "ViewerProtocolPolicy": "redirect-to-https",
               "AllowedMethods": {"Items": ["GET", "HEAD"]}, "CachePolicyId": web.OPTIMIZED,
               "LambdaFunctionAssociations": {"Quantity": 0},
               "FunctionAssociations": {"Items": [{"EventType": "viewer-request",
                   "FunctionARN": f"arn:aws:cloudfront::{ACCOUNT}:function/uio-qa-web-spa"}]}}
    routes = [{"PathPattern": path, "TargetOriginId": "uio-qa-ms01", "ViewerProtocolPolicy": "https-only",
               "CachePolicyId": web.DISABLED, "OriginRequestPolicyId": web.EXCEPT_HOST,
               "FunctionAssociations": {"Quantity": 0}, "LambdaFunctionAssociations": {"Quantity": 0},
               "AllowedMethods": {"Items": ["GET", "HEAD", "POST", "PUT", "PATCH", "OPTIONS", "DELETE"]}}
              for path in ["/api", "/api/*"]]
    config = {"Enabled": True, "DefaultRootObject": "index.html", "CustomErrorResponses": {"Quantity": 0},
              "Aliases": {"Quantity": 0}, "Origins": {"Items": [web_origin, api_origin]},
              "DefaultCacheBehavior": default, "CacheBehaviors": {"Items": routes}}
    grant = {"Effect": "Allow", "Action": "s3:GetObject", "Resource": f"arn:aws:s3:::{BUCKET}/*",
             "Principal": {"Service": "cloudfront.amazonaws.com"}, "Condition": {"StringEquals": {"AWS:SourceArn": ARN}}}
    return {
        "get-caller-identity": {"Account": ACCOUNT},
        "get-public-access-block": {"PublicAccessBlockConfiguration": {
            "BlockPublicAcls": True, "BlockPublicPolicy": True, "IgnorePublicAcls": True, "RestrictPublicBuckets": True}},
        "get-bucket-ownership-controls": {"OwnershipControls": {"Rules": [{"ObjectOwnership": "BucketOwnerEnforced"}]}},
        "get-bucket-policy-status": {"PolicyStatus": {"IsPublic": False}},
        "get-bucket-policy": {"Policy": json.dumps({"Statement": [grant]})},
        "get-bucket-versioning": {"Status": "Enabled"},
        "get-distribution": {"Distribution": {"Id": DIST, "ARN": ARN, "Status": "Deployed", "DistributionConfig": config}},
        "get-origin-access-control": {"OriginAccessControl": {
            "Id": "OACEXAMPLE", "OriginAccessControlConfig": {"Name": "uio-qa-web", "SigningProtocol": "sigv4",
                                                            "SigningBehavior": "always", "OriginAccessControlOriginType": "s3"}}},
        "list-objects-v2": {"Contents": [{"Key": "index.html"}, {"Key": "assets/older.js"}]},
        "head-object": {"ETag": '"ABC"', "VersionId": "old-001"},
        "put-object": {"VersionId": "next-002"},
        "create-invalidation": {"Invalidation": {"Id": "INVALIDATION123"}},
        "wait": {},
    }


def flag(command, name):
    return command[command.index(name) + 1]


class PublishTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dist = Path(tmp.name).resolve()
        (self.dist / "assets").mkdir()
        (self.dist / "index.html").write_text(INDEX)
        (self.dist / SCRIPT).write_text('const key = "sb_publishable_example"')
        (self.dist / "assets/main.css").write_text("body{}")
        self.args = ["--dist", str(self.dist), "--sha", SHA, "--account", ACCOUNT,
                     "--distribution", DIST, "--api-host", HOST]
        self.replies = responses()
        self.calls = []
        self.fail = None
        mock = patch.object(web.subprocess, "run", side_effect=self.cli)
        mock.start()
        self.addCleanup(mock.stop)

    def cli(self, cmd, **kwargs):
        self.calls.append(cmd)
        self.assertEqual(cmd[0], "aws")
        self.assertTrue(kwargs["capture_output"])
        self.assertEqual(kwargs["env"]["AWS_IGNORE_CONFIGURED_ENDPOINT_URLS"], "true")
        self.assertEqual(flag(cmd, "--region"), "us-east-1")
        if cmd[1] == "s3api":
            self.assertEqual(flag(cmd, "--bucket"), BUCKET)
            self.assertEqual(flag(cmd, "--expected-bucket-owner"), ACCOUNT)
        if cmd[2] == "put-object":
            content = Path(flag(cmd, "--body")).read_bytes()
            self.assertEqual(content, (self.dist / flag(cmd, "--key")).read_bytes())
            self.assertEqual(base64.b64decode(flag(cmd, "--checksum-sha256")), hashlib.sha256(content).digest())
            self.assertEqual(flag(cmd, "--metadata"), "commit=" + SHA)
        if cmd[2] == self.fail:
            return subprocess.CompletedProcess(cmd, 1, b"private-output", b"private-error")
        return subprocess.CompletedProcess(cmd, 0, json.dumps(self.replies[cmd[2]]).encode())

    def invoke(self, *extra, code=0):
        self.calls.clear()
        stream = io.StringIO()
        with redirect_stdout(stream), redirect_stderr(stream):
            result = web.main([*self.args, *extra])
        log = stream.getvalue()
        self.assertEqual(result, code, log)
        for sensitive in (ACCOUNT, "private-error", "private-output", "sb_publishable_example"):
            self.assertNotIn(sensitive, log)
        return log

    def writes(self):
        return [c for c in self.calls if c[2] in {"put-object", "create-invalidation", "wait"}]

    def test_read_only_without_exact_opt_in(self):
        self.assertIn('"mode": "validate"', self.invoke())
        self.assertEqual(self.calls[0][2], "get-caller-identity")
        self.assertIn("get-origin-access-control", [c[2] for c in self.calls])
        self.assertFalse(self.writes())
        with self.assertRaises(SystemExit):
            self.invoke("--pub")
        self.assertFalse(self.calls)

    def test_full_account_host_distribution_and_sha_required_before_sts(self):
        for flag_name, invalid in [("--account", "3748"), ("--account", "000000003749"),
                                   ("--distribution", "../OTHER"), ("--api-host", "https://" + HOST),
                                   ("--api-host", HOST + "/api"), ("--api-host", "local.internal"),
                                   ("--api-host", "edge.cloudfront.net"), ("--api-host", "example.com"),
                                   ("--sha", SHA[:8]), ("--sha", "x" * 40)]:
            with self.subTest(invalid=invalid):
                self.invoke(flag_name, invalid, "--publish", code=1)
                self.assertFalse(self.calls)

    def test_rejects_unsafe_builds_before_aws(self):
        for filename in [".env", "assets/app.js.map", "assets/a%2Fb.js", "assets/.hidden.js", "assets/test.html",
                         "assets/key.pem", "assets/not js.js", "unexpected.css"]:
            with self.subTest(filename=filename):
                path = self.dist / filename
                path.write_text("x")
                self.invoke("--publish", code=1)
                self.assertFalse(self.calls)
                path.unlink()
        (self.dist / "assets/link.js").hardlink_to(self.dist / SCRIPT)
        self.invoke("--publish", code=1)
        self.assertFalse(self.calls)

    def test_symlinked_source_is_rejected(self):
        try:
            (self.dist / "assets/link.js").symlink_to(self.dist / SCRIPT)
        except OSError:
            # Standard Windows accounts may lack SeCreateSymbolicLinkPrivilege.
            link = self.dist / "assets/link.js"
            link.write_text("test")
            original = Path.lstat

            def lstat(path):
                return SimpleNamespace(st_mode=stat.S_IFLNK) if path == link else original(path)

            mock = patch.object(Path, "lstat", lstat)
            mock.start()
            self.addCleanup(mock.stop)
        self.invoke("--publish", code=1)
        self.assertFalse(self.calls)

    def test_index_must_point_to_local_vite_files(self):
        for ref in ("//external.invalid/script.js", "/assets/missing.js", "/assets/../index.js", "javascript:alert(1)"):
            (self.dist / "index.html").write_text(INDEX.replace("/" + SCRIPT, ref))
            self.invoke("--publish", code=1)
            self.assertFalse(self.calls)
        (self.dist / "index.html").write_text("<p>no entry</p>")
        self.invoke("--publish", code=1)
        self.assertFalse(self.calls)

    def test_secret_markers_are_never_disclosed(self):
        for marker in ["sb_secret_" + "fake", "AKIA" + "Z" * 16, "-----BEGIN " + "RSA PRIVATE KEY-----",
                       "aws_secret_access_key=test", "github_pat_" + "a" * 25, 'client_secret="123456789"',
                       "eyJ" + "a" * 15 + "." + "a" * 15 + "." + "a" * 15]:
            (self.dist / SCRIPT).write_text(marker)
            self.assertNotIn(marker, self.invoke("--publish", code=1))
            self.assertFalse(self.calls)

    def test_wrong_aws_targets_block_all_writes(self):
        cases = [
            ("get-caller-identity.Account", "000000013748"),
            ("get-public-access-block.PublicAccessBlockConfiguration.IgnorePublicAcls", False),
            ("get-bucket-ownership-controls.OwnershipControls.Rules", []),
            ("get-bucket-policy-status.PolicyStatus.IsPublic", True),
            ("get-bucket-versioning.Status", "Suspended"),
            ("get-bucket-policy.Policy", self.replies["get-bucket-policy"]["Policy"].replace(ARN, "*")),
            ("get-distribution.Distribution.ARN", ARN.replace(ACCOUNT, "000000013748")),
            ("get-distribution.Distribution.Status", "InProgress"),
            ("get-origin-access-control.OriginAccessControl.OriginAccessControlConfig.SigningBehavior", "never"),
        ]
        cases.extend(("get-distribution.Distribution.DistributionConfig." + field, wrong) for field, wrong in [
            ("Enabled", False), ("Origins.Items.0.DomainName", "other.s3.us-east-1.amazonaws.com"),
            ("Origins.Items.0.OriginAccessControlId", ""), ("Origins.Items.1.DomainName", "other.test"),
            ("Origins.Items.1.CustomOriginConfig.OriginProtocolPolicy", "match-viewer"),
            ("Origins.Items.1.CustomOriginConfig.OriginSslProtocols.Items", ["TLSv1"]),
            ("Origins.Items.1.OriginPath", "/wrong"), ("DefaultCacheBehavior.TargetOriginId", web.API),
            ("DefaultCacheBehavior.FunctionAssociations.Items", []), ("CustomErrorResponses.Quantity", 1),
            ("CacheBehaviors.Items.0.CachePolicyId", web.OPTIMIZED), ("CacheBehaviors.Items.1.PathPattern", "*"),
            ("CacheBehaviors.Items.1.OriginRequestPolicyId", ""), ("CacheBehaviors.Items.1.TargetOriginId", web.WEB),
            ("CacheBehaviors.Items.1.FunctionAssociations.Quantity", 1),
        ])
        for path, wrong in cases:
            with self.subTest(path=path):
                obj = self.replies = responses()
                *parts, key = path.split(".")
                for part in parts:
                    obj = obj[int(part) if part.isdigit() else part]
                obj[key] = wrong
                self.invoke("--publish", code=1)
                self.assertFalse(self.writes())

    def test_uploads_assets_before_index_then_invalidates_and_waits(self):
        (self.dist / "ocr").mkdir()
        for key in web.OCR:
            (self.dist / key).write_bytes(b"ocr")
        log = self.invoke("--publish")
        *uploads, invalidate, wait = self.writes()
        self.assertEqual([flag(c, "--key") for c in uploads], [SCRIPT, "assets/main.css", *sorted(web.OCR), "index.html"])
        self.assertEqual(flag(uploads[0], "--cache-control"), web.IMMUTABLE)
        for cmd in uploads[1:]:
            self.assertEqual(flag(cmd, "--cache-control"), web.NO_CACHE)
        for cmd in uploads[:-1]:
            self.assertEqual(flag(cmd, "--if-none-match"), "*")
        self.assertEqual(flag(uploads[-1], "--if-match"), '"ABC"')
        self.assertEqual(flag(uploads[-1], "--content-type"), "text/html; charset=utf-8")
        self.assertEqual(flag(uploads[0], "--content-type"), "text/javascript; charset=utf-8")
        self.assertEqual(flag(uploads[1], "--content-type"), "text/css; charset=utf-8")
        self.assertEqual(flag(uploads[2], "--content-type"), "application/octet-stream")
        self.assertNotIn("--content-encoding", uploads[2])
        self.assertIn('"previous_version": "old-001"', log)
        self.assertIn('"version": "next-002"', log)
        self.assertEqual(flag(invalidate, "--paths"), "/*")
        self.assertEqual(flag(invalidate, "--distribution-id"), DIST)
        self.assertEqual(wait[2:4], ["wait", "invalidation-completed"])
        self.assertEqual(flag(wait, "--id"), "INVALIDATION123")

    def test_refuses_to_replace_immutable_content_or_unversioned_index(self):
        self.replies["head-object"]["VersionId"] = "null"
        self.invoke("--publish", code=1)
        self.assertFalse(self.writes())
        self.replies = responses()
        self.replies["list-objects-v2"]["Contents"].append({"Key": SCRIPT})
        self.invoke("--publish", code=1)
        self.assertFalse(self.writes())
        existing = web.validate_dist(self.dist)[0]
        self.replies["head-object"].update(ChecksumSHA256=existing.checksum,
                                            CacheControl=existing.cache, ContentType=existing.content_type)
        self.invoke("--publish")
        self.assertNotIn(SCRIPT, [flag(c, "--key") for c in self.writes() if c[2] == "put-object"])

    def test_first_publish_requires_every_object_to_be_absent(self):
        self.replies["list-objects-v2"] = {}
        self.invoke("--publish")
        self.assertFalse(any(c[2] == "head-object" for c in self.calls))
        for command in self.writes()[:-2]:
            self.assertEqual(flag(command, "--if-none-match"), "*")

    def test_version_receipt_is_mandatory(self):
        self.replies["put-object"] = {}
        self.invoke("--publish", code=1)
        self.assertEqual(len(self.writes()), 1)
        self.assertNotEqual(flag(self.calls[-1], "--key"), "index.html")

    def test_failed_upload_stops_before_index_and_failed_wait_is_reported(self):
        for op in ("put-object", "wait"):
            self.fail = op
            log = self.invoke("--publish", code=1)
            self.assertEqual(self.calls[-1][2], op)
            self.assertNotIn('"status": "invalidation-completed"', log)
            if op == "put-object":
                self.assertEqual(len(self.writes()), 1)
                self.assertNotEqual(flag(self.calls[-1], "--key"), "index.html")


if __name__ == "__main__":
    unittest.main()
