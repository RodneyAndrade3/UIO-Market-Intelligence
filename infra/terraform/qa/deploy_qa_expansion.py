"""Release tested images to the two separately provisioned QA owners."""

import argparse
import base64
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time

from deploy_qa import OWNERS as BASE_OWNERS, host_probe, verify_artifact, verify_registry_artifact
from qa_four_acceptance import BASELINE
from qa_release_gate import require_approved_head
from review_plan import REGION, read_aws

EXPANSION_OWNERS = ("geography-competition", "sources-evidence")
APPROVED_KEY = "qa/ec2/expansion/approved-runtime.json"
ACCEPTED_KEY = "qa/ec2/expansion/accepted-runtime.json"
DIGEST = r"sha256:[a-f0-9]{64}"
INSTANCE = r"i-[a-f0-9]{17}"
VERSION = r"[a-zA-Z0-9-]{32,64}"
QA_ACCOUNT = r"[0-9]{8}3748"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def get_object(bucket, key, account, folder):
    path = folder / "read.json"
    meta = read_aws("s3api", "get-object", "--bucket", bucket, "--key", key,
                    "--expected-bucket-owner", account, str(path))
    return json.loads(path.read_text(encoding="utf-8")), meta["ETag"]


def validate_manifest(manifest, account, domain, *, expected_owners=EXPANSION_OWNERS):
    require(re.fullmatch(QA_ACCOUNT, account)
            and manifest["environment"] == "qa" and manifest["expected_account_id"] == account
            and manifest["aws_region"] == REGION
            and re.fullmatch(rf"arn:aws:kms:{REGION}:{account}:key/[a-f0-9-]{{36}}",
                             manifest["data_key_arn"])
            and set(manifest["owners"]) == set(expected_owners),
            "The approved expansion manifest differs from the QA target.")
    owners = manifest["owners"]
    require(len({item["instance_id"] for item in owners.values()}) == len(owners),
            "Expansion owners must have separate hosts.")
    for owner, spec in owners.items():
        require(spec["private_dns"].removesuffix(".") == f"{owner}.{domain}"
                and re.fullmatch(INSTANCE, spec["instance_id"])
                and spec["ecr_repository_name"] == f"uio/qa/{owner}"
                and spec["ssm_release_document"] == f"uio-qa-{owner}-release"
                and re.fullmatch(r"[1-9][0-9]*", str(spec["ssm_release_document_version"]))
                and re.fullmatch(r"[a-f0-9]{64}", spec["ssm_release_document_hash"])
                and re.fullmatch(rf"arn:aws:secretsmanager:{REGION}:{account}:secret:uio/qa/{owner}-[A-Za-z0-9_-]+",
                                 spec["runtime_secret_arn"])
                and re.fullmatch(VERSION, spec["bundle_version"]),
                "An approved expansion owner has invalid private references.")
    return owners


def reviewed_baseline_source(approved, current_sha):
    baseline_sha = approved.get("baseline_source_commit", current_sha)
    require(isinstance(baseline_sha, str) and re.fullmatch(r"[0-9a-f]{40}", baseline_sha),
            "The approved inventory must specify a full baseline release commit.")
    if baseline_sha != current_sha:
        check = subprocess.run(["git", "merge-base", "--is-ancestor", baseline_sha, current_sha],
                               capture_output=True, check=False, timeout=10)
        require(check.returncode == 0, "The approved baseline release is outside the current QA history.")
    return baseline_sha


def verify_baseline(baseline, archived, account):
    # Initial gateway setup reconciles this one field in the live manifest.
    # Owner images, bundle versions, network and every other setting must match.
    require(baseline == {**archived, "enable_qa_four_service_gateway": True}
            and baseline["environment"] == "qa" and baseline["expected_account_id"] == account
            and baseline["qa_stage"] == "partial" and baseline["iam_mode"] == "academy"
            and baseline.get("enable_application_release") is True
            and baseline.get("enable_qa_four_service_gateway") is True
            and set(baseline["app_digests"]) == set(BASE_OWNERS)
            and all(re.fullmatch(DIGEST, digest) for digest in baseline["app_digests"].values()),
            "The accepted QA baseline must match the approved release with only the gateway enabled.")


