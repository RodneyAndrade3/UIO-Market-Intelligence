"""Run one explicitly invoked, owner-bound SSM operation."""

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
from urllib.request import ProxyHandler, Request, build_opener

from owner_runtime import HEALTH, PROBE_IMAGE, pull_release, require, verified_bundle, verify_certificates
from support import aws, command, materialize

ROOT = Path("/opt/uio-qa")
UNIT = Path("/etc/systemd/system/uio-qa.service")
RUNTIME_FILES = ("config.json", "owner_runtime.py", "support.py")


def verify_target(config):
    metadata = "http://169.254.169.254/latest/"
    http = build_opener(ProxyHandler({}))
    with http.open(Request(metadata + "api/token", method="PUT",
                           headers={"X-aws-ec2-metadata-token-ttl-seconds": "60"}), timeout=4) as response:
        token = response.read().decode()
    with http.open(Request(metadata + "meta-data/instance-id",
                           headers={"X-aws-ec2-metadata-token": token}), timeout=4) as response:
        require(response.read().decode().strip() == config["instance"])
    identity = json.loads(aws(config, "sts", "get-caller-identity", "--output", "json"))
    require(identity["Account"] == config["account"])


def install_release(config):
    image = pull_release(config)
    command(["docker", "pull", PROBE_IMAGE], timeout=150)
    with tempfile.TemporaryDirectory(prefix="uio-release-backup-", dir="/run") as backup:
        saved = Path(backup)
        previous = UNIT.exists()
        if previous:
            previous_config = json.loads((ROOT / "config.json").read_text())
            require(previous_config["owner"] == config["owner"] and previous_config["instance"] == config["instance"])
            for name in RUNTIME_FILES:
                shutil.copy2(ROOT / name, saved / name)
            shutil.copy2(UNIT, saved / UNIT.name)
        else:
            require(not ROOT.exists())
            ROOT.mkdir(mode=0o700)
        try:
            if previous:
                command(["systemctl", "stop", "uio-qa.service"])
            Path("config.json").write_text(json.dumps(config) + "\n")
            for name in RUNTIME_FILES:
                shutil.copy2(name, ROOT / name)
            shutil.copy2(UNIT.name, UNIT)
            command(["systemctl", "daemon-reload"])
            command(["systemctl", "enable", "--now", "uio-qa.service"])
            for _ in range(48):
                actual = subprocess.run(["docker", "inspect", "--format={{.Config.Image}}|{{.State.Health.Status}}", "uio-qa"],
                                        capture_output=True, text=True, check=False)
                if actual.stdout.strip() == image + "|healthy" and subprocess.run(
                    ["curl", "-fsS", "--max-time", "2", HEALTH], capture_output=True, check=False
                ).returncode == 0:
                    print(json.dumps({"owner": config["owner"], "image_digest": config["image_digest"], "ready": True}))
                    return
                time.sleep(4)
            raise ValueError("Owner did not become ready.")
        except (ValueError, OSError, subprocess.SubprocessError):
            # Failure may have occurred before systemd saw a unit, or while
            # starting it. A failed stop or disable must not skip file recovery.
            subprocess.run(["systemctl", "stop", "uio-qa.service"], capture_output=True, check=False)
            if previous:
                for name in RUNTIME_FILES:
                    shutil.copy2(saved / name, ROOT / name)
                shutil.copy2(saved / UNIT.name, UNIT)
                command(["systemctl", "daemon-reload"])
                command(["systemctl", "start", "uio-qa.service"])
            else:
                subprocess.run(["systemctl", "disable", "uio-qa.service"], capture_output=True, check=False)
                UNIT.unlink(missing_ok=True)
                shutil.rmtree(ROOT)
                command(["systemctl", "daemon-reload"])
            raise


def main(action):
    config = json.loads(Path("config.json").read_text())
    verify_target(config)
    config["secret_version"] = os.environ["SSM_BundleVersion"]
    bundle = verified_bundle(config)
    with tempfile.TemporaryDirectory(prefix="uio-release-tls-", dir="/run") as directory:
        folder = Path(directory)
        materialize(bundle, folder)
        verify_certificates(folder, config)
    if action == "first-seed":
        from first_seed import initialize

        initialize(config, bundle)
    else:
        require(action == "release" and "admin_secret_arn" not in config)
        config["image_digest"] = os.environ["SSM_ImageDigest"]
        install_release(config)


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except (ValueError, TypeError, KeyError, AttributeError, OSError, subprocess.SubprocessError):
        raise SystemExit("QA expansion operation failed target, bundle, database, or readiness verification.") from None
