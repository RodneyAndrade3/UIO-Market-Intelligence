"""Stage the approved QA build in private S3. Never activate a host or invalidate a CDN."""
import argparse
import base64
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tarfile
from tempfile import TemporaryDirectory

from qa_web_publish import Refused, aws, require, validate_dist, version


def package(dist):
    assets = validate_dist(dist)
    buffer = io.BytesIO()
    # Stable bytes let a retry recover a partial upload without changing the release ID.
    with gzip.GzipFile(fileobj=buffer, mode="wb", mtime=0, compresslevel=6) as stream:
        with tarfile.open(fileobj=stream, mode="w", format=tarfile.PAX_FORMAT) as archive:
            for asset in assets:
                entry = tarfile.TarInfo(asset.key)
                entry.size = len(asset.data)
                archive.addfile(entry, io.BytesIO(asset.data))
    bundle = buffer.getvalue()
    manifest = {
        "version": 1,
        "bundle_sha256": hashlib.sha256(bundle).hexdigest(),
        "files": {a.key: hashlib.sha256(a.data).hexdigest() for a in assets},
    }
    return {"bundle.tar.gz": bundle, "manifest.json": json.dumps(
        manifest, sort_keys=True, separators=(",", ":")).encode()}


def check_private(s3, bucket):
    require(s3("get-bucket-location").get("LocationConstraint", "absent") is None, "Wrong S3 region")
    tags = {t["Key"]: t["Value"] for t in s3("get-bucket-tagging")["TagSet"]}
    expected = {"Project": "UIO-Market-Intelligence", "Environment": "qa",
                "Component": "web-nginx", "ManagedBy": "external"}
    require(expected.items() <= tags.items() and tags.get("Owner", "").strip(), "Wrong QA bucket tags")
    flags = s3("get-public-access-block")["PublicAccessBlockConfiguration"]
    require(all(flags.get(k) is True for k in ("BlockPublicAcls", "IgnorePublicAcls",
                                               "BlockPublicPolicy", "RestrictPublicBuckets")),
            "S3 public access must be blocked")
    require(s3("get-bucket-ownership-controls")["OwnershipControls"]["Rules"]
            == [{"ObjectOwnership": "BucketOwnerEnforced"}], "S3 owner enforcement required")
    require(s3("get-bucket-versioning").get("Status") == "Enabled", "Versioning required")
    rules = s3("get-bucket-encryption")["ServerSideEncryptionConfiguration"]["Rules"]
    require(len(rules) == 1 and rules[0]["ApplyServerSideEncryptionByDefault"]["SSEAlgorithm"] == "AES256",
            "Expected SSE-S3")
    require(s3("get-bucket-policy-status")["PolicyStatus"]["IsPublic"] is False, "Public S3 policy")
    statements = json.loads(s3("get-bucket-policy")["Policy"])["Statement"]
    arn = "arn:aws:s3:::" + bucket
    require(len(statements) == 1, "Unexpected S3 policy")
    deny = statements[0]
    require(deny.get("Effect") == "Deny" and deny.get("Principal") == "*"
            and deny.get("Action") == "s3:*" and set(deny["Resource"]) == {arn, arn + "/*"}
            and deny.get("Condition") == {"Bool": {"aws:SecureTransport": "false"}},
            "TLS-only policy required")


def stage(dist, account, sha, write=False):
    require(re.fullmatch(r"[0-9]{8}3748", account), "Expected QA account")
    require(re.fullmatch(r"[a-f0-9]{40}", sha), "Expected commit SHA")
    files = package(dist)
    release = hashlib.sha256(files["manifest.json"]).hexdigest()
    bucket = f"uio-qa-{account}-web-nginx"
    prefix = f"releases/{sha}/{release}/"

    def s3(op, *args):
        return aws("s3api", op, "--bucket", bucket, "--expected-bucket-owner", account, *args)

    identity = aws("sts", "get-caller-identity")
    require(identity["Account"] == account, "STS account mismatch")
    check_private(s3, bucket)
    receipt = {"commit": sha, "manifest_sha256": release, "prefix": prefix,
               "mode": "stage" if write else "verify", "versions": {}}
    # A manifest is a completion marker. Never replace an existing object, even on a retry.
    found = {o["Key"] for o in s3("list-objects-v2", "--prefix", prefix).get("Contents", [])}
    require(found <= {prefix + name for name in files}, "Unexpected release contents")
    require(not found or prefix + "bundle.tar.gz" in found, "Missing bundle")
    with TemporaryDirectory() as folder:
        for name, data in files.items():
            key = prefix + name
            checksum = base64.b64encode(hashlib.sha256(data).digest()).decode()
            if key in found:
                obj = s3("head-object", "--key", key, "--checksum-mode", "ENABLED")
            elif write:
                path = Path(folder) / name
                path.write_bytes(data)
                obj = s3("put-object", "--key", key, "--body", str(path), "--if-none-match", "*",
                         "--server-side-encryption", "AES256", "--checksum-sha256", checksum,
                         "--content-type", "application/json" if name.endswith(".json") else "application/gzip")
            else:
                continue
            require(obj.get("ChecksumSHA256") == checksum, "S3 checksum mismatch")
            receipt["versions"][name] = version(obj["VersionId"])
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--dist", required=True, type=Path)
    parser.add_argument("--account", required=True)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--stage", action="store_true")
    args = parser.parse_args()
    try:
        print(json.dumps(stage(args.dist, args.account, args.sha, args.stage)))
    except Refused as error:
        sys.exit(str(error))
    except (OSError, ValueError, KeyError, AttributeError, TypeError, subprocess.SubprocessError):
        sys.exit("Invalid build or unexpected AWS response. Check the private release before retrying.")


if __name__ == "__main__":
    main()
