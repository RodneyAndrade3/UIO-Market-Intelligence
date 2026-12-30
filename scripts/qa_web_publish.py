"""Verify a QA Vite build and its live AWS targets. Writes require --publish.

Keep the JSON version receipts even after an interrupted run. To roll back,
republish the verified previous build, or restore previous_version for changed
mutable keys from S3 as new versions, with index.html last. Check that no later
deployment superseded these versions first. Retain new assets, invalidate /*
and wait for completion. A failed invalidation does not undo an S3 write.
"""

import argparse
import base64
from dataclasses import dataclass
import hashlib
from html.parser import HTMLParser
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
from tempfile import TemporaryDirectory


REGION = "us-east-1"
WEB = "uio-qa-web"
API = "uio-qa-ms01"
DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad"
OPTIMIZED = "658327ea-f89d-4fab-a63d-7e88639e58f6"
EXCEPT_HOST = "b689b0a8-53d0-40ab-baf2-68738e2966ac"
OCR = {"ocr/worker.min.js", "ocr/tesseract-core-lstm.wasm.js", "ocr/spa.traineddata.gz"}
TYPES = {
    ".html": "text/html; charset=utf-8", ".css": "text/css; charset=utf-8",
    ".js": "text/javascript; charset=utf-8", ".png": "image/png", ".svg": "image/svg+xml",
    ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".webp": "image/webp", ".woff2": "font/woff2",
    ".wasm": "application/wasm", ".gz": "application/octet-stream",
}
SECRET = re.compile(
    rb"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|(?<![A-Za-z0-9])(?:AKIA|ASIA)[A-Z0-9]{16}(?![A-Za-z0-9])|sb_secret_[\w-]+"
    rb"|gh[pousr]_[a-zA-Z0-9]{20,}|github_pat_[\w]{20,}|eyJ[\w-]{10,}\.[\w-]{10,}\.[\w-]{8,}"
    rb"|(?i:aws_secret_access_key|supabase_service_role_key|x-amz-signature=|postgres(?:ql)?://[^/\s]+:[^/\s]+@)"
    rb'|(?i:(?:client_secret|service_role_key|secret_access_key|password)["\x27]?\s*[:=]\s*["\x27][^"\x27\s]{8,}["\x27])'
)
NO_CACHE = "no-store, max-age=0"
IMMUTABLE = "public, max-age=31536000, immutable"


class Refused(Exception):
    """A fixed, non-sensitive diagnostic safe to log in CI."""


def require(condition, reason):
    if not condition:
        raise Refused(reason)


@dataclass(frozen=True)
class Asset:
    key: str
    data: bytes
    content_type: str
    cache: str

    @property
    def checksum(self):
        return base64.b64encode(hashlib.sha256(self.data).digest()).decode("ascii")


class Index(HTMLParser):
    def __init__(self, keys):
        super().__init__()
        self.keys = keys
        self.module = False

    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        require(len(values) == len(attrs) and tag not in {"base", "iframe", "object", "embed"}
                and not any(k.startswith("on") or k == "srcset" for k in values)
                and (values.get("http-equiv") or "").lower() != "refresh", "Unexpected index markup")
        for name in ("src", "href"):
            if name in values:
                url = values[name] or ""
                require(url.startswith("/assets/") and url[1:] in self.keys, "Missing or unsafe index asset")
        if tag == "script":
            require(values.get("type") == "module" and (values.get("src") or "").endswith(".js"),
                    "Expected a Vite module in index.html")
            self.module = True


def validate_dist(root):
    """Snapshot validated bytes so changes to the original tree cannot affect a later upload."""
    root = Path(root).absolute()
    for parent in (root, *root.parents):
        require(not parent.is_symlink() and not getattr(parent, "is_junction", lambda: False)(),
                "Linked build path")
    require(root.is_dir(), "Missing build directory")
    assets = {}
    pending = [root]
    size = 0
    while pending:
        for path in pending.pop().iterdir():
            key = path.relative_to(root).as_posix()
            info = path.lstat()
            require(not getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT,
                    "Linked build entry")
            if stat.S_ISDIR(info.st_mode):
                require(key in {"assets", "ocr"}, "Unexpected build directory")
                pending.append(path)
                continue
            require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, "Only regular unlinked files allowed")
            require(key in OCR or key == "index.html" or (
                re.fullmatch(r"assets/[a-zA-Z0-9_-]{1,180}\.[a-z0-9]+", key)
                and path.suffix in TYPES and path.suffix not in {".html", ".gz"}), "Unexpected file in build")
            size += info.st_size
            require(0 < info.st_size and size <= 64 * 1024 * 1024 and len(assets) < 500, "Invalid build size")
            data = path.read_bytes()
            require(len(data) == info.st_size and not SECRET.search(data) and not SECRET.search(key.encode()),
                    "Build changed or contains possible credentials")
            if path.suffix in {".js", ".css", ".svg", ".html"}:
                require("\0" not in data.decode("utf-8"), "Invalid text asset")
            hashed = key.startswith("assets/") and re.search(r"-[A-Za-z0-9_-]{8}$", path.stem)
            assets[key] = Asset(key, data, TYPES[path.suffix], IMMUTABLE if hashed else NO_CACHE)
    require("index.html" in assets and (not OCR.intersection(assets) or OCR.issubset(assets)),
            "Missing index or incomplete OCR bundle")
    parser = Index(assets)
    parser.feed(assets["index.html"].data.decode("utf-8"))
    parser.close()
    require(parser.module, "Missing Vite module")
    return sorted(assets.values(), key=lambda item: (item.key == "index.html", item.key))


