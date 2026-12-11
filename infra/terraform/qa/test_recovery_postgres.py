"""Exercise the restore guard in an isolated PostgreSQL container, without AWS."""
import os
import subprocess
import time
import unittest
from unittest.mock import patch
from pathlib import Path

import recovery


@unittest.skipUnless(os.environ.get("UIO_RECOVERY_POSTGRES_TEST") == "1",
                     "Set UIO_RECOVERY_POSTGRES_TEST=1 for disposable PostgreSQL checks")
class RestoreTargetChecks(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.container = subprocess.run([
            "docker", "run", "--detach", "--rm", "--network", "none",
            "--env", "POSTGRES_HOST_AUTH_METHOD=trust", "postgres:17.7-alpine"
        ], check=True, capture_output=True, text=True).stdout.strip()
        try:
            for _ in range(60):
                # initdb briefly runs a socket-only server before the final server.
                ready = subprocess.run(["docker", "exec", cls.container, "pg_isready", "-h", "127.0.0.1", "-U", "postgres"],
                                       capture_output=True)
                if ready.returncode == 0:
                    cls.query("SELECT 1")
                    return
                time.sleep(1)
            raise RuntimeError("Disposable PostgreSQL did not become ready")
        except BaseException:
            cls.tearDownClass()
            raise

    @classmethod
    def tearDownClass(cls):
        subprocess.run(["docker", "stop", "--time", "5", cls.container],
                       check=True, capture_output=True)

    @classmethod
    def query(cls, sql):
        return subprocess.run([
            "docker", "exec", "-i", cls.container, "psql", "-XqAt", "-U", "postgres",
            "--set=ON_ERROR_STOP=1"
        ], input=sql, check=True, capture_output=True, text=True).stdout.strip()

    def test_empty_database_is_accepted(self):
        self.assertEqual(self.query(recovery.EMPTY_TARGET_SQL), "0")

    def test_non_table_objects_are_rejected_before_decryption(self):
        fixtures = [
            "CREATE VIEW existing AS SELECT 1",
            "CREATE SEQUENCE existing",
            "CREATE FUNCTION existing() RETURNS integer LANGUAGE sql AS 'SELECT 1'",
            "CREATE TYPE existing AS ENUM ('value')",
            "CREATE SCHEMA existing",
            "CREATE EXTENSION hstore",
        ]
        manifest = {"databases": {"studies": {"database": "studies_db"}}}
        for fixture in fixtures:
            with self.subTest(fixture=fixture):
                count = self.query("BEGIN; " + fixture + "; " + recovery.EMPTY_TARGET_SQL + "; ROLLBACK;")
                self.assertGreater(int(count), 0)
                with patch.object(recovery, "verify", return_value=manifest):
                    with patch.object(recovery, "database", return_value=({}, "uio_qa_restore_fixture")):
                        with patch.object(recovery, "run", return_value=count.encode()) as run:
                            with self.assertRaisesRegex(ValueError, "must be empty"):
                                recovery.restore(Path("fixture"), "studies", "restore", Path("key"))
                self.assertEqual(len(run.call_args_list), 1)
                self.assertEqual(run.call_args.args[0][0], "psql")
                self.assertEqual(run.call_args.args[0][-1], recovery.EMPTY_TARGET_SQL)


if __name__ == "__main__":
    unittest.main()
