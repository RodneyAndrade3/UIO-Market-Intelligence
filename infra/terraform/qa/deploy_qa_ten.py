"""Release six tested images on existing private QA hosts after verifying MS-01 through MS-04."""
import argparse
from collections.abc import Callable
from dataclasses import dataclass
from importlib import import_module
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
ANALYSIS, REPORTS, AUDIT = "analysis", "reports", "audit-retention"
NEW = (PRICES, SUPPLIERS, SURVEYS, ANALYSIS, REPORTS, AUDIT)
OWNERS = FOUR + NEW
DATABASES = dict(zip(OWNERS[2:], ("geography_db", "evidence_db", "prices_db", "suppliers_db",
                                  "surveys_db", "analysis_db", "reports_db", "audit_db"), strict=True))
RDS = rf"[a-z0-9-]+[.][a-z0-9]+[.]{REGION}[.]rds[.]amazonaws[.]com"

DOMAIN = "uio-qa.internal"


@dataclass(frozen=True)
class ReleaseScope:
    """Fixed by the invoking entry point, never selected by dispatch inputs."""
    name: str
    new: tuple[str, ...]
    approved_head: Callable

    @property
    def owners(self):
        return FOUR + self.new

    @property
    def approved(self):
        return f"qa/ec2/{self.name}/approved-runtime.json"

    @property
    def accepted(self):
        return f"qa/ec2/{self.name}/accepted-runtime.json"


TEN = ReleaseScope("ten", NEW, lambda env: require_approved_head(env, ten=True))
APPROVED, ACCEPTED = TEN.approved, TEN.accepted


def acceptance_module(scope):
    # Imported lazily so infrastructure tests can verify failure before any cloud calls.
    sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "scripts"))
    return import_module(f"test_{scope.name}_qa")


def approve(env, scope=TEN):
    sha = scope.approved_head(env)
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
                and env.get(f"UIO_QA_{scope.name.upper()}_APPROVED_STAGE") == stage,
                "Explicit provision confirmation and protected stage approval are required.")
        source = github("actions/runs/" + stage)
        require(source["head_sha"] == sha and source["head_branch"] == "qa"
                and source["path"] == f".github/workflows/qa-{scope.name}-service-release.yml"
                and source["event"] == "workflow_dispatch" and source["head_repository"]["full_name"] == REPOSITORY
                and source["status"] == "completed" and source["conclusion"] == "success",
                "A successful stage on the same approved workflow and QA head is required.")
    else:
        require(not stage, "Staging cannot refer to a previous run.")
    acceptance = acceptance_module(scope)
    fixtures = acceptance.checked_fixtures(env) if action in ("release", "verify") else None
    return sha, str(successful_build(sha)), acceptance, fixtures


def validate_inventory(records, account, sha, scope=TEN):
    baseline = records[BASELINE]
    expansion.verify_baseline(baseline, records[f"qa/ec2/releases/{sha}.json"], account)
    four, approved, additional = (records[key] for key in (expansion.ACCEPTED_KEY, expansion.APPROVED_KEY, scope.approved))
    ten_enabled = scope == TEN
    require(baseline["private_domain"] == DOMAIN and all(
        doc.get("enable_ten_services", False) is ten_enabled
        and doc.get("enable_surveys") is True and doc.get("enable_commercial_services") is True
        and doc["data_key_arn"] == baseline["data_key_arn"]
        for doc in (baseline, approved, additional)), "The reviewed inventory must match the requested QA service scope.")
    current = expansion.validate_manifest(approved, account, DOMAIN)
    owners = expansion.validate_manifest(additional, account, DOMAIN, expected_owners=scope.new)
    hosts = set()
    for owner, spec in {**current, **owners}.items():
        require(spec["db_name"] == DATABASES[owner] and spec["db_port"] == 5432
                and re.fullmatch(RDS, spec["db_address"])
                and re.fullmatch(rf"arn:aws:secretsmanager:{REGION}:{account}:secret:uio/qa/{owner}-application-[A-Za-z0-9]{{6}}",
                                 spec["runtime_secret_arn"]), "Invalid approved database or owner secret.")
        hosts.add(spec["db_address"])
    require(len(hosts) == len(current) + len(owners), "All approved expansion databases must be distinct.")
    if ten_enabled:
        audit = owners[AUDIT]
        require(audit["journal_db_name"] == "suppression_db"
                and audit["journal_db_port"] == 5432 and re.fullmatch(RDS, audit["journal_db_address"])
                and audit["journal_db_address"] not in hosts, "A separate suppression journal is required.")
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