def find_host(owner, account):
    response = read_aws("ec2", "describe-instances", "--filters", f"Name=tag:Service,Values={owner}",
                        "Name=tag:Project,Values=UIO-Market-Intelligence", "Name=tag:Environment,Values=qa",
                        "Name=instance-state-name,Values=running")
    matches = [instance for item in response["Reservations"] if item["OwnerId"] == account
               for instance in item["Instances"]]
    require(len(matches) == 1 and not matches[0].get("PublicIpAddress")
            and re.fullmatch(INSTANCE, matches[0].get("InstanceId", "")),
            "A running, private QA EC2 host could not be bound to its owner.")
    return matches[0]["InstanceId"]


def verify_existing_owner(owner, spec, account):
    require(find_host(owner, account) == spec["instance_id"], "Expansion host differs from the approved instance.")
    agent = read_aws("ssm", "describe-instance-information", "--filters",
                     "Key=InstanceIds,Values=" + spec["instance_id"])["InstanceInformationList"]
    require(len(agent) == 1 and agent[0]["InstanceId"] == spec["instance_id"] and agent[0]["PingStatus"] == "Online",
            "The approved owner is not reachable through Systems Manager.")
    version = agent[0]["AgentVersion"]
    require(re.fullmatch(r"[0-9]+(?:\.[0-9]+){3}", version)
            and tuple(map(int, version.split("."))) >= (3, 3, 2746, 0),
            "The approved owner needs a Systems Manager agent with parameter isolation.")
    repo = read_aws("ecr", "describe-repositories", "--registry-id", account,
                    "--repository-names", spec["ecr_repository_name"])["repositories"]
    require(len(repo) == 1 and repo[0]["registryId"] == account and repo[0]["imageTagMutability"] == "IMMUTABLE",
            "The approved immutable expansion repository is missing.")
    document = read_aws("ssm", "describe-document", "--name", spec["ssm_release_document"],
                        "--document-version", str(spec["ssm_release_document_version"]))["Document"]
    require(document["Owner"] == account and document["Status"] == "Active"
            and document["DocumentType"] == "Command" and document["HashType"] == "Sha256"
            and document["DocumentVersion"] == str(spec["ssm_release_document_version"])
            and document["Hash"] == spec["ssm_release_document_hash"]
            and {parameter["Name"] for parameter in document["Parameters"]} == {"ImageDigest", "BundleVersion"},
            "The existing release document differs from the reviewed version.")
    secret = read_aws("secretsmanager", "describe-secret", "--secret-id", spec["runtime_secret_arn"])
    require(secret["ARN"] == spec["runtime_secret_arn"] and not secret.get("DeletedDate")
            and spec["bundle_version"] in secret["VersionIdsToStages"],
            "The reviewed pinned owner bundle is unavailable.")


def wait_for_commands(commands, timeout):
    deadline = time.monotonic() + timeout
    pending = dict(commands)
    while pending and time.monotonic() < deadline:
        for instance, command_id in list(pending.items()):
            try:
                invocation = read_aws("ssm", "get-command-invocation", "--instance-id", instance,
                                      "--command-id", command_id)
            except ValueError as error:
                if "InvocationDoesNotExist" in str(error):
                    continue
                raise
            state = invocation["Status"]
            if state in ("Pending", "InProgress", "Delayed"):
                continue
            require(state == "Success" and invocation["ResponseCode"] == 0, "A QA owner command failed.")
            pending.pop(instance)
        if pending:
            time.sleep(3)
    require(not pending, "A QA owner command timed out.")


def send_release(spec, digest, current_sha):
    current_sha()
    command = read_aws("ssm", "send-command", "--instance-ids", spec["instance_id"],
                       "--document-name", spec["ssm_release_document"],
                       "--document-version", str(spec["ssm_release_document_version"]),
                       "--document-hash", spec["ssm_release_document_hash"], "--document-hash-type", "Sha256",
                       "--parameters", json.dumps({"ImageDigest": [digest], "BundleVersion": [spec["bundle_version"]]}),
                       "--comment", "Release a verified digest to an approved QA owner", "--timeout-seconds", "120")
    return command["Command"]["CommandId"]


