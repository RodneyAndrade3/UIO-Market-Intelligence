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
    return json.loads(result.stdout) if result.stdout.strip() else {}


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


def state_key(layer, stage, topology="eks"):
    if topology == "ec2":
        if stage != "partial":
            raise ValueError("The EC2 runtime currently supports only partial QA.")
        return f"qa/ec2/{layer}/terraform.tfstate"
    return f"qa/partial/{layer}/terraform.tfstate" if stage == "partial" else f"qa/{layer}/terraform.tfstate"


def verify_stage_slot(account, bucket, layer, stage, topology="eks"):
    # Fence both layers: even a different family's retained assets must not be duplicated.
    candidates = {(family, candidate) for family, candidate in
                  (("eks", "partial"), ("eks", "full"), ("ec2", "partial"))
                  if (family, candidate) != (topology, stage)}
    for family, candidate in sorted(candidates):
        for other_layer in (layer, "retained" if layer == "runtime" else "runtime"):
            other = state_key(other_layer, candidate, family)
            found = read_aws("s3api", "list-objects-v2", "--bucket", bucket, "--expected-bucket-owner", account,
                             "--prefix", other)
            if any(item.get("Key") == other for item in found.get("Contents", [])):
                raise ValueError("Another QA stage/topology state already exists. Do not duplicate, migrate or remove its resources; review the existing inventory first.")


def managed_resources(module):
    result = [item for item in module.get("resources", []) if item.get("mode") == "managed"]
    for child in module.get("child_modules", []):
        result.extend(managed_resources(child))
    return result


def verify_stage_state(document, stage, topology=None):
    values = document.get("values", {})
    if managed_resources(values.get("root_module", {})) and values.get("outputs", {}).get("qa_stage", {}).get("value") != stage:
        raise ValueError("Existing state has an absent or different QA stage. No automatic state adoption or migration is allowed.")
    if topology is not None and managed_resources(values.get("root_module", {})) and values.get("outputs", {}).get("qa_topology", {}).get("value") != topology:
        raise ValueError("Existing state has an absent or different runtime topology. No automatic state adoption is allowed.")


def verify_release_update_state(document, host_ami):
    values = document.get("values", {})
    hosts = {
        resource["address"]: resource["values"].get("ami")
        for resource in managed_resources(values.get("root_module", {}))
        if resource["type"] == "aws_instance"
    }
    expected_hosts = {
        f'aws_instance.application["{owner}"]': host_ami
        for owner in ("accounts-access", "studies")
    }
    if (not isinstance(host_ami, str) or not re.fullmatch(r"ami-[0-9a-f]{17}", host_ami)
            or hosts != expected_hosts
            or values.get("outputs", {}).get("application_release_enabled", {}).get("value") is not True):
        raise ValueError("An application update requires the two existing QA owner hosts on the accepted AMI and an enabled release.")


