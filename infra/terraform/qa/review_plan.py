"""Prepare an account-bound local plan for review. No execution or state migration."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parent
REGION = "us-east-1"
PROFILE = "default"


def read_aws(service, operation, *args):
    command = ["aws", service, operation, *args, "--profile", PROFILE, "--region", REGION,
               "--output", "json", "--no-cli-pager", "--cli-connect-timeout", "6", "--cli-read-timeout", "15"]
    result = subprocess.run(command, capture_output=True, text=True, check=False)
    if result.returncode:
        code = re.search(r"\(([A-Za-z0-9.]+)\)", result.stderr)
        raise ValueError(f"{operation} failed ({code[1] if code else 'CLI error'}).")
    return json.loads(result.stdout)


def verify_target(account, bucket):
    if not re.fullmatch(r"[0-9]{12}", account):
        raise ValueError("Set the private approved QA account ID.")
    identity = read_aws("sts", "get-caller-identity")
    if identity["Account"] != account or not identity["Arn"].startswith(
        f"arn:aws:sts::{account}:assumed-role/voclabs/"
    ):
        raise ValueError("Profile identity differs from the approved QA lab role.")
    args = ["--bucket", bucket, "--expected-bucket-owner", account]
    location = read_aws("s3api", "get-bucket-location", *args)["LocationConstraint"]
    tags = {item["Key"]: item["Value"] for item in read_aws("s3api", "get-bucket-tagging", *args)["TagSet"]}
    if location is not None or any(tags.get(key) != value for key, value in {
        "Project": "UIO-Market-Intelligence", "Environment": "qa", "Service": "terraform-state"
    }.items()):
        raise ValueError("State bucket location or QA ownership tags do not match.")
    if read_aws("s3api", "get-bucket-versioning", *args).get("Status") != "Enabled":
        raise ValueError("State bucket versioning must be enabled.")
    block = read_aws("s3api", "get-public-access-block", *args)["PublicAccessBlockConfiguration"]
    if not all(block.get(key) for key in ("BlockPublicAcls", "IgnorePublicAcls",
                                          "BlockPublicPolicy", "RestrictPublicBuckets")):
        raise ValueError("State bucket public access protection is incomplete.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("layer", choices=["runtime", "retained"])
    parser.add_argument("variables", type=Path, help="Private, reviewed .tfvars file")
    parser.add_argument("--retirement", action="store_true", help="Plan temporary runtime removal")
    args = parser.parse_args()
    if args.retirement and args.layer != "runtime":
        parser.error("Retirement plans are restricted to the runtime state.")
    if any(name.startswith("TF_CLI_ARGS") for name in os.environ) or os.environ.get("TF_WORKSPACE", "default") != "default":
        parser.error("Use the default workspace and explicit CLI arguments.")
    if any(os.environ.get(name) for name in (
        "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN", "AWS_ROLE_ARN",
        "AWS_WEB_IDENTITY_TOKEN_FILE", "AWS_PROFILE_OVERRIDE", "TF_DATA_DIR",
    )):
        parser.error("Use the local named profile without credential or state-directory overrides.")
    variables = args.variables.resolve(strict=True)
    if not variables.is_file():
        parser.error("Private variables must be a file.")
    account = os.environ["UIO_QA_ACCOUNT_ID"]
    bucket = os.environ["UIO_QA_STATE_BUCKET"]
    key = os.environ["UIO_QA_STATE_KEY_ARN"]
    if not key.startswith(f"arn:aws:kms:{REGION}:{account}:key/"):
        parser.error("State encryption key must belong to the approved QA target.")
    os.environ.update(AWS_IGNORE_CONFIGURED_ENDPOINT_URLS="true", AWS_EC2_METADATA_DISABLED="true",
                      AWS_PROFILE=PROFILE, AWS_REGION=REGION, TF_WORKSPACE="default")
    verify_target(account, bucket)
    directory = ROOT / args.layer
    terraform = ["terraform", f"-chdir={directory}"]
    subprocess.run([*terraform, "init", "-reconfigure", "-input=false", "-lockfile=readonly",
                    f"-backend-config=bucket={bucket}", f"-backend-config=kms_key_id={key}",
                    f'-backend-config=allowed_account_ids=["{account}"]'], check=True)
    # Store plans below the ignored Terraform directory. Saved plans can contain secrets.
    plan = [*terraform, "plan", "-input=false", "-lock-timeout=30s", f"-var-file={variables}",
            "-var=environment=qa", f"-var=expected_account_id={account}"]
    if args.retirement:
        plan.append("-destroy")
    dest = ".terraform/retirement.tfplan" if args.retirement else ".terraform/creation.tfplan"
    subprocess.run([*plan, f"-out={dest}"], check=True)


if __name__ == "__main__":
    try:
        main()
    except (KeyError, OSError, ValueError) as exc:
        sys.exit(str(exc))
    except subprocess.CalledProcessError as exc:
        sys.exit(exc.returncode)
