"""Exercise the assembled private QA launchers without AWS, Docker or a real database."""
from base64 import b64encode
from importlib.util import module_from_spec, spec_from_file_location
import json
import os
from pathlib import Path
import sys
from types import ModuleType, SimpleNamespace
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT.parent / "runtime-ec2"
DOMAIN = ".uio-qa.internal"


def load(path, name):
    spec = spec_from_file_location(name, path)
    mod = module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def application(config):
    def database(placeholder, db, user, password):
        return {"username": user, "password": password,
                "url": "jdbc:postgresql://${" + placeholder + "}/" + db +
                       "?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt"}
    app = {"spring": {"application": {"name": config["owner"]},
                      "datasource": database("UIO_DB_HOST", config["db_name"], config["db_user"], "a" * 40)}}
    if config["owner"] == "audit-retention":
        app["journal"] = database("UIO_JOURNAL_DB_HOST", "suppression_db", "uio_suppression_app", "b" * 40)
        app["auditKey"] = b64encode(bytes(range(32))).decode()
    return app


class TenServices(unittest.TestCase):
    def setUp(self):
        self.launcher = launcher = ModuleType("owner_runtime")
        support = load(RUNTIME / "host_service.py", "support")
        modules = patch.dict(sys.modules, support=support, owner_runtime=launcher, partial_host_service=support)
        modules.start()
        self.addCleanup(modules.stop)
        source = "".join((ROOT / name).read_text() for name in ("owner_runtime.py", "ten_runtime.py"))
        exec(compile(source, "owner_runtime.py", "exec"), vars(launcher))
        uname = patch.object(os, "uname", return_value=SimpleNamespace(nodename="fixture"), create=True)
        uname.start()
        self.addCleanup(uname.stop)

    def config(self, owner):
        number, db = self.launcher.TEN_IDENTITIES[owner]
        return dict(owner=owner, account="000000003748", hostname=owner + DOMAIN, region="us-east-1",
                    studies="studies" + DOMAIN, geography="geography-competition" + DOMAIN, log_group="fixture",
                    db_host="uio-qa-" + owner + ".fixture.us-east-1.rds.amazonaws.com",
                    db_user="uio_" + db + "_app", db_name=db + "_db", identity="spiffe://uio/ms-" + number,
                    journal_host="uio-qa-suppression.fixture.us-east-1.rds.amazonaws.com",
                    archive_volume="vol-00000000000000009")

    def test_owner_identity_account_and_credentials(self):
        for owner in self.launcher.OWNERS:
            config = self.config(owner)
            app = application(config)
            self.launcher.validate_application(config, app)
            for change in (dict(identity="spiffe://uio/ms-01"), dict(account="000000004171"),
                           dict(hostname="unrelated.internal"), dict(db_user="uio_admin"), dict(db_host="localhost")):
                with self.assertRaises(ValueError):
                    self.launcher.validate_application(dict(config, **change), app)

    def test_journal_identity_and_private_key_are_separate(self):
        config = self.config("audit-retention")
        app = application(config)
        for change in (dict(auditKey="AAAA"), dict(journal=app["spring"]["datasource"]),
                       dict(journal=dict(app["journal"], password="a" * 40)), dict(extra={})):
            with self.assertRaises(ValueError):
                self.launcher.validate_application(config, dict(app, **change))
        with self.assertRaises(ValueError):
            self.launcher.validate_application(dict(config, journal_host=config["db_host"]), app)

    def test_audit_has_no_http_ingress_or_automatic_provision(self):
        config = self.config("audit-retention")
        args = self.launcher.docker_command(config, Path("/run/example"), "pinned")
        self.assertIn("127.0.0.1:8080:8080", args)
        self.assertIn("UIO_AUDIT_QA_ENABLED=true", args)
        self.assertIn("UIO_JOURNAL_DB_HOST=" + config["journal_host"], args)
        for token in ("--health-cmd", "--provision", "STUDIES_GRPC_HOST", "GEOGRAPHY_GRPC_HOST", "SPRING_CONFIG_ADDITIONAL_LOCATION"):
            self.assertNotIn(token, " ".join(args))
        provision = self.launcher.docker_command(config, Path("/run/example"), "pinned", provision=True)
        self.assertEqual(provision[-2:], ["pinned", "--provision"])
        self.assertNotIn("SPRING_CONFIG_ADDITIONAL_LOCATION", " ".join(provision))
        self.assertNotIn("--publish", provision)
        self.assertIn("--no-healthcheck", provision)
        self.assertIn("--log-driver=none", provision)

    def test_analysis_private_peers(self):
        config = self.config("analysis")
        args = self.launcher.docker_command(config, Path("/run/example"), "pinned")
        self.assertIn("EVIDENCE_GRPC_HOST=sources-evidence" + DOMAIN, args)
        self.assertIn("STUDIES_GRPC_HOST=studies" + DOMAIN, args)
        self.assertNotIn("GEOGRAPHY_GRPC_HOST", " ".join(args))
        with self.assertRaises(ValueError):
            self.launcher.docker_command(config, Path("/run/example"), "pinned", provision=True)

    def test_reports_reject_missing_or_replaced_archive(self):
        config = self.config("reports")
        with patch.object(self.launcher, "command", side_effect=[b"/dev/nvme1n1", b"vol00000000000000000"]):
            with self.assertRaises(ValueError):
                self.launcher.docker_command(config, Path("/run/example"), "pinned")
        with patch.object(self.launcher, "check_archive"), patch.object(Path, "symlink_to") as link:
            args = self.launcher.docker_command(config, Path("/run/example"), "pinned")
            self.assertEqual(link.call_count, 2)
            self.assertIn("UIO_REPORTS_ANALYSIS_HOST=analysis" + DOMAIN, args)
            self.assertIn("SPRING_MAIN_WEB_APPLICATION_TYPE=servlet", args)
            self.assertIn("type=bind,src=/var/lib/uio-reports,dst=/var/lib/uio-reports", args)

    def test_archive_requires_private_mode_on_bound_ebs(self):
        for mode in (0o40700, 0o40755, 0o100700):
            info = SimpleNamespace(st_uid=10001, st_gid=10001, st_mode=mode)
            with patch.object(self.launcher, "command", side_effect=[b"/dev/nvme1n1", b"vol00000000000000009"]), \
                 patch.object(os, "stat", return_value=info):
                if mode == 0o40700:
                    self.launcher.check_archive("vol-00000000000000009")
                else:
                    with self.assertRaises(ValueError):
                        self.launcher.check_archive("vol-00000000000000009")

    def test_seeding_uses_independent_roles_and_admin_secrets(self):
        sys.modules["owner_operation"] = load(ROOT / "owner_operation.py", "owner_operation")
        module = load(ROOT / "audit_operation.py", "audit_operation")
        config = dict(self.config("audit-retention"), admin_secret_arn="primary", journal_admin_secret_arn="secondary")
        bundle = dict(application=json.dumps(application(config)))
        with patch.dict(sys.modules, first_seed=ModuleType("first_seed")), patch.object(
                sys.modules["first_seed"], "initialize", create=True) as initialize:
            module.seed(config, bundle)
            self.assertEqual(initialize.call_count, 2)
            journal, material = initialize.call_args.args
            self.assertEqual((journal["owner"], journal["db_name"], journal["admin_secret_arn"]),
                             ("suppression", "suppression_db", "secondary"))
            self.assertEqual(json.loads(material["application"])["spring"]["datasource"]["password"], "b" * 40)
            with self.assertRaises(ValueError):
                module.seed(dict(config, journal_admin_secret_arn="primary"), bundle)

    def test_gateway_exposes_only_exact_qa_dns(self):
        sys.modules["accounts_expansion"] = load(RUNTIME / "accounts_expansion.py", "accounts_expansion")
        mod = load(RUNTIME / "accounts_commercial.py", "accounts_commercial")
        peers = {name: name + DOMAIN for name in self.launcher.OWNERS}
        config = dict(owner="accounts-access", hostname="accounts-access" + DOMAIN,
                      expansion_gateway=dict(geography_hostname="geography-competition" + DOMAIN,
                                             evidence_hostname="sources-evidence" + DOMAIN, callback_enabled=False),
                      commercial_gateway=dict(prices_hostname="products-prices" + DOMAIN,
                                              suppliers_hostname="suppliers-quotes" + DOMAIN),
                      survey_gateway=dict(hostname="surveys" + DOMAIN), ten_gateway=peers)
        launch = mod.commercial_command(lambda *_: ["pinned"])
        args = launch(config, None)
        self.assertIn("UIO_AUDIT_HOST=audit-retention" + DOMAIN, args)
        self.assertIn("UIO_REPORTS_ENABLED=true", args)
        self.assertIn("UIO_ANALYSIS_PORT=9091", args)
        peers["analysis"] = "unexpected.invalid"
        with self.assertRaises(ValueError):
            launch(config, None)


if __name__ == "__main__":
    unittest.main()