def check_running(registry, instances, digests, baseline, current, audit):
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
    if audit is not None:
        gateway += (*endpoints(("UIO_ANALYSIS", ANALYSIS), ("UIO_REPORTS", REPORTS), ("UIO_AUDIT", AUDIT)),
                    "UIO_ANALYSIS_ENABLED=true", "UIO_REPORTS_ENABLED=true", "UIO_AUDIT_ENABLED=true")
        settings.update({
            ANALYSIS: (*backends, "ANALYSIS_GRPC_PORT=9091"),
            REPORTS: (*endpoints(("UIO_REPORTS_STUDIES", "studies"), ("UIO_REPORTS_ANALYSIS", ANALYSIS)),
                      "UIO_REPORTS_PORT=9091", "UIO_REPORTS_TLS_DIR=/run/uio-tls", "UIO_REPORTS_ARCHIVE=disk",
                      "UIO_REPORTS_OBJECT_DIR=/var/lib/uio-reports", "SPRING_MAIN_WEB_APPLICATION_TYPE=servlet"),
            AUDIT: ("UIO_ENVIRONMENT=qa", "UIO_AUDIT_QA_ENABLED=true",
                    "UIO_JOURNAL_DB_HOST=" + audit["journal_db_address"], "UIO_DB_HOST=" + audit["db_address"]),
        })
    expansion.verify_running(registry, instances, digests, baseline, gateway, current, owner_env=settings)


def registry_login(private, registry):
    auth = private / "registry"
    auth.mkdir(mode=0o700)
    password = subprocess.run(["aws", "ecr", "get-login-password", "--profile", "default", "--region", REGION],
                              capture_output=True, check=True, timeout=20).stdout
    expansion.docker("--config", str(auth), "login", "--username", "AWS", "--password-stdin", registry, payload=password)
    return auth


def staged_images(folder, env, sha, versions, digests, scope=TEN):
    record = json.loads((folder / f"qa-{scope.name}-release.json").read_text(encoding="utf-8"))
    require(record["status"] == "staged" and record["stage_run"] == env["QA_STAGE_RUN_ID"]
            and record["source_commit"] == sha and record["ci_run_id"] == env["CI_RUN_ID"]
            and record["inventory"] == fingerprint(versions)
            and set(record["app_digests"]) == set(record["images"]) == set(scope.owners)
            and all(record["app_digests"][owner] == digests[owner] for owner in FOUR)
            and all(re.fullmatch(DIGEST, value) for value in record["app_digests"].values()),
            "Staged digests or approved inventory no longer match.")
    digests.update(record["app_digests"])
    return record["images"]


def fingerprint(versions):
    return hashlib.sha256(json.dumps(versions, sort_keys=True).encode()).hexdigest()