def aws(service, operation, *args):
    command = ["aws", service, operation, *args, "--output", "json", "--region", REGION, "--no-cli-pager"]
    env = dict(os.environ, AWS_IGNORE_CONFIGURED_ENDPOINT_URLS="true", AWS_EC2_METADATA_DISABLED="true",
               AWS_CLI_AUTO_PROMPT="off")
    result = subprocess.run(command, capture_output=True, timeout=750 if operation == "wait" else 120, env=env)
    require(result.returncode == 0, f"AWS {service} {operation} failed")
    if operation == "wait":
        return {}
    return json.loads(result.stdout)


def check_bucket(s3, bucket, arn):
    flags = s3("get-public-access-block")["PublicAccessBlockConfiguration"]
    require(all(flags.get(k) is True for k in ("BlockPublicAcls", "IgnorePublicAcls", "BlockPublicPolicy",
                                              "RestrictPublicBuckets")), "S3 public access block required")
    require(s3("get-bucket-ownership-controls")["OwnershipControls"]["Rules"]
            == [{"ObjectOwnership": "BucketOwnerEnforced"}], "S3 owner enforcement required")
    require(s3("get-bucket-versioning").get("Status") == "Enabled", "S3 versioning required")
    require(s3("get-bucket-policy-status")["PolicyStatus"]["IsPublic"] is False, "Public bucket policy")
    policy = json.loads(s3("get-bucket-policy")["Policy"])
    grants = [s for s in policy["Statement"] if s["Effect"] == "Allow"]
    require(len(grants) == 1, "Unexpected S3 grants")
    grant = grants[0]
    require(grant["Principal"] == {"Service": "cloudfront.amazonaws.com"}
            and grant["Action"] == "s3:GetObject" and grant["Resource"] == f"arn:aws:s3:::{bucket}/*"
            and grant["Condition"]["StringEquals"].get("AWS:SourceArn") == arn,
            "S3 read access must be scoped to the expected distribution")


def check_distribution(account, distribution, host, bucket, arn):
    live = aws("cloudfront", "get-distribution", "--id", distribution)["Distribution"]
    config = live["DistributionConfig"]
    require(live["Id"] == distribution and live["ARN"] == arn and live["Status"] == "Deployed"
            and config["Enabled"] is True and config["DefaultRootObject"] == "index.html"
            and not config.get("Staging") and not config.get("ContinuousDeploymentPolicyId")
            and config["CustomErrorResponses"]["Quantity"] == config["Aliases"]["Quantity"] == 0,
            "Unexpected QA distribution or deployment state")
    origins = config["Origins"]["Items"]
    require(len(origins) == 2 and {o["Id"] for o in origins} == {WEB, API}
            and all(not o.get("OriginPath") and not o.get("CustomHeaders", {}).get("Quantity") for o in origins),
            "Unexpected CloudFront origins")
    web, api = (next(o for o in origins if o["Id"] == target) for target in (WEB, API))
    control = web["OriginAccessControlId"]
    require(web["DomainName"] == f"{bucket}.s3.{REGION}.amazonaws.com"
            and web["S3OriginConfig"]["OriginAccessIdentity"] == ""
            and re.fullmatch("[A-Z0-9]+", control), "Unexpected S3 origin")
    oac = aws("cloudfront", "get-origin-access-control", "--id", control)["OriginAccessControl"]
    signing = oac["OriginAccessControlConfig"]
    require(oac["Id"] == control and signing["Name"] == WEB and signing["OriginAccessControlOriginType"] == "s3"
            and signing["SigningBehavior"] == "always" and signing["SigningProtocol"] == "sigv4",
            "Expected always-signed S3 OAC")
    custom = api["CustomOriginConfig"]
    require(api["DomainName"] == host and not api.get("OriginAccessControlId")
            and custom["HTTPSPort"] == 443 and custom["OriginProtocolPolicy"] == "https-only"
            and custom["OriginSslProtocols"]["Items"] == ["TLSv1.2"], "Unexpected MS-01 HTTPS origin")
    default = config["DefaultCacheBehavior"]
    require(default["TargetOriginId"] == WEB and default["ViewerProtocolPolicy"] == "redirect-to-https"
            and default["CachePolicyId"] == OPTIMIZED and set(default["AllowedMethods"]["Items"]) == {"GET", "HEAD"}
            and default["LambdaFunctionAssociations"]["Quantity"] == 0
            and default["FunctionAssociations"]["Items"] == [{
                "EventType": "viewer-request", "FunctionARN": f"arn:aws:cloudfront::{account}:function/uio-qa-web-spa"
            }], "Unexpected web behavior")
    routes = config["CacheBehaviors"]["Items"]
    require(len(routes) == 2 and {b["PathPattern"].removeprefix("/") for b in routes} == {"api", "api/*"},
            "Unexpected API routes")
    for route in routes:
        require(route["TargetOriginId"] == API and route["ViewerProtocolPolicy"] == "https-only"
                and route["CachePolicyId"] == DISABLED and route["OriginRequestPolicyId"] == EXCEPT_HOST
                and set(route["AllowedMethods"]["Items"]) == {"GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE"}
                and route["FunctionAssociations"]["Quantity"] == route["LambdaFunctionAssociations"]["Quantity"] == 0,
                "MS-01 must use HTTPS, forward authorization and disable caching")


