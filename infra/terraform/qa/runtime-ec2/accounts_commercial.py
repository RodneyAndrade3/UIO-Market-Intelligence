"""Opt-in extension of the four-service QA launcher for MS-01."""
import subprocess

import accounts_expansion as expansion


def commercial_command(docker_command):
    def launch(config, folder):
        expansion.gateway_environment(config)
        domain = config["hostname"].removeprefix("accounts-access.")
        hosts = {"prices_hostname": "products-prices." + domain,
                 "suppliers_hostname": "suppliers-quotes." + domain}
        expansion.host.require(config.get("commercial_gateway") == hosts)
        args = docker_command(config, folder)
        for name, hostname in hosts.items():
            key = "UIO_" + name.removesuffix("_hostname").upper()
            args[-1:-1] = ["--env", f"{key}_HOST={hostname}", "--env", f"{key}_PORT=9091"]
        if "survey_gateway" in config:
            hostname = "surveys." + domain
            expansion.host.require(config["survey_gateway"] == {"hostname": hostname})
            args[-1:-1] = ["--env", "UIO_SURVEYS_ENABLED=true", "--env", "UIO_SURVEYS_HOST=" + hostname,
                           "--env", "UIO_SURVEYS_PORT=9091"]
        if "ten_gateway" in config:
            peers = {"analysis": "ANALYSIS", "reports": "REPORTS", "audit-retention": "AUDIT"}
            expansion.host.require(domain == "uio-qa.internal" and "survey_gateway" in config
                                   and config["ten_gateway"] == {owner: owner + "." + domain for owner in peers})
            for owner, service in peers.items():
                key = "UIO_" + service
                args[-1:-1] = ["--env", key + "_ENABLED=true", "--env", key + "_HOST=" + config["ten_gateway"][owner],
                               "--env", key + "_PORT=9091"]
        if "verified_email_registration" in config:
            expansion.host.require(config["verified_email_registration"] is True
                                   and "survey_gateway" in config and domain == "uio-qa.internal")
            args[-1:-1] = ["--env", "UIO_AUTH_EMAIL_ENROLLMENT=true"]
        return args
    return launch


if __name__ == "__main__":
    try:
        expansion.host.docker_command = commercial_command(expansion.host.docker_command)
        expansion.main()
    except (ValueError, TypeError, KeyError, AttributeError, OSError, subprocess.SubprocessError):
        raise SystemExit("Invalid QA commercial gateway configuration.") from None
