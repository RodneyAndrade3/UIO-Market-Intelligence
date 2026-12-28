import contextlib
import importlib.util
import io
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT), str(ROOT.parent / "runtime-ec2"), str(ROOT.parents[1] / "modules")]
spec = importlib.util.spec_from_file_location("support", ROOT.parent / "runtime-ec2" / "host_service.py")
sys.modules["support"] = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sys.modules["support"])

from commercial_runtime import commercial_command
import first_seed
import owner_operation
import owner_runtime


class OwnerMaterial(unittest.TestCase):
    config = {
        "owner": "geography-competition", "db_name": "geography_db", "db_user": "uio_geography_app", "region": "us-east-1",
        "db_host": "uio-qa-geography-competition.synthetic.us-east-1.rds.amazonaws.com", "log_group": "/uio/qa/geography",
        "studies": "studies.uio-qa.internal", "geography": "geography-competition.uio-qa.internal",
    }
    password = "synthetic-only-" + "Z" * 40

    def test_only_geo_seeds_postgis_and_neither_sql_contains_plaintext(self):
        geo = first_seed.seed_sql(self.config, self.password)
        evidence = first_seed.seed_sql(dict(self.config, owner="sources-evidence", db_name="evidence_db",
                                             db_user="uio_evidence_app"), self.password)
        self.assertIn("CREATE EXTENSION postgis", geo)
        self.assertNotIn("CREATE EXTENSION", evidence)
        for query in (geo, evidence):
            self.assertIn("SCRAM-SHA-256$4096:", query)
            self.assertNotIn(self.password, query)
            self.assertIn("Refuse existing objects or application role", query)
            self.assertIn("NOCREATEDB", query)

    def test_bundle_rejects_unapproved_database_or_property_overrides(self):
        datasource = {
            "url": "jdbc:postgresql://${UIO_DB_HOST}/geography_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt",
            "username": "uio_geography_app", "password": self.password,
        }
        application = {"spring": {"application": {"name": self.config["owner"]}, "datasource": datasource}}
        owner_runtime.validate_application(self.config, application)
        for changes in ({"url": datasource["url"].replace("verify-full", "disable")}, {"username": "uio_admin"},
                        {"url": datasource["url"].replace("geography_db", "studies_db")}, {"password": "short"}):
            with self.subTest(changes=changes), patch.dict(datasource, changes), self.assertRaises(ValueError):
                owner_runtime.validate_application(self.config, application)
        with patch.dict(application, {"GEOGRAPHY_SOURCE_SCENARIO": "unapproved"}), self.assertRaises(ValueError):
            owner_runtime.validate_application(self.config, application)

    @patch.object(owner_runtime.os, "uname", return_value=SimpleNamespace(nodename="mock"), create=True)
    def test_synthetic_only_and_flyway_starts_at_one_for_postgis(self, _):
        geography = owner_runtime.docker_command(self.config, "/run/fixture", "image")
        evidence = owner_runtime.docker_command(dict(self.config, owner="sources-evidence"), "/run/fixture", "image")
        self.assertIn("GEOGRAPHY_SOURCE_SCENARIO=COMPLETE", geography)
        self.assertIn("SPRING_FLYWAY_BASELINE_VERSION=0", geography)
        self.assertNotIn("SPRING_FLYWAY_BASELINE_VERSION=0", evidence)
        self.assertIn("GEOGRAPHY_GRPC_HOST=geography-competition.uio-qa.internal", evidence)
        self.assertIn("127.0.0.1:8080:8080", evidence)


    @patch.object(owner_runtime.os, "uname", return_value=SimpleNamespace(nodename="mock"), create=True)
    def test_commercial_launchers_restrict_peer_dns_and_preserve_database_ownership(self, _):
        launch = commercial_command(owner_runtime.docker_command, owner_runtime.require)
        targets = {
            "STUDIES": "studies", "GEOGRAPHY": "geography-competition",
            "EVIDENCE": "sources-evidence", "PRICES": "products-prices", "SUPPLIERS": "suppliers-quotes",
        }
        for owner, number, db, routes in (
            ("sources-evidence", 4, "evidence", ["STUDIES", "GEOGRAPHY", "PRICES", "SUPPLIERS"]),
            ("products-prices", 5, "prices", ["STUDIES", "GEOGRAPHY", "EVIDENCE"]),
            ("suppliers-quotes", 6, "suppliers", ["STUDIES", "EVIDENCE"]),
        ):
            with self.subTest(owner=owner):
                config = dict(self.config, owner=owner, hostname=owner + ".uio-qa.internal",
                              identity=f"spiffe://uio/ms-0{number}", db_name=db + "_db", db_user=f"uio_{db}_app",
                              db_host=f"uio-qa-{owner}.synthetic.us-east-1.rds.amazonaws.com")
                args = launch(config, "/run/fixture", "pinned-image")
                hosts = [item for item in args if "_GRPC_HOST=" in item]
                self.assertCountEqual(hosts, [f"{key}_GRPC_HOST={targets[key]}.uio-qa.internal" for key in routes])
                for key in routes:
                    if number != 4 or key in {"PRICES", "SUPPLIERS"}:
                        self.assertIn(f"{key}_GRPC_PORT=9091", args)
                self.assertIn("SERVICE_PRIVATE_KEY=/run/uio-tls/tls.key", args)
                self.assertIn("127.0.0.1:8080:8080", args)
                self.assertEqual(args[-1], "pinned-image")
                sql = first_seed.seed_sql(config, self.password)
                self.assertIn(f"ALTER DATABASE {db}_db OWNER TO uio_{db}_app", sql)
                self.assertNotIn("CREATE EXTENSION", sql)
                self.assertNotIn(self.password, sql)
                with self.assertRaises(ValueError):
                    launch(dict(config, studies="other.internal"), "/run/fixture", "image")
                if number > 4:
                    with self.assertRaises(ValueError):
                        launch(dict(config, identity="spiffe://uio/ms-01"), "/run/fixture", "image")
                    with self.assertRaises(ValueError):
                        launch(dict(config, db_user="uio_admin"), "/run/fixture", "image")


    @patch.object(owner_runtime.os, "uname", return_value=SimpleNamespace(nodename="mock"), create=True)
    def test_survey_launcher_binds_only_studies_and_dedicated_database(self, _):
        template = (ROOT / "launcher.py.tftpl").read_text()
        source = template.split("%{ if survey ~}", 1)[1].split("%{ endif ~}", 1)[0]
        launch = commercial_command(owner_runtime.docker_command, owner_runtime.require)
        namespace = {"docker_command": launch, "require": owner_runtime.require}
        exec(compile(source, "<survey-launcher>", "exec"), namespace)
        self.assertEqual(namespace["OWNERS"], {"surveys"})
        config = dict(self.config, owner="surveys", db_name="surveys_db", db_user="uio_surveys_app",
                      db_host="uio-qa-surveys.synthetic.us-east-1.rds.amazonaws.com", identity="spiffe://uio/ms-07",
                      hostname="surveys.uio-qa.internal")
        def render(**changes):
            return namespace["docker_command"](dict(config, **changes), "/run/fixture", "pinned")
        args = render()
        self.assertEqual([item for item in args if "_GRPC_HOST=" in item], ["STUDIES_GRPC_HOST=studies.uio-qa.internal"])
        for item in ("STUDIES_GRPC_PORT=9091", "SURVEYS_GRPC_PORT=9091", "SURVEYS_ATTEMPTS_PER_MINUTE=120"):
            self.assertIn(item, args)
        for changes in ({"identity": "spiffe://uio/ms-06"}, {"db_name": "prices_db"}, {"studies": "public.example"}):
            with self.assertRaises(ValueError):
                render(**changes)