def verify_plan(document, stage, retirement=False, topology="eks", layer="runtime"):
    for item in document.get("resource_changes", []):
        change = item.get("change", {})
        if item.get("previous_address") or change.get("importing") or (not retirement and "delete" in change.get("actions", [])):
            raise ValueError("Creation/stage plans must not delete, replace, move or import existing resources.")
    if stage == "partial":
        for item in managed_resources(document.get("planned_values", {}).get("root_module", {})):
            tags = item.get("values", {}).get("tags_all") or item.get("values", {}).get("tags") or {}
            if item["type"].startswith(("aws_ecs_", "aws_msk_", "aws_mq_")) or tags.get("Service") in ("automation", "n8n", "automation-adapter", "kafka", "rabbitmq"):
                raise ValueError("Partial QA includes an exclusive automation/broker resource.")
    if topology == "ec2" and layer == "runtime":
        resources = managed_resources(document.get("planned_values", {}).get("root_module", {}))
        if any(item["type"].startswith(("aws_eks_", "aws_ecs_", "aws_autoscaling_")) or item["type"] == "aws_launch_template" for item in resources):
            raise ValueError("The two-host EC2 plan must not include Kubernetes, ECS or extra autoscaled hosts.")
        if not retirement:
            hosts = [item.get("values", {}) for item in resources if item["type"] == "aws_instance"]
            if len(hosts) != 2 or {host.get("tags", {}).get("Service") for host in hosts} != {"accounts-access", "studies"} or any(host.get("associate_public_ip_address") is not False for host in hosts):
                raise ValueError("The EC2 runtime must contain exactly one private instance per application owner.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("layer", choices=["runtime", "retained"])
    parser.add_argument("variables", type=Path, help="Private, reviewed .tfvars file")
    parser.add_argument("--retirement", action="store_true", help="Plan temporary runtime removal")
    parser.add_argument("--stage", choices=["partial", "full"], default="full", help="Explicit stage; never rebind another stage's state")
    parser.add_argument("--topology", choices=["ec2", "eks"], help="Partial defaults to the two-host EC2 runtime; full uses the existing EKS root")
    parser.add_argument("--release-update", action="store_true", help="Plan a release on the existing partial EC2 owner hosts")
    args = parser.parse_args()
    topology = args.topology or ("ec2" if args.stage == "partial" else "eks")
    if topology == "ec2" and args.stage != "partial":
        parser.error("EC2 supports partial QA only; later messaging requires a separate reviewed extension.")
    if args.retirement and args.layer != "runtime":
        parser.error("Retirement plans are restricted to the runtime state.")
    if args.release_update and (args.layer, args.stage, topology, args.retirement) != ("runtime", "partial", "ec2", False):
        parser.error("Application updates require the existing partial EC2 runtime.")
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
    verify_stage_slot(account, bucket, args.layer, args.stage, topology)
    directory = ROOT / (args.layer + "-ec2" if topology == "ec2" else args.layer)
    terraform = ["terraform", f"-chdir={directory}"]
    subprocess.run([*terraform, "init", "-reconfigure", "-input=false", "-lockfile=readonly",
                    f"-backend-config=bucket={bucket}", f"-backend-config=kms_key_id={key}",
                    f"-backend-config=key={state_key(args.layer, args.stage, topology)}",
                    f'-backend-config=allowed_account_ids=["{account}"]'], check=True)
    state = subprocess.run([*terraform, "show", "-json"], capture_output=True, text=True, check=True)
    state_document = json.loads(state.stdout)
    verify_stage_state(state_document, args.stage, topology if topology == "ec2" or args.layer == "retained" else None)
    if args.release_update:
        host_ami = json.loads(variables.read_text(encoding="utf-8")).get("host_ami")
        verify_release_update_state(state_document, host_ami)
    # Store plans below the ignored Terraform directory. Saved plans can contain secrets.
    plan = [*terraform, "plan", "-input=false", "-lock-timeout=30s", f"-var-file={variables}",
            "-var=environment=qa", f"-var=expected_account_id={account}", f"-var=qa_stage={args.stage}"]
    if args.layer == "runtime" and topology == "ec2":
        plan.append(f"-var=reviewed_application_update={str(args.release_update).lower()}")
    if args.layer == "retained":
        plan.append(f"-var=qa_topology={topology}")
    if args.retirement:
        plan.append("-destroy")
    dest = ".terraform/retirement.tfplan" if args.retirement else ".terraform/creation.tfplan"
    subprocess.run([*plan, f"-out={dest}"], check=True)
    rendered = subprocess.run([*terraform, "show", "-json", dest], capture_output=True, text=True, check=True)
    verify_plan(json.loads(rendered.stdout), args.stage, args.retirement, topology, args.layer)


if __name__ == "__main__":
    try:
        main()
    except (KeyError, OSError, ValueError) as exc:
        sys.exit(str(exc))
    except subprocess.CalledProcessError as exc:
        sys.exit(exc.returncode)
