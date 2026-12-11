"""Set up a fresh expansion RDS database and confirm its app role is unprivileged."""

from base64 import b64encode
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile

from bootstrap_database import EMPTY
from owner_runtime import PROBE_IMAGE, require
from support import aws, command


def scram_verifier(password):
    # Do not send a plaintext password in DDL, including on SQL errors.
    salt = secrets.token_bytes(16)
    iterations = 4096
    salted = hashlib.pbkdf2_hmac("sha256", password.encode("ascii"), salt, iterations)
    client_key = hmac.digest(salted, b"Client Key", "sha256")
    stored_key = hashlib.sha256(client_key).digest()
    server_key = hmac.digest(salted, b"Server Key", "sha256")
    salt_b64, stored_b64, server_b64 = (b64encode(item).decode("ascii") for item in (salt, stored_key, server_key))
    return f"SCRAM-SHA-256${iterations}:{salt_b64}${stored_b64}:{server_b64}"


def seed_sql(config, password):
    owner, database, role = config["owner"], config["db_name"], config["db_user"]
    extension = "CREATE EXTENSION postgis WITH SCHEMA public;" if owner == "geography-competition" else ""
    return f"""BEGIN;
DO $guard$ BEGIN
 IF current_database() <> '{database}' OR current_user <> 'uio_admin'
 THEN RAISE EXCEPTION 'Wrong QA target'; END IF;
 IF ({EMPTY}) <> 0 OR EXISTS (SELECT 1 FROM pg_roles WHERE rolname='{role}')
 THEN RAISE EXCEPTION 'Refuse existing objects or application role'; END IF;
 IF NOT (SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid())
 THEN RAISE EXCEPTION 'TLS required'; END IF;
END $guard$;
{extension}
CREATE ROLE {role} LOGIN NOSUPERUSER CREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD '{scram_verifier(password)}';
GRANT {role} TO uio_admin;
ALTER DATABASE {database} OWNER TO {role};
ALTER ROLE {role} NOCREATEDB;
REVOKE ALL ON DATABASE {database} FROM PUBLIC;
COMMIT;
"""


def owner_query(config):
    extension = ("EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'postgis')"
                 if config["owner"] == "geography-competition"
                 else "NOT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'postgis')")
    return f"""SELECT current_database() = '{config["db_name"]}' AND current_user = '{config["db_user"]}'
       AND (SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid())
       AND (SELECT NOT (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls)
            FROM pg_roles WHERE rolname = current_user)
       AND (SELECT pg_get_userbyid(datdba) = current_user FROM pg_database WHERE datname = current_database())
       AND has_schema_privilege(current_user, 'public', 'CREATE')
       AND NOT pg_has_role(current_user, 'rds_superuser', 'MEMBER')
       AND {extension};
"""


def sql(config, folder, user, password, query):
    def escaped(value):
        return value.replace("\\", "\\\\").replace(":", "\\:")

    require(all("\r" not in value and "\n" not in value for value in (config["db_host"], user, password)))
    path = folder / user
    path.write_text(":".join(escaped(value) for value in (
        config["db_host"], "5432", config["db_name"], user, password
    )) + "\n")
    os.chown(path, 10001, 10001)
    os.chmod(path, 0o400)
    try:
        return command(["docker", "run", "--rm", "-i", "--read-only", "--user", "10001:10001",
                        "--cap-drop=ALL", "--security-opt=no-new-privileges", "--memory=128m", "--pids-limit=64",
                        "--mount", f"type=bind,src={folder},dst=/run/qa-db,readonly",
                        "--env", "PGHOST=" + config["db_host"], "--env", "PGPORT=5432",
                        "--env", "PGDATABASE=" + config["db_name"], "--env", "PGUSER=" + user,
                        "--env", "PGPASSFILE=/run/qa-db/" + user, "--env", "PGSSLMODE=verify-full",
                        "--env", "PGSSLROOTCERT=/run/qa-db/rds-ca.crt", "--env", "PGCONNECT_TIMEOUT=6",
                        PROBE_IMAGE, "psql", "-XAt", "--set=ON_ERROR_STOP=1", "--file=-"],
                       input=query.encode(), timeout=30).strip()
    finally:
        path.unlink()


def initialize(config, bundle):
    instance = json.loads(aws(config, "rds", "describe-db-instances", "--db-instance-identifier",
                              "uio-qa-" + config["owner"], "--output", "json"))["DBInstances"][0]
    require(instance["DBName"] == config["db_name"] and instance["Endpoint"]["Address"] == config["db_host"]
            and instance["Endpoint"]["Port"] == 5432 and instance["DBInstanceStatus"] == "available"
            and instance["Engine"] == "postgres" and instance["StorageEncrypted"] and not instance["PubliclyAccessible"]
            and instance["MasterUsername"] == "uio_admin"
            and instance["MasterUserSecret"]["SecretArn"] == config["admin_secret_arn"])
    password = json.loads(bundle["application"])["spring"]["datasource"]["password"]
    command(["docker", "pull", PROBE_IMAGE], timeout=150)
    with tempfile.TemporaryDirectory(prefix="uio-first-seed-", dir="/run") as directory:
        folder = Path(directory)
        os.chown(folder, 0, 10001)
        os.chmod(folder, 0o750)
        ca = folder / "rds-ca.crt"
        ca.write_text(bundle["rdsCa"])
        os.chown(ca, 0, 10001)
        os.chmod(ca, 0o440)
        try:
            initialized = sql(config, folder, config["db_user"], password, owner_query(config)) == b"t"
        except subprocess.CalledProcessError:
            initialized = False
        if not initialized:
            secret = json.loads(aws(config, "secretsmanager", "get-secret-value", "--secret-id",
                                    config["admin_secret_arn"], "--output", "json"))
            admin = json.loads(secret["SecretString"])
            require(secret["ARN"] == config["admin_secret_arn"] and admin["username"] == "uio_admin")
            sql(config, folder, "uio_admin", admin["password"], seed_sql(config, password))
            require(sql(config, folder, config["db_user"], password, owner_query(config)) == b"t")
    print(json.dumps({"owner": config["owner"], "owner_role_verified": True, "tls_verified": True,
                      "postgis": config["owner"] == "geography-competition"}))
