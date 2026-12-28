
# Appended only to the launchers of MS-08 to MS-10.
import stat
from base64 import b64decode, b64encode

TEN_IDENTITIES = {"analysis": ("08", "analysis"), "reports": ("09", "reports"), "audit-retention": ("10", "audit")}
OWNERS = set(TEN_IDENTITIES)
ARCHIVE = "/var/lib/uio-reports"
BASE_VALIDATE = validate_application
BASE_COMMAND = docker_command


def ten_application(config, application):
    owner = config["owner"]
    number, db = TEN_IDENTITIES[owner]
    require(config["hostname"] == owner + ".uio-qa.internal" and config["studies"] == "studies.uio-qa.internal"
            and re.fullmatch(r"uio-qa-" + owner + r"\.[a-z0-9]+\.us-east-1\.rds\.amazonaws\.com", config["db_host"])
            and config["identity"] == "spiffe://uio/ms-" + number and config["db_name"] == db + "_db"
            and config["db_user"] == "uio_" + db + "_app" and re.fullmatch(r"[0-9]{8}2681", config["account"]))
    if owner != "audit-retention":
        return BASE_VALIDATE(config, application)
    require(set(application) == {"spring", "journal", "auditKey"})
    BASE_VALIDATE(config, {"spring": application["spring"]})
    require(re.fullmatch(r"uio-qa-suppression\.[a-z0-9]+\.us-east-1\.rds\.amazonaws\.com", config["journal_host"]))
    journal = application["journal"]
    require(set(journal) == {"url", "username", "password"} and journal["username"] == "uio_suppression_app"
            and re.fullmatch(r"[A-Za-z0-9_-]{32,128}", journal["password"])
            and application["spring"]["datasource"]["password"] != journal["password"]
            and journal["url"] == "jdbc:postgresql://${UIO_JOURNAL_DB_HOST}/suppression_db?sslmode=verify-full&sslrootcert=" + TLS + "rds-ca.crt")
    key = b64decode(application["auditKey"], validate=True)
    require(len(key) == 32 and b64encode(key).decode("ascii") == application["auditKey"])


def check_archive(volume):
    # Require the actual retained encrypted volume on every start, never an empty root-disk directory.
    require(re.fullmatch("vol-[a-f0-9]{17}", volume))
    device = command(["findmnt", "-nro", "SOURCE", "--mountpoint", ARCHIVE]).decode().strip()
    require(re.fullmatch(r"/dev/nvme[0-9]+n[0-9]+", device))
    require(command(["lsblk", "-dnro", "SERIAL", device]).decode().strip() == volume.replace("-", ""))
    info = os.stat(ARCHIVE, follow_symlinks=False)
    require(info.st_uid == info.st_gid == 10001 and stat.S_ISDIR(info.st_mode) and stat.S_IMODE(info.st_mode) == 0o700)


def ten_command(config, folder, image, *, provision=False):
    owner = config["owner"]
    require(owner in OWNERS and (not provision or owner == "audit-retention"))
    args = BASE_COMMAND(config, folder, image)
    for key in ("GEOGRAPHY_GRPC_HOST", "STUDIES_GRPC_HOST"):
        index = args.index(key + "=" + config["geography" if key.startswith("GEOGRAPHY") else "studies"])
        require(args[index - 1] == "--env")
        del args[index - 1:index + 1]
    if owner == "analysis":
        settings = dict(STUDIES_GRPC_HOST=config["studies"], STUDIES_GRPC_PORT="9091",
                        EVIDENCE_GRPC_HOST="sources-evidence.uio-qa.internal", EVIDENCE_GRPC_PORT="9091",
                        ANALYSIS_GRPC_PORT="9091")
    elif owner == "reports":
        check_archive(config["archive_volume"])
        for suffix in (".crt", ".key"):
            (folder / ("reports" + suffix)).symlink_to("tls" + suffix)
        args[-1:-1] = ["--mount", f"type=bind,src={ARCHIVE},dst={ARCHIVE}"]
        settings = dict(UIO_REPORTS_PORT="9091", UIO_REPORTS_TLS_DIR=TLS.rstrip("/"),
                        UIO_REPORTS_STUDIES_HOST=config["studies"], UIO_REPORTS_STUDIES_PORT="9091",
                        UIO_REPORTS_ANALYSIS_HOST="analysis.uio-qa.internal", UIO_REPORTS_ANALYSIS_PORT="9091",
                        UIO_REPORTS_ARCHIVE="disk", UIO_REPORTS_OBJECT_DIR=ARCHIVE, SPRING_MAIN_WEB_APPLICATION_TYPE="servlet")
    else:
        # Only the strict, redacting QA reader may parse the audit JSON and its key.
        config_index = args.index("SPRING_CONFIG_ADDITIONAL_LOCATION=file:" + TLS + "application.yaml")
        require(args[config_index - 1] == "--env")
        del args[config_index - 1:config_index + 1]
        settings = dict(UIO_AUDIT_QA_ENABLED="true", UIO_JOURNAL_DB_HOST=config["journal_host"])
        # MS-10 contains its own Java probe. The one-time provision command exposes neither service port.
        if provision:
            args[args.index("--name"):args.index("--pull=never")] = ["--rm"]
            args[args.index("--log-driver=awslogs"):-1] = ["--log-driver=none", "--no-healthcheck"]
        else:
            i = args.index("--health-cmd")
            del args[i:i + 2]
    for key, value in settings.items():
        args[-1:-1] = ["--env", f"{key}={value}"]
    return args + (["--provision"] if provision else [])


validate_application = ten_application
docker_command = ten_command
