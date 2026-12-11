"""Launch the reviewed main digest and versioned private bundle on one owner host."""

import json
from pathlib import Path
import re
import subprocess
import tempfile

from host_service import FILES, TLS, aws, command, materialize, require, verify_certificates

LOOPBACK_HEALTH = "http://127.0.0.1:8080/actuator/health/liveness"


def application(config, bundle):
    """Keep the secret format narrow. Generate transport settings on the host."""
    required = {"tlsCert", "tlsKey", "caCert", "rdsCa", "dbPassword"}
    facade = config["owner"] == "accounts-access"
    if facade:
        required |= {"issuer", "jwksUri", "publishableKey"}
    require(set(bundle) == required and all(isinstance(v, str) and v.strip() for v in bundle.values()))
    url = f"jdbc:postgresql://{config['db_host']}/{config['db_name']}?sslmode=verify-full&sslrootcert={TLS}rds-ca.crt"
    spring = {"datasource": {"url": url, "username": config["db_user"], "password": bundle["dbPassword"]}}
    app = {"spring": spring}
    if facade:
        require(bundle["issuer"].startswith("https://") and
                bundle["jwksUri"] == bundle["issuer"] + "/.well-known/jwks.json")
        app["server"] = {"ssl": {"enabled": True, "certificate": TLS + "tls.crt",
                                 "certificate-private-key": TLS + "tls.key"}}
        app["uio"] = {"auth": {"issuer": bundle["issuer"], "jwks-uri": bundle["jwksUri"],
                               "user-uri": bundle["issuer"] + "/user",
                               "publishable-key": bundle["publishableKey"]}}
    if config["owner"] == "geography-competition":
        # PostGIS pre-creates extension objects in public. Flyway starts below V1.
        spring["flyway"] = {"baseline-on-migrate": True, "baseline-version": "0"}
    return {field: bundle[field] for field in FILES if field != "application"} | {"application": json.dumps(app)}


def docker_args(config, folder):
    owner, domain = config["owner"], config["domain"]
    environment = {
        "AWS_EC2_METADATA_DISABLED": "true",
        "SPRING_CONFIG_ADDITIONAL_LOCATION": f"file:{TLS}application.yaml",
        "SERVICE_CERTIFICATE": TLS + "tls.crt", "SERVICE_PRIVATE_KEY": TLS + "tls.key",
        "SERVICE_TRUST_CERTIFICATE": TLS + "ca.crt",
    }
    health = LOOPBACK_HEALTH
    ports = ["127.0.0.1:8080:8080"]
    if owner == "accounts-access":
        host = config["hostname"]
        health = (f"--cacert {TLS}ca.crt --resolve {host}:8080:127.0.0.1 "
                  f"https://{host}:8080/actuator/health/liveness")
        environment.update(UIO_GEOGRAPHY_ENABLED="true", UIO_GEOGRAPHY_HOST=f"geography-competition.{domain}",
                           UIO_EVIDENCE_HOST=f"sources-evidence.{domain}")
    else:
        ports.append("9091:9091")
    if owner in {"accounts-access", "geography-competition", "sources-evidence"}:
        environment["STUDIES_GRPC_HOST"] = f"studies.{domain}"
    if owner == "studies":
        environment.update(UIO_ENVIRONMENT="test-main", MESSAGING_PROFILE="local-isolated", UIO_DELIVERY_ENABLED="false")
    if owner == "geography-competition":
        environment["GEOGRAPHY_SOURCE_SCENARIO"] = "COMPLETE"
    if owner == "sources-evidence":
        environment["GEOGRAPHY_GRPC_HOST"] = f"geography-competition.{domain}"

    args = ["docker", "run", "--rm", "--name", "uio-main", "--pull=never", "--read-only",
            "--user", "10001:10001", "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "--memory=1536m", "--cpus=1.5", "--pids-limit=256",
            "--tmpfs", "/tmp:rw,nosuid,nodev,size=256m,uid=10001,gid=10001",
            "--mount", f"type=bind,src={folder},dst=/run/uio-tls,readonly",
            "--log-driver=local", "--log-opt", "max-size=10m", "--log-opt", "max-file=3",
            "--health-interval=15s", "--health-timeout=5s", "--health-start-period=180s",
            "--health-cmd", "curl --fail --silent " + health + " >/dev/null"]
    for key, value in environment.items():
        args.extend(("--env", f"{key}={value}"))
    for port in ports:
        args.extend(("--publish", port))
    return args + [config["repository"] + "@" + config["release"]["image_digest"]]


def main():
    config = json.loads(Path("/opt/uio-main/config.json").read_text())
    release = config["release"]
    require(re.fullmatch(r"sha256:[a-f0-9]{64}", release["image_digest"]))
    rule = ["DOCKER-USER", "-d", "169.254.169.254/32", "-j", "REJECT"]
    if subprocess.run(["iptables", "-C", *rule], capture_output=True).returncode:
        command(["iptables", "-I", *rule])
    response = json.loads(aws(config, "secretsmanager", "get-secret-value", "--secret-id", config["secret_arn"],
                              "--version-id", release["bundle_version"], "--output", "json"))
    require(response["ARN"] == config["secret_arn"] and response["VersionId"] == release["bundle_version"])
    bundle = application(config, json.loads(response["SecretString"]))
    with tempfile.TemporaryDirectory(prefix="tls-", dir="/run/uio-main") as directory:
        folder = Path(directory)
        materialize(bundle, folder)
        verify_certificates(folder, config)
        if config["owner"] in {"geography-competition", "sources-evidence"}:
            command(["openssl", "verify", "-CAfile", str(folder / "ca.crt"), "-purpose", "sslclient",
                     str(folder / "tls.crt")])
        cert = command(["openssl", "x509", "-in", str(folder / "tls.crt"), "-noout",
                        "-ext", "subjectAltName"]).decode()
        require(re.findall(r"(?:^|[\s,])URI:([^\s,]+)", cert) == [config["identity"]])
        args = docker_args(config, folder)
        with tempfile.TemporaryDirectory(prefix="registry-", dir="/run/uio-main") as registry:
            token = aws(config, "ecr", "get-login-password")
            command(["docker", "--config", registry, "login", "--username", "AWS", "--password-stdin",
                     config["repository"].split("/")[0]], input=token)
            command(["docker", "--config", registry, "pull", args[-1]], timeout=180)
        subprocess.run(args, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


if __name__ == "__main__":
    try:
        main()
    except (KeyError, ValueError, TypeError, OSError, subprocess.SubprocessError):
        raise SystemExit("Main service startup failed. Check the reviewed release references and protected logs.") from None