def run(env, artifacts, private, output, report, scope=TEN):
    def current():
        return scope.approved_head(env)

    sha, run_id, acceptance, fixtures = approve(env, scope)
    require(run_id == env["CI_RUN_ID"], "The approved QA push CI run changed.")
    for name in ("UIO_QA_ACCEPTANCE_FIXTURE", "UIO_QA_FOUR_SERVICE_FIXTURE", f"UIO_QA_{scope.name.upper()}_FIXTURE"):
        env.pop(name, None)
    report.update(source_commit=sha, operation=env["QA_ACTION"], stage="tested_artifacts")
    staging = env["QA_ACTION"] == "stage"
    if staging:
        folders = {owner: artifacts / ("docker-" + owner) for owner in scope.owners}
        images = {owner: verify_artifact(folder, owner, sha, allowed_owners=scope.owners) for owner, folder in folders.items()}

    report["stage"] = "approved_inventory"
    account, bucket = env["UIO_QA_ACCOUNT_ID"], env["UIO_QA_RELEASE_BUCKET"]
    identity = read_aws("sts", "get-caller-identity")
    require(identity["Account"] == account and identity["Arn"].startswith(f"arn:aws:sts::{account}:assumed-role/voclabs/"),
            "QA role binding failed.")
    keys = (BASELINE, f"qa/ec2/releases/{sha}.json", expansion.APPROVED_KEY, expansion.ACCEPTED_KEY, scope.approved)
    records, versions = {}, {}
    for key in keys:
        records[key], versions[key] = get_object(bucket, key, account, private)
    baseline = records[BASELINE]
    specs, digests = validate_inventory(records, account, sha, scope)
    if not staging:
        images = staged_images(artifacts, env, sha, versions, digests, scope)
    require(all(re.fullmatch(DIGEST, value) for value in images.values()), "Invalid tested image ID.")
    try:
        previous, version = get_object(bucket, scope.accepted, account, private)
        require(previous["environment"] == "qa" and previous["expected_account_id"] == account
                and set(previous["app_digests"]) == set(scope.owners), "Previous release target mismatch.")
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
    require(len(set(hosts.values())) == len(scope.owners), "All QA owners require distinct private hosts.")
    registry = f"{account}.dkr.ecr.{REGION}.amazonaws.com"
    report["stage"] = "installed_four_service_compatibility"
    for owner in digests:
        verify_installed_image(owner, digests[owner], images[owner])
    check_running(registry, {owner: hosts[owner] for owner in FOUR}, digests, baseline, current, specs.get(AUDIT))

    if staging:
        report["stage"] = "additional_image_publication"
        unchanged()
        auth = registry_login(private, registry)
        tag = sha + "-" + env["GITHUB_RUN_ID"]
        for owner in scope.new:
            digests[owner] = expansion.publish_image(owner, images[owner], folders[owner] / "image.tar.gz",
                                                     registry, tag, auth, unchanged)
        unchanged()
        report.update(status="staged", stage="images_ready", stage_run=env["GITHUB_RUN_ID"],
                      ci_run_id=run_id, inventory=fingerprint(versions), app_digests=digests, images=images)
        return

    report["stage"] = "additional_release"
    report["released"] = []
    if env["QA_ACTION"] != "verify":
        for owner in scope.new:
            report["owner"] = owner
            command = expansion.send_release(specs[owner], digests[owner], unchanged)
            expansion.wait_for_commands({hosts[owner]: command}, 870)
            report["released"].append(owner)
        report.pop("owner")
    report["stage"] = f"{scope.name}_service_readiness"
    check_running(registry, hosts, digests, baseline, current, specs.get(AUDIT))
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
    check_running(registry, hosts, digests, baseline, current, specs.get(AUDIT))
    path = private / "accepted.json"
    path.write_text(json.dumps({"environment": "qa", "expected_account_id": account, "source_commit": sha,
                                "ci_run_id": run_id, "stage_run": env["QA_STAGE_RUN_ID"], "app_digests": digests,
                                "owners": records[scope.approved]["owners"]}), encoding="utf-8")
    unchanged()
    read_aws("s3api", "put-object", "--bucket", bucket, "--key", scope.accepted, "--expected-bucket-owner", account,
             "--body", str(path), *condition, "--server-side-encryption", "aws:kms",
             "--ssekms-key-id", baseline["data_key_arn"])
    report.update(status="passed", stage="completed", services=list(scope.owners), ci_run_id=env["CI_RUN_ID"])


def main(scope=TEN, description=__doc__):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("--gate", action="store_true")
    parser.add_argument("--artifacts", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.gate:
        try:
            _, run_id, _, _ = approve(os.environ, scope)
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
        with tempfile.TemporaryDirectory(prefix=f"uio-qa-{scope.name}-", dir=os.environ["RUNNER_TEMP"]) as folder:
            run(os.environ, args.artifacts, Path(folder), args.output, report, scope)
    except (AcceptanceError, ValueError, ImportError, AttributeError, KeyError, TypeError, IndexError, OSError, subprocess.SubprocessError):
        raise SystemExit(f"QA {scope.name}-service release failed at {report['stage']}.") from None
    finally:
        args.output.mkdir(parents=True, exist_ok=True)
        (args.output / f"qa-{scope.name}-release.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