class ReleaseRollback(unittest.TestCase):
    def setUp(self):
        directory = self.enterContext(tempfile.TemporaryDirectory())
        self.base = Path(directory)
        self.enterContext(contextlib.chdir(directory))
        self.root = self.base / "persistent"
        self.unit = self.base / "units" / "uio-qa.service"
        self.unit.parent.mkdir()
        self.enterContext(patch.object(owner_operation, "ROOT", self.root))
        self.enterContext(patch.object(owner_operation, "UNIT", self.unit))
        temporary_directory = tempfile.TemporaryDirectory
        self.enterContext(patch.object(owner_operation.tempfile, "TemporaryDirectory",
                                       side_effect=lambda prefix, dir: temporary_directory(prefix=prefix, dir=self.base)))
        self.enterContext(patch.object(owner_operation, "pull_release", return_value="mock-image"))
        self.command = self.enterContext(patch.object(owner_operation, "command", return_value=b""))
        self.config = {
            "owner": "sources-evidence", "instance": "i-synthetic", "image_digest": "sha256:" + "a" * 64,
        }
        for filename in (*owner_operation.RUNTIME_FILES, self.unit.name):
            Path(filename).write_text("candidate", encoding="utf-8")

    def test_early_failure_cleans_owned_paths_even_if_systemd_has_no_unit(self):
        Path("owner_runtime.py").unlink()
        missing_unit = SimpleNamespace(returncode=5, stdout="", stderr="Unit not loaded")
        with patch.object(owner_operation.subprocess, "run", return_value=missing_unit), self.assertRaises(OSError):
            owner_operation.install_release(self.config)
        self.assertFalse(self.root.exists())
        self.assertFalse(self.unit.exists())

    def test_release_requires_docker_health_before_accepting_readiness(self):
        statuses = [SimpleNamespace(stdout="mock-image|starting"), SimpleNamespace(stdout="mock-image|healthy"),
                    SimpleNamespace(returncode=0)]
        with (
            patch.object(owner_operation.subprocess, "run", side_effect=statuses) as run,
            patch.object(owner_operation.time, "sleep") as delay,
            contextlib.redirect_stdout(io.StringIO()),
        ):
            owner_operation.install_release(self.config)
        self.assertEqual(run.call_count, 3)
        delay.assert_called_once_with(4)

    def test_failed_candidate_restores_previous_unit_and_pinned_configuration(self):
        self.root.mkdir()
        original = '{"owner":"sources-evidence","instance":"i-synthetic","image_digest":"prior-pinned"}'
        (self.root / "config.json").write_text(original)
        (self.root / "owner_runtime.py").write_text("previous runner")
        (self.root / "support.py").write_text("previous support")
        self.unit.write_text("previous unit")
        self.command.side_effect = [b"", b"", b"", subprocess.CalledProcessError(1, "candidate start"), b"", b""]
        with patch.object(owner_operation.subprocess, "run"), self.assertRaises(subprocess.CalledProcessError):
            owner_operation.install_release(self.config)
        self.assertEqual((self.root / "config.json").read_text(), original)
        self.assertEqual((self.root / "owner_runtime.py").read_text(), "previous runner")
        self.assertEqual(self.unit.read_text(), "previous unit")
        self.command.assert_called_with(["systemctl", "start", "uio-qa.service"])


if __name__ == "__main__":
    unittest.main()
