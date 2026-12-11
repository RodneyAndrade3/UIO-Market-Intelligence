"""Enable the two private gRPC clients on the separately reviewed QA gateway."""

import json
from pathlib import Path
import re
import subprocess

import partial_host_service as host


def gateway_environment(config):
    gateway = config["expansion_gateway"]
    domain = config["hostname"].removeprefix("accounts-access.")
    host.require(config["owner"] == "accounts-access"
                 and config["hostname"] == "accounts-access." + domain
                 and re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)*\.internal", domain)
                 and set(gateway) == {"geography_hostname", "evidence_hostname", "callback_enabled"}
                 and type(gateway["callback_enabled"]) is bool
                 and gateway["geography_hostname"] == "geography-competition." + domain
                 and gateway["evidence_hostname"] == "sources-evidence." + domain)
    return {
        "UIO_GEOGRAPHY_ENABLED": "true",
        "UIO_GEOGRAPHY_HOST": gateway["geography_hostname"],
        "UIO_GEOGRAPHY_PORT": "9091",
        "UIO_EVIDENCE_HOST": gateway["evidence_hostname"],
        "UIO_EVIDENCE_PORT": "9091",
    }


def connect_gateways(docker_command):
    def launch(config, folder):
        args = docker_command(config, folder)
        environment = gateway_environment(config)
        for name, value in environment.items():
            args[-1:-1] = ["--env", f"{name}={value}"]
        return args
    return launch


def main():
    config = json.loads(Path("/opt/uio-qa/config.json").read_text())
    gateway_environment(config)
    if config["expansion_gateway"]["callback_enabled"]:
        from accounts_callback import bundle_validator
        host.validate_bundle = bundle_validator(host.validate_bundle)
    host.docker_command = connect_gateways(host.docker_command)
    host.main()


if __name__ == "__main__":
    try:
        main()
    except (ValueError, TypeError, KeyError, AttributeError, OSError, subprocess.SubprocessError):
        raise SystemExit("QA MS-01 gateway could not start with its reviewed configuration.") from None