def verify_running(registry, hosts, digests, baseline, gateway_env, current_sha, *, owner_env=None):
    commands = {}
    for owner, instance in hosts.items():
        current_sha()
        source = host_probe(owner, f"{registry}/uio/qa/{owner}@{digests[owner]}",
                            studies_delivery=baseline.get("enable_studies_broker_delivery", False),
                            accounts_callback=baseline.get("enable_qa_notification_callback", False),
                            gateway_environment=gateway_env if owner == "accounts-access" else (owner_env or {}).get(owner, ()))
        encoded = base64.b64encode(source.encode()).decode()
        command = read_aws("ssm", "send-command", "--instance-ids", instance,
                           "--document-name", "AWS-RunShellScript", "--timeout-seconds", "60",
                           "--comment", "Read-only QA image and database readiness check",
                           "--parameters", json.dumps({"commands": [
                               f"""python3 -c "import base64; exec(base64.b64decode('{encoded}'))" """
                           ]}))
        commands[instance] = command["Command"]["CommandId"]
    wait_for_commands(commands, 90)


def docker(*args, payload=None):
    return subprocess.run(["docker", *args], input=payload, capture_output=True, check=True, timeout=240).stdout


def publish_image(owner, expected, archive, registry, sha, auth, current_sha):
    repository = f"uio/qa/{owner}"
    tag = f"{registry}/{repository}:{sha}"
    docker("load", "--input", str(archive))
    require(json.loads(docker("image", "inspect", f"uio/{owner}:ci"))[0]["Id"] == expected,
            "The loaded expansion image differs from the tested artifact.")
    try:
        image = read_aws("ecr", "describe-images", "--repository-name", repository, "--image-ids", "imageTag=" + sha)
    except ValueError as error:
        if "ImageNotFoundException" not in str(error):
            raise
        current_sha()
        docker("tag", f"uio/{owner}:ci", tag)
        docker("--config", str(auth), "push", tag)
        image = read_aws("ecr", "describe-images", "--repository-name", repository, "--image-ids", "imageTag=" + sha)
    digest = image["imageDetails"][0]["imageDigest"]
    require(re.fullmatch(DIGEST, digest), "The registry returned an invalid manifest digest.")

    def manifest(target):
        return read_aws("ecr", "batch-get-image", "--repository-name", repository, "--image-ids", "imageDigest=" + target)

    verify_registry_artifact(manifest(digest), digest, expected, manifest)
    return digest


