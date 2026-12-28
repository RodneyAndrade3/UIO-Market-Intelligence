"""Operator-only initialization of the two audit stores. Never run by the release command."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

from owner_operation import UNIT, verify_target
from owner_runtime import docker_command, materialize, pull_release, require, verified_bundle, verify_certificates
from support import command


def seed(config, bundle):
    from first_seed import initialize

    require(config["admin_secret_arn"] != config["journal_admin_secret_arn"])
    initialize(config, bundle)
    journal = json.loads(bundle["application"])["journal"]
    journal_config = dict(config, owner="suppression", db_host=config["journal_host"], db_name="suppression_db",
                          db_user="uio_suppression_app", admin_secret_arn=config["journal_admin_secret_arn"])
    initialize(journal_config, dict(bundle, application=json.dumps({"spring": {"datasource": journal}})))


def main(action):
    config = json.loads(Path("config.json").read_text())
    require(config["owner"] == "audit-retention" and not UNIT.exists())
    verify_target(config)
    config["secret_version"] = os.environ["SSM_BundleVersion"]
    bundle = verified_bundle(config)
    with tempfile.TemporaryDirectory(prefix="audit-init-", dir="/run") as directory:
        folder = Path(directory)
        materialize(bundle, folder)
        verify_certificates(folder, config)
        if action == "first-seed":
            seed(config, bundle)
            return
        require(action == "provision" and not any(k.endswith("admin_secret_arn") for k in config))
        config["image_digest"] = os.environ["SSM_ImageDigest"]
        image = pull_release(config)
        command(docker_command(config, folder, image, provision=True), timeout=120)
        print('{"owner":"audit-retention","provisioned":true}')


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except (ValueError, TypeError, KeyError, AttributeError, OSError, subprocess.SubprocessError):
        raise SystemExit("Audit initialization failed target, storage or provision verification.") from None
