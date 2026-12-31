"""Deliver MS-05 through MS-07 only after protected MS-01 through MS-04 acceptance."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

import deploy_qa_expansion as expansion
from deploy_qa import verify_artifact, verify_registry_artifact
from deploy_qa_expansion import DIGEST, QA_ACCOUNT, get_object, require
from qa_acceptance import AcceptanceError
from qa_four_acceptance import BASELINE, BASE_OWNERS, OWNERS as FOUR
from qa_release_gate import REPOSITORY, github, require_approved_head, successful_build
from review_plan import REGION, read_aws

PRICES, SUPPLIERS, SURVEYS = "products-prices", "suppliers-quotes", "surveys"
NEW = (PRICES, SUPPLIERS, SURVEYS)
OWNERS = FOUR + NEW
DATABASES = dict(zip(OWNERS[2:], ("geography_db", "evidence_db", "prices_db", "suppliers_db", "surveys_db"),
                     strict=True))
RDS = rf"[a-z0-9-]+[.][a-z0-9]+[.]{REGION}[.]rds[.]amazonaws[.]com"

DOMAIN = "uio-qa.internal"
APPROVED = "qa/ec2/seven/approved-runtime.json"
ACCEPTED = "qa/ec2/seven/accepted-runtime.json"
FOUR_WORKFLOW = "qa-four-service-release.yml"
FOUR_JOB = "Approved four-service QA release and synthetic acceptance"


def successful_four(sha, api=github):
    # Four writes its readiness manifest before running the authenticated checks.
    # A green workflow with a skipped release job is insufficient.
    runs = api(f"actions/workflows/{FOUR_WORKFLOW}/runs?branch=qa&event=workflow_dispatch&head_sha={sha}")
    latest = max(runs["workflow_runs"], key=lambda run: run["id"], default=None)
    require(latest and latest["head_sha"] == sha and latest["head_branch"] == "qa"
            and latest["path"] == ".github/workflows/" + FOUR_WORKFLOW
            and latest["event"] == "workflow_dispatch" and latest["head_repository"]["full_name"] == REPOSITORY
            and latest["status"] == "completed" and latest["conclusion"] == "success",
            "The latest four-service release must have passed on the approved QA commit.")
    jobs = api(f"actions/runs/{latest['id']}/jobs")["jobs"]
    require(any(job["name"] == FOUR_JOB and job["conclusion"] == "success" for job in jobs),
            "The protected four-service acceptance job did not pass.")


def approved_head(env):
    sha = require_approved_head(env, seven=True)
    successful_four(sha)
    return sha


def acceptance_module():
    # Imported lazily so infrastructure tests can verify failure before any cloud calls.
    sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "scripts"))
    import test_seven_qa
    return test_seven_qa


def approve(env):
    sha = approved_head(env)
    require(re.fullmatch(QA_ACCOUNT, env["UIO_QA_ACCOUNT_ID"])
            and re.fullmatch(r"uio-qa-recovery-[a-z0-9-]+", env["UIO_QA_RELEASE_BUCKET"])
            and env["UIO_QA_RELEASE_MANIFEST_KEY"] == BASELINE,
            "Invalid QA release target.")
    action = env.get("QA_ACTION")
    stage = env.get("QA_STAGE_RUN_ID", "")
    require(action in ("stage", "bootstrap", "release", "verify") and re.fullmatch(r"[1-9][0-9]*", env["GITHUB_RUN_ID"]),
            "Invalid dispatch.")
    if action != "stage":
        require(env.get("QA_PROVISIONED") == "true" and re.fullmatch(r"[1-9][0-9]*", stage)
                and env.get("UIO_QA_SEVEN_APPROVED_STAGE") == stage,
                "Explicit provision confirmation and protected stage approval are required.")
        source = github("actions/runs/" + stage)
        require(source["head_sha"] == sha and source["head_branch"] == "qa"
                and source["path"] == ".github/workflows/qa-seven-service-release.yml"
                and source["event"] == "workflow_dispatch" and source["head_repository"]["full_name"] == REPOSITORY
                and source["status"] == "completed" and source["conclusion"] == "success",
                "A successful stage on the same approved workflow and QA head is required.")
    else:
        require(not stage, "Staging cannot refer to a previous run.")
    acceptance = acceptance_module()
    fixtures = acceptance.checked_fixtures(env) if action in ("release", "verify") else None
    return sha, str(successful_build(sha)), acceptance, fixtures


def validate_inventory(records, account, sha):
    baseline = records[BASELINE]
    expansion.verify_baseline(baseline, records[f"qa/ec2/releases/{sha}.json"], account)
    four, approved, additional = (records[key] for key in (expansion.ACCEPTED_KEY, expansion.APPROVED_KEY, APPROVED))
    require(baseline["private_domain"] == DOMAIN and all(
        doc.get("enable_ten_services", False) is False
        and doc.get("enable_surveys") is True and doc.get("enable_commercial_services") is True
        and doc["data_key_arn"] == baseline["data_key_arn"]
        for doc in (baseline, approved, additional)), "The reviewed inventory must match the requested QA service scope.")
    current = expansion.validate_manifest(approved, account, DOMAIN)
    owners = expansion.validate_manifest(additional, account, DOMAIN, expected_owners=NEW)
    hosts = set()
    for owner, spec in {**current, **owners}.items():
        require(spec["db_name"] == DATABASES[owner] and spec["db_port"] == 5432
                and re.fullmatch(RDS, spec["db_address"])
                and re.fullmatch(rf"arn:aws:secretsmanager:{REGION}:{account}:secret:uio/qa/{owner}-application-[A-Za-z0-9]{{6}}",
                                 spec["runtime_secret_arn"]), "Invalid approved database or owner secret.")
        hosts.add(spec["db_address"])
    require(len(hosts) == len(current) + len(owners), "All approved expansion databases must be distinct.")
    digests = four["app_digests"]
    require(four["environment"] == "qa" and four["expected_account_id"] == account and four["owners"] == current
            and four["source_commit"] == four["baseline_source_commit"] == approved.get("baseline_source_commit", sha) == sha
            and set(digests) == set(FOUR) and all(re.fullmatch(DIGEST, value) for value in digests.values())
            and all(digests[owner] == baseline["app_digests"][owner] for owner in BASE_OWNERS),
            "Both accepted releases and their approved owners must match the current QA SHA.")
    return {**current, **owners}, dict(digests)


def verify_installed_image(owner, digest, expected):
    def manifest(target):
        return read_aws("ecr", "batch-get-image", "--repository-name", "uio/qa/" + owner,
                        "--image-ids", "imageDigest=" + target)

    verify_registry_artifact(manifest(digest), digest, expected, manifest)


def endpoints(*pairs):
    return tuple(value for key, owner in pairs for value in (f"{key}_HOST={owner}.{DOMAIN}", f"{key}_PORT=9091"))


def check_running(registry, instances, digests, baseline, current):
    geo, evidence = expansion.EXPANSION_OWNERS
    gateway = ("UIO_GEOGRAPHY_ENABLED=true", *endpoints(("UIO_GEOGRAPHY", geo), ("UIO_EVIDENCE", evidence),
                                                       ("UIO_PRICES", PRICES), ("UIO_SUPPLIERS", SUPPLIERS),
                                                       ("UIO_SURVEYS", SURVEYS)),
               "UIO_ENVIRONMENT=qa", "UIO_SURVEYS_ENABLED=true")
    backends = endpoints(("STUDIES_GRPC", "studies"), ("EVIDENCE_GRPC", evidence))
    settings = {
        geo: ("GEOGRAPHY_SOURCE_SCENARIO=COMPLETE", f"STUDIES_GRPC_HOST=studies.{DOMAIN}"),
        evidence: (f"STUDIES_GRPC_HOST=studies.{DOMAIN}", f"GEOGRAPHY_GRPC_HOST={geo}.{DOMAIN}",
                   *endpoints(("PRICES_GRPC", PRICES), ("SUPPLIERS_GRPC", SUPPLIERS))),
        PRICES: (*backends, *endpoints(("GEOGRAPHY_GRPC", geo))),
        SUPPLIERS: backends,
        SURVEYS: (*endpoints(("STUDIES_GRPC", "studies")), "SURVEYS_GRPC_PORT=9091",
                  "SURVEYS_ATTEMPTS_PER_MINUTE=120"),
    }
    expansion.verify_running(registry, instances, digests, baseline, gateway, current, owner_env=settings)


def registry_login(private, registry):
    auth = private / "registry"
    auth.mkdir(mode=0o700)
    password = subprocess.run(["aws", "ecr", "get-login-password", "--profile", "default", "--region", REGION],
                              capture_output=True, check=True, timeout=20).stdout
    expansion.docker("--config", str(auth), "login", "--username", "AWS", "--password-stdin", registry, payload=password)
    return auth


def staged_images(folder, env, sha, versions, digests):
    record = json.loads((folder / "qa-seven-release.json").read_text(encoding="utf-8"))
    require(record["status"] == "staged" and record["stage_run"] == env["QA_STAGE_RUN_ID"]
            and record["source_commit"] == sha and record["ci_run_id"] == env["CI_RUN_ID"]
            and record["inventory"] == fingerprint(versions)
            and set(record["app_digests"]) == set(record["images"]) == set(OWNERS)
            and all(record["app_digests"][owner] == digests[owner] for owner in FOUR)
            and all(re.fullmatch(DIGEST, value) for value in record["app_digests"].values()),
            "Staged digests or approved inventory no longer match.")
    digests.update(record["app_digests"])
    return record["images"]


def fingerprint(versions):
    return hashlib.sha256(json.dumps(versions, sort_keys=True).encode()).hexdigest()


def run(env, artifacts, private, output, report):
    def current():
        return approved_head(env)

    sha, run_id, acceptance, fixtures = approve(env)
    require(run_id == env["CI_RUN_ID"], "The approved QA push CI run changed.")
    for name in ("UIO_QA_ACCEPTANCE_FIXTURE", "UIO_QA_FOUR_SERVICE_FIXTURE", "UIO_QA_SEVEN_FIXTURE"):
        env.pop(name, None)
    report.update(source_commit=sha, operation=env["QA_ACTION"], stage="tested_artifacts")
    staging = env["QA_ACTION"] == "stage"
    if staging:
        folders = {owner: artifacts / ("docker-" + owner) for owner in OWNERS}
        images = {owner: verify_artifact(folder, owner, sha, allowed_owners=OWNERS) for owner, folder in folders.items()}

    report["stage"] = "approved_inventory"
    account, bucket = env["UIO_QA_ACCOUNT_ID"], env["UIO_QA_RELEASE_BUCKET"]
    identity = read_aws("sts", "get-caller-identity")
    require(identity["Account"] == account and identity["Arn"].startswith(f"arn:aws:sts::{account}:assumed-role/voclabs/"),
            "QA role binding failed.")
    keys = (BASELINE, f"qa/ec2/releases/{sha}.json", expansion.APPROVED_KEY, expansion.ACCEPTED_KEY, APPROVED)
    records, versions = {}, {}
    for key in keys:
        records[key], versions[key] = get_object(bucket, key, account, private)
    baseline = records[BASELINE]
    specs, digests = validate_inventory(records, account, sha)
    if not staging:
        images = staged_images(artifacts, env, sha, versions, digests)
    require(all(re.fullmatch(DIGEST, value) for value in images.values()), "Invalid tested image ID.")
    try:
        previous, version = get_object(bucket, ACCEPTED, account, private)
        require(previous["environment"] == "qa" and previous["expected_account_id"] == account
                and set(previous["app_digests"]) == set(OWNERS), "Previous release target mismatch.")
        require(env["QA_ACTION"] != "bootstrap", "Only the first installation can use bootstrap.")
        condition = ["--if-match", version]
    except ValueError as error:
        if "NoSuchKey" not in str(error):
            raise
        condition = ["--if-none-match", "*"]

    def unchanged():
        for key in keys:
            require(get_object(bucket, key, account, private)[1] == versions[key], "Reviewed inventory changed.")
        require(str(successful_build(current())) == env["CI_RUN_ID"], "QA push build changed during release.")
        return sha

    hosts = {owner: expansion.find_host(owner, account) for owner in BASE_OWNERS}
    for owner, spec in specs.items():
        expansion.verify_existing_owner(owner, spec, account)
        hosts[owner] = spec["instance_id"]
    require(len(set(hosts.values())) == len(OWNERS), "All QA owners require distinct private hosts.")
    registry = f"{account}.dkr.ecr.{REGION}.amazonaws.com"
    report["stage"] = "installed_four_service_compatibility"
    for owner in digests:
        verify_installed_image(owner, digests[owner], images[owner])
    check_running(registry, {owner: hosts[owner] for owner in FOUR}, digests, baseline, current)

    if staging:
        report["stage"] = "additional_image_publication"
        unchanged()
        auth = registry_login(private, registry)
        tag = sha + "-" + env["GITHUB_RUN_ID"]
        for owner in NEW:
            digests[owner] = expansion.publish_image(owner, images[owner], folders[owner] / "image.tar.gz",
                                                     registry, tag, auth, unchanged)
        unchanged()
        report.update(status="staged", stage="images_ready", stage_run=env["GITHUB_RUN_ID"],
                      ci_run_id=run_id, inventory=fingerprint(versions), app_digests=digests, images=images)
        return

    report["stage"] = "additional_release"
    report["released"] = []
    if env["QA_ACTION"] != "verify":
        for owner in NEW:
            report["owner"] = owner
            command = expansion.send_release(specs[owner], digests[owner], unchanged)
            expansion.wait_for_commands({hosts[owner]: command}, 870)
            report["released"].append(owner)
        report.pop("owner")
    report["stage"] = "seven_service_readiness"
    check_running(registry, hosts, digests, baseline, current)
    if env["QA_ACTION"] == "bootstrap":
        unchanged()
        report.update(status="healthy_unaccepted", stage="fixtures_required_before_acceptance",
                      stage_run=env["QA_STAGE_RUN_ID"], accepted=False)
        return
    report["stage"] = "authenticated_acceptance"
    evidence = acceptance.verify(hosts, digests, baseline["qa_auth"]["issuer"], fixtures, output, unchanged)
    require(evidence["status"] == "passed" and evidence["source_commit"] == sha,
            "Missing or stale QA service acceptance evidence.")

    report["stage"] = "acceptance_record"
    check_running(registry, hosts, digests, baseline, current)
    path = private / "accepted.json"
    path.write_text(json.dumps({"environment": "qa", "expected_account_id": account, "source_commit": sha,
                                "ci_run_id": run_id, "stage_run": env["QA_STAGE_RUN_ID"], "app_digests": digests,
                                "owners": records[APPROVED]["owners"]}), encoding="utf-8")
    unchanged()
    read_aws("s3api", "put-object", "--bucket", bucket, "--key", ACCEPTED, "--expected-bucket-owner", account,
             "--body", str(path), *condition, "--server-side-encryption", "aws:kms",
             "--ssekms-key-id", baseline["data_key_arn"])
    report.update(status="passed", stage="completed", services=list(OWNERS), ci_run_id=env["CI_RUN_ID"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gate", action="store_true")
    parser.add_argument("--artifacts", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.gate:
        try:
            _, run_id, _, _ = approve(os.environ)
            with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as out:
                out.write(f"approved=true\nci-run-id={run_id}\n")
        except (AcceptanceError, ValueError, ImportError, AttributeError, KeyError, TypeError, IndexError, OSError):
            raise SystemExit("QA release approval, head, fixtures, target or CI failed validation.") from None
        return
    if not args.artifacts or not args.output:
        parser.error("Supply both --artifacts and --output.")
    report = {"status": "failed", "stage": "protected_approval"}
    os.environ.update(AWS_IGNORE_CONFIGURED_ENDPOINT_URLS="true", AWS_EC2_METADATA_DISABLED="true")
    try:
        with tempfile.TemporaryDirectory(prefix="uio-qa-seven-", dir=os.environ["RUNNER_TEMP"]) as folder:
            run(os.environ, args.artifacts, Path(folder), args.output, report)
    except (AcceptanceError, ValueError, ImportError, AttributeError, KeyError, TypeError, IndexError, OSError, subprocess.SubprocessError):
        raise SystemExit(f"QA seven-service release failed at {report['stage']}.") from None
    finally:
        args.output.mkdir(parents=True, exist_ok=True)
        (args.output / "qa-seven-release.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