def run(env, artifacts, private, report):
    report["stage"] = "approved_commit"
    def current_sha():
        return require_approved_head(env)

    sha = current_sha()
    report["source_commit"] = sha
    report["stage"] = "existing_qa_inventory"
    account, bucket, release_key = (env[key] for key in
        ("UIO_QA_ACCOUNT_ID", "UIO_QA_RELEASE_BUCKET", "UIO_QA_RELEASE_MANIFEST_KEY"))
    require(re.fullmatch(QA_ACCOUNT, account) and re.fullmatch(r"uio-qa-recovery-[a-z0-9-]+", bucket)
            and release_key == BASELINE, "The approved QA account or encrypted release location is invalid.")
    identity = read_aws("sts", "get-caller-identity")
    require(identity["Account"] == account and identity["Arn"].startswith(f"arn:aws:sts::{account}:assumed-role/voclabs/"),
            "Academy credentials belong to a different account or role.")
    baseline, baseline_etag = get_object(bucket, release_key, account, private)
    approved, approved_etag = get_object(bucket, APPROVED_KEY, account, private)
    baseline_sha = reviewed_baseline_source(approved, sha)
    archived, _ = get_object(bucket, f"qa/ec2/releases/{baseline_sha}.json", account, private)
    verify_baseline(baseline, archived, account)
    report["baseline_source_commit"] = baseline_sha
    domain = baseline["private_domain"]
    owners = validate_manifest(approved, account, domain)
    require(approved["data_key_arn"] == baseline["data_key_arn"], "The expansion manifest uses a different QA release key.")
    for owner, spec in owners.items():
        verify_existing_owner(owner, spec, account)
    try:
        previous, previous_etag = get_object(bucket, ACCEPTED_KEY, account, private)
        require(previous["expected_account_id"] == account and previous["environment"] == "qa",
                "The prior expansion release belongs to a different QA target.")
    except ValueError as error:
        if "NoSuchKey" not in str(error):
            raise
        previous_etag = None
    hosts = {owner: find_host(owner, account) for owner in BASE_OWNERS}
    require(len(set(hosts.values()) | {spec["instance_id"] for spec in owners.values()}) == 4,
            "Each QA owner must be bound to a distinct host.")
    registry = f"{account}.dkr.ecr.{REGION}.amazonaws.com"
    gateway_env = ("UIO_GEOGRAPHY_ENABLED=true", "UIO_GEOGRAPHY_PORT=9091", "UIO_EVIDENCE_PORT=9091",
                   f"UIO_GEOGRAPHY_HOST={EXPANSION_OWNERS[0]}.{domain}",
                   f"UIO_EVIDENCE_HOST={EXPANSION_OWNERS[1]}.{domain}")
    report["stage"] = "baseline_readiness"
    verify_running(registry, hosts, baseline["app_digests"], baseline, gateway_env, current_sha)

    report["stage"] = "tested_image_publication"
    verified = {owner: verify_artifact(artifacts / owner, owner, sha, allowed_owners=EXPANSION_OWNERS)
                for owner in EXPANSION_OWNERS}
    require(all(re.fullmatch(DIGEST, identifier) for identifier in verified.values()),
            "The tested expansion images have invalid image IDs.")
    auth = private / "registry"
    auth.mkdir(mode=0o700)
    token = subprocess.run(["aws", "ecr", "get-login-password", "--profile", "default", "--region", REGION],
                           capture_output=True, check=True, timeout=20).stdout
    docker("--config", str(auth), "login", "--username", "AWS", "--password-stdin", registry, payload=token)
    digests = dict(baseline["app_digests"])
    for owner in EXPANSION_OWNERS:
        digests[owner] = publish_image(owner, verified[owner], artifacts / owner / "image.tar.gz",
                                       registry, sha, auth, current_sha)

    report["stage"] = "existing_owner_release"
    _, latest_approval = get_object(bucket, APPROVED_KEY, account, private)
    _, latest_baseline = get_object(bucket, release_key, account, private)
    require((latest_approval, latest_baseline) == (approved_etag, baseline_etag),
            "The approved expansion or accepted baseline changed during release.")
    for owner in EXPANSION_OWNERS:
        spec = owners[owner]
        call = send_release(spec, digests[owner], current_sha)
        # The reviewed owner command allows 720 seconds of execution. Poll
        # beyond its delivery window plus execution time before declaring failure.
        wait_for_commands({spec["instance_id"]: call}, 870)
        hosts[owner] = spec["instance_id"]

    report["stage"] = "four_owner_readiness"
    verify_running(registry, hosts, digests, baseline, gateway_env, current_sha)
    report["stage"] = "acceptance_record"
    path = private / "accepted.json"
    path.write_text(json.dumps({"environment": "qa", "expected_account_id": account, "source_commit": sha,
                               "baseline_source_commit": baseline_sha, "app_digests": digests,
                               "owners": owners}), encoding="utf-8")
    current_sha()
    _, latest_baseline = get_object(bucket, release_key, account, private)
    _, latest_approval = get_object(bucket, APPROVED_KEY, account, private)
    require((latest_approval, latest_baseline) == (approved_etag, baseline_etag),
            "The approved expansion or accepted baseline changed before recording readiness.")
    match = ["--if-match", previous_etag] if previous_etag is not None else ["--if-none-match", "*"]
    read_aws("s3api", "put-object", "--bucket", bucket, "--key", ACCEPTED_KEY, "--expected-bucket-owner", account,
             "--body", str(path), *match, "--server-side-encryption", "aws:kms", "--ssekms-key-id", approved["data_key_arn"])
    report.update(status="healthy", stage="completed", services=list(BASE_OWNERS + EXPANSION_OWNERS))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--artifacts", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    os.environ.update(AWS_IGNORE_CONFIGURED_ENDPOINT_URLS="true", AWS_EC2_METADATA_DISABLED="true")
    report = {"status": "failed"}
    try:
        with tempfile.TemporaryDirectory(prefix="uio-qa-expansion-", dir=os.environ["RUNNER_TEMP"]) as folder:
            run(os.environ, args.artifacts, Path(folder), report)
    except (ValueError, KeyError, TypeError, IndexError, OSError, subprocess.SubprocessError):
        raise SystemExit(f"QA four-service release failed at {report['stage']}.") from None
    finally:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