def version(value):
    require(value != "null" and re.fullmatch(r"[A-Za-z0-9._/+=-]{1,1024}", value), "Missing S3 version ID")
    return value


def plan(s3, assets):
    existing = {item["Key"] for item in s3("list-objects-v2").get("Contents", [])}
    changes = []
    for asset in assets:
        if asset.key not in existing:
            changes.append((asset, None, ["--if-none-match", "*"]))
            continue
        current = s3("head-object", "--key", asset.key, "--checksum-mode", "ENABLED")
        previous = version(current["VersionId"])
        same = current.get("ChecksumSHA256") == asset.checksum
        require(same or asset.cache != IMMUTABLE, "Immutable asset collision or unverifiable checksum")
        if (same and current.get("ContentType") == asset.content_type and current.get("CacheControl") == asset.cache
                and not current.get("ContentEncoding") and asset.key != "index.html"):
            continue
        changes.append((asset, previous, ["--if-match", current["ETag"]]))
    return changes


def deploy(args):
    require(re.fullmatch(r"[0-9]{8}3748", args.account), "Expected the full QA account")
    require(re.fullmatch(r"[A-Z0-9]{8,32}", args.distribution), "Invalid distribution ID")
    require(re.fullmatch(r"[0-9a-f]{40}", args.sha), "Expected a full commit SHA")
    require(len(args.api_host) <= 253 and re.fullmatch(
        r"(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}", args.api_host)
        and not re.search(r"(^|\.)(internal|local|localdomain|localhost|invalid|test|example|example\.(com|org|net)"
                          r"|cloudfront\.net|amazonaws\.com)$", args.api_host), "Expected the public MS-01 hostname")
    assets = validate_dist(args.dist)
    bucket = f"uio-qa-{args.account}-web"
    arn = f"arn:aws:cloudfront::{args.account}:distribution/{args.distribution}"

    def s3(operation, *options):
        return aws("s3api", operation, "--bucket", bucket, "--expected-bucket-owner", args.account, *options)

    require(aws("sts", "get-caller-identity")["Account"] == args.account, "STS account mismatch")
    check_bucket(s3, bucket, arn)
    check_distribution(args.account, args.distribution, args.api_host, bucket, arn)
    changes = plan(s3, assets)
    print(json.dumps({"mode": "publish" if args.publish else "validate", "sha": args.sha,
                      "files": len(assets), "writes": len(changes)}), flush=True)
    if not args.publish:
        return
    with TemporaryDirectory() as directory:
        body = Path(directory) / "upload"
        for asset, previous, condition in changes:
            body.write_bytes(asset.data)
            print(json.dumps({"key": asset.key, "previous_version": previous}), flush=True)
            response = s3("put-object", "--key", asset.key, "--body", str(body), "--content-type", asset.content_type,
                          "--cache-control", asset.cache, "--metadata", f"commit={args.sha}",
                          "--checksum-sha256", asset.checksum, *condition)
            print(json.dumps({"key": asset.key, "version": version(response["VersionId"])}), flush=True)
    result = aws("cloudfront", "create-invalidation", "--distribution-id", args.distribution, "--paths", "/*")
    invalidation = result["Invalidation"]["Id"]
    require(re.fullmatch(r"[A-Za-z0-9_-]+", invalidation), "Invalid CloudFront invalidation ID")
    aws("cloudfront", "wait", "invalidation-completed", "--distribution-id", args.distribution, "--id", invalidation)
    print(json.dumps({"sha": args.sha, "status": "invalidation-completed"}))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--dist", required=True, type=Path)
    for arg in ("account", "distribution", "api-host", "sha"):
        parser.add_argument("--" + arg, required=True)
    parser.add_argument("--publish", action="store_true", help="Upload assets and index, then invalidate CloudFront")
    args = parser.parse_args(argv)
    try:
        deploy(args)
    except Refused as error:
        print(str(error), file=sys.stderr)
        return 1
    except (OSError, ValueError, KeyError, AttributeError, TypeError, subprocess.SubprocessError):
        print("Invalid build, unexpected AWS response or AWS CLI unavailable. Check any S3 version receipts.",
              file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
