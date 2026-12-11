"""Check that the demo uses the existing synthetic profile and keeps keys out of Docker arguments."""

from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT), str(ROOT.parents[1] / "qa" / "runtime-ec2")]

from run_owner import application, docker_args


class TestOwner(unittest.TestCase):
    def setUp(self):
        self.config = {
            "owner": "studies",
            "domain": "demo.uio.internal",
            "hostname": "studies.demo.uio.internal",
            "db_host": "database.example.test",
            "db_name": "studies_db",
            "db_user": "studies_app",
            "repository": "example.test/uio/demo/studies",
            "release": {"image_digest": "sha256:" + "a" * 64},
        }
        self.bundle = {key: "fixture" for key in ("tlsCert", "tlsKey", "caCert", "rdsCa", "dbPassword")}

    def test_database_bundle_and_synthetic_profile(self):
        files = application(self.config, self.bundle)
        self.assertIn("sslmode=verify-full", files["application"])
        args = docker_args(self.config, "/run/uio-demo/example")
        self.assertIn("UIO_ENVIRONMENT=test-demo", args)
        self.assertIn("UIO_DELIVERY_ENABLED=false", args)
        self.assertIn("9091:9091", args)
        self.assertIn("127.0.0.1:8080:8080", args)
        self.assertNotIn("fixture", args)

    def test_facade_https_and_private_gateway_configuration(self):
        self.config.update(owner="accounts-access", hostname="accounts-access.demo.uio.internal")
        self.bundle.update(issuer="https://identity.example.test/auth/v1",
                           jwksUri="https://identity.example.test/auth/v1/.well-known/jwks.json",
                           publishableKey="synthetic-key")
        self.assertIn("certificate-private-key", application(self.config, self.bundle)["application"])
        args = docker_args(self.config, "/run/uio-demo/example")
        self.assertIn("UIO_EVIDENCE_HOST=sources-evidence.demo.uio.internal", args)
        self.assertIn("UIO_GEOGRAPHY_HOST=geography-competition.demo.uio.internal", args)
        self.assertNotIn("9091:9091", args)
