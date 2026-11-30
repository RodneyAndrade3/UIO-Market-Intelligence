import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import recovery
import render_controllers


class RecoveryChecks(unittest.TestCase):
    def fence(self):
        return dict(environment="qa", intakeClosed=True, producersStopped=True,
                    consumersStopped=True, callbacksQuiesced=True,
                    releaseDigests={name: "sha256:" + hashlib.sha256(name.encode()).hexdigest()
                                    for name in ("accounts-access", "studies")},
                    pendingLedgerSha256="a" * 64)

    def test_fence_requires_quiescence_and_release_binding(self):
        recovery.validate_fence(self.fence())
        for key in ("intakeClosed", "consumersStopped", "callbacksQuiesced", "releaseDigests"):
            bad = self.fence()
            bad.pop(key)
            with self.subTest(key=key), self.assertRaises(ValueError):
                recovery.validate_fence(bad)

    def test_manifest_rejects_partial_corrupt_or_foreign_paths(self):
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            manifest = {"environment": "qa", "fence": self.fence(), "databases": {}}
            for name in recovery.OWNERS:
                path = folder / (name + ".dump.age")
                path.write_bytes(b"synthetic encrypted fixture")
                manifest["databases"][name] = {"file": path.name, "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}
            (folder / "manifest.json").write_text(json.dumps(manifest))
            recovery.verify(folder)
            (folder / "accounts.dump.age").write_bytes(b"corrupt")
            with self.assertRaises(ValueError):
                recovery.verify(folder)
            manifest["databases"]["accounts"]["file"] = "../outside"
            (folder / "manifest.json").write_text(json.dumps(manifest))
            with self.assertRaises(ValueError):
                recovery.verify(folder)

    def test_reconciliation_rejects_gaps_duplicates_and_inflight(self):
        ledger = {"environment": "qa", "unacked": 0,
            "events": [{"eventId": "e1"}, {"eventId": "e2"}, {"eventId": "e3"}],
            "pendingEvents": [{"eventId": "e3", "replayArtifactSha256": "b" * 64}], "accepted": [
            {"commandId": "a", "eventId": "e1"}, {"commandId": "b", "eventId": "e2"}],
            "completed": [{"commandId": "a"}],
            "pending": [{"commandId": "b", "replayArtifactSha256": "a" * 64}]}
        self.assertEqual(recovery.reconcile(ledger)["preserved"], 1)
        for fields in ({"unacked": 1}, {"pending": []}, {"pendingEvents": []},
                       {"completed": [{"commandId": "a"}, {"commandId": "a"}]},
                       {"pending": [{"commandId": "b"}]}):
            with self.subTest(fields=fields), self.assertRaises(ValueError):
                recovery.reconcile(dict(ledger, **fields))

    def test_restore_refuses_live_or_nonempty_database(self):
        with patch.object(recovery, "verify", return_value={"databases": {"studies": {"database": "studies_db"}}}):
            with patch.object(recovery, "database", return_value=({}, "studies_db")), self.assertRaises(ValueError):
                recovery.restore(Path("fixture"), "studies", "qa", Path("key"))
            with patch.object(recovery, "database", return_value=({}, "uio_qa_restore_studies")):
                with patch.object(recovery, "run", return_value=b"1"), self.assertRaises(ValueError):
                    recovery.restore(Path("fixture"), "studies", "qa", Path("key"))

    def test_database_enforces_verified_transport(self):
        with patch.object(recovery, "run", return_value=b"studies_db") as run:
            env, _ = recovery.database("qa-studies")
            self.assertEqual(env["PGSSLMODE"], "verify-full")
            self.assertEqual(env["PGSERVICE"], "qa-studies")
            self.assertNotIn("password", str(run.call_args.args))
            self.assertIn("service=qa-studies sslmode=verify-full", run.call_args.args[0])
        with self.assertRaises(ValueError):
            recovery.database("service password=unsafe")

    def test_failed_backup_has_no_completion_manifest(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fence = root / "fence.json"
            fence.write_text(json.dumps(self.fence()))
            destination = root / "backup"
            with patch.object(recovery, "database", return_value=({}, "fixture_db")):
                with patch.object(recovery, "run", side_effect=ValueError("dump failed")):
                    with self.assertRaises(ValueError):
                        recovery.backup({name: name for name in recovery.OWNERS}, fence, destination, "fixture")
            self.assertFalse((destination / "manifest.json").exists())

    def test_restore_is_transactional_and_never_cleans_existing_objects(self):
        manifest = {"databases": {"studies": {"database": "studies_db", "file": "studies.dump.age"}}}
        with patch.object(recovery, "verify", return_value=manifest):
            with patch.object(recovery, "database", return_value=({}, "uio_qa_restore_studies")):
                with patch.object(recovery, "run", side_effect=[b"0", b"", b"", b""]) as run:
                    recovery.restore(Path("fixture"), "studies", "restore", Path("key"))
                    command = run.call_args_list[-1].args[0]
                    self.assertIn("--single-transaction", command)
                    self.assertIn("--exit-on-error", command)
                    self.assertNotIn("--clean", command)


class ControllerChecks(unittest.TestCase):
    def test_csi_overlay_preserves_restricted_file_access(self):
        text = "apiVersion: storage.k8s.io/v1\nkind: CSIDriver\nmetadata:\n  name: secrets-store.csi.k8s.io\nspec:\n  attachRequired: false\n"
        patched = render_controllers.csi_permissions(text)
        self.assertIn("fsGroupPolicy: File", patched)
        with self.assertRaises(ValueError):
            render_controllers.csi_permissions(patched)
        with self.assertRaises(ValueError):
            render_controllers.csi_permissions(text + "\n---\n" + text)

    def test_chart_integrity_fails_before_render(self):
        entry = {"url": "https://example.invalid/chart.tgz", "sha256": "a" * 64}
        with patch("urllib.request.urlopen") as response:
            response.return_value.read.return_value = b"tampered"
            with self.assertRaises(ValueError):
                render_controllers.download(entry)

    def test_controller_placement_and_secret_isolation(self):
        charts = json.loads((Path(__file__).parent / "controllers.json").read_text())
        self.assertFalse(charts["ascp"]["values"]["secrets-store-csi-driver"]["install"])
        self.assertFalse(charts["secrets"]["values"]["syncSecret"]["enabled"])
        for name in ("load-balancer", "metrics", "autoscaler"):
            self.assertEqual(charts[name]["values"]["nodeSelector"], {"uio.example/service": "platform"})
