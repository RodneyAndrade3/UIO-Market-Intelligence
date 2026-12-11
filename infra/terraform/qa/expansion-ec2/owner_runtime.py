"""Fetch and run a pinned QA owner release, with private files in /run."""

import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

from support import FILES, TLS, aws, command, materialize, supervise

OWNERS = {"geography-competition", "sources-evidence"}
HEALTH = "http://127.0.0.1:8080/actuator/health/readiness"
PROBE_IMAGE = "postgres@sha256:bb377b7239d2774ac8cc76f481596ce96c5a6b5e9d141f6d0a0ee371a6e7c0f2"


def require(condition):
    if not condition:
        raise ValueError("QA expansion owner contract check failed.")


def verified_bundle(config):
    owner = config["owner"]
    require(owner in OWNERS and config["region"] == "us-east-1")
    require(config["repository"] == f'{config["account"]}.dkr.ecr.us-east-1.amazonaws.com/uio/qa/{owner}')
    require(config["db_host"].startswith(f"uio-qa-{owner}.") and config["db_host"].endswith(".us-east-1.rds.amazonaws.com"))
    require(re.fullmatch(f'arn:aws:secretsmanager:us-east-1:{config["account"]}:secret:uio/qa/{owner}-application-[a-zA-Z0-9]{{6}}',
                         config["secret_arn"]))
    require(re.fullmatch(r"[A-Za-z0-9-]{32,64}", config["secret_version"]))
    reply = json.loads(aws(config, "secretsmanager", "get-secret-value", "--secret-id", config["secret_arn"],
                           "--version-id", config["secret_version"], "--output", "json"))
    require(reply["ARN"] == config["secret_arn"] and reply["VersionId"] == config["secret_version"])
    bundle = json.loads(reply["SecretString"])
    require(set(bundle) == set(FILES) and all(isinstance(x, str) and x.strip() for x in bundle.values()))
    validate_application(config, json.loads(bundle["application"]))
    return bundle


def validate_application(config, application):
    require(set(application) == {"spring"})
    spring = application["spring"]
    require(set(spring) == {"application", "datasource"} and spring["application"] == {"name": config["owner"]})
    settings = spring["datasource"]
    require(set(settings) == {"url", "username", "password"})
    url = "jdbc:postgresql://${UIO_DB_HOST}/" + config["db_name"] + "?sslmode=verify-full&sslrootcert=" + TLS + "rds-ca.crt"
    require(settings["url"] == url and settings["username"] == config["db_user"])
    # The opaque first-seed password is operator generated and safe for a psql
    # passfile, Spring placeholders and a protected single-line SQL literal.
    require(re.fullmatch(r"[A-Za-z0-9_-]{32,128}", settings["password"]))


def verify_certificates(folder, config):
    cert, key, ca = [str(folder / name) for name in ("tls.crt", "tls.key", "ca.crt")]
    command(["openssl", "verify", "-CAfile", ca, "-verify_hostname", config["hostname"], "-purpose", "sslserver", cert])
    command(["openssl", "verify", "-CAfile", ca, "-purpose", "sslclient", cert])
    command(["openssl", "x509", "-in", cert, "-noout", "-checkend", "3600"])
    require(command(["openssl", "x509", "-in", cert, "-pubkey", "-noout"]) ==
            command(["openssl", "pkey", "-in", key, "-pubout"]))
    names = command(["openssl", "x509", "-in", cert, "-noout", "-ext", "subjectAltName"]).decode()
    identities = re.findall(r"(?:^|[\s,])URI:([^\s,]+)", names)
    require(identities == [config["identity"]])


def pull_release(config):
    require(re.fullmatch(r"sha256:[a-f0-9]{64}", config["image_digest"]))
    image = config["repository"] + "@" + config["image_digest"]
    with tempfile.TemporaryDirectory(prefix="uio-registry-", dir="/run") as registry:
        token = aws(config, "ecr", "get-login-password")
        command(["docker", "--config", registry, "login", "--username", "AWS", "--password-stdin",
                 config["repository"].split("/")[0]], input=token)
        command(["docker", "--config", registry, "pull", image], timeout=180)
    return image


def docker_command(config, folder, image):
    args = ["docker", "run", "--name", "uio-qa", "--pull=never", "--read-only", "--user", "10001:10001",
            "--cap-drop=ALL", "--security-opt=no-new-privileges", "--memory=1536m", "--cpus=1.5",
            "--pids-limit=256", "--tmpfs", "/tmp:rw,nosuid,nodev,size=256m,uid=10001,gid=10001",
            "--mount", f"type=bind,src={folder},dst=/run/uio-tls,readonly",
            "--log-driver=awslogs", "--log-opt", "awslogs-region=" + config["region"],
            "--log-opt", "awslogs-group=" + config["log_group"], "--log-opt", "awslogs-stream=" + os.uname().nodename,
            "--log-opt", "awslogs-create-group=false", "--log-opt", "mode=non-blocking", "--log-opt", "max-buffer-size=4m",
            "--publish", "9091:9091", "--publish", "127.0.0.1:8080:8080",
            "--health-interval=15s", "--health-timeout=5s", "--health-retries=3", "--health-start-period=90s"]
    environment = {
        "UIO_ENVIRONMENT": "qa", "AWS_EC2_METADATA_DISABLED": "true", "UIO_DB_HOST": config["db_host"],
        "SPRING_CONFIG_ADDITIONAL_LOCATION": "file:" + TLS + "application.yaml",
        "SERVICE_CERTIFICATE": TLS + "tls.crt", "SERVICE_PRIVATE_KEY": TLS + "tls.key",
        "SERVICE_TRUST_CERTIFICATE": TLS + "ca.crt", "STUDIES_GRPC_HOST": config["studies"],
    }
    if config["owner"] == "geography-competition":
        # The privileged seed installs PostGIS before Flyway sees the schema.
        # Baseline below V1 so both initial migrations still run as the owner.
        environment.update(GEOGRAPHY_SOURCE_SCENARIO="COMPLETE", SPRING_FLYWAY_BASELINE_ON_MIGRATE="true",
                           SPRING_FLYWAY_BASELINE_VERSION="0")
    else:
        environment["GEOGRAPHY_GRPC_HOST"] = config["geography"]
    for key, value in environment.items():
        args.extend(["--env", f"{key}={value}"])
    return args + ["--health-cmd", "curl -fsS " + HEALTH + " >/dev/null", image]


def main():
    config = json.loads(Path("/opt/uio-qa/config.json").read_text())
    rule = ["DOCKER-USER", "-d", "169.254.169.254/32", "-j", "REJECT"]
    if subprocess.run(["iptables", "-C", *rule], capture_output=True).returncode:
        command(["iptables", "-I", *rule])
    bundle = verified_bundle(config)
    with tempfile.TemporaryDirectory(prefix="tls-", dir="/run/uio-qa") as directory:
        folder = Path(directory)
        materialize(bundle, folder)
        verify_certificates(folder, config)
        supervise(docker_command(config, folder, pull_release(config)))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, TypeError, KeyError, AttributeError, OSError, subprocess.SubprocessError):
        raise SystemExit("QA expansion owner failed startup or health verification.") from None
