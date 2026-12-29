"""Offline contract tests. Never resolve an AWS identity or contact a real issuer."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

import test_ten_qa as gate
import qa_ten_probe as probe


def identity():
    return {"email": str(uuid4()) + "@example.invalid", "password": "dummy-password",
            "account_id": str(uuid4()), "subject": str(uuid4())}


def fixture():
    seed = dict(environment="qa", auditor=identity(), **{name: str(uuid4()) for name in gate.IDS},
                **{key: 1 for key in gate.VERSIONS})
    owner = dict(**identity(), publishable_key="sb_publishable_synthetic", study_id=seed["study_id"],
                 idempotency_key=str(uuid4()), request=dict(geographicReference="synthetic:quito-pilot",
                 geographicVersion=1, proposedAudience="fixture", businessIdea="fixture", objective="fixture"))
    other = dict(study_id=seed["study_id"], allow_synthetic_writes=True, outsider=identity())
    return {"UIO_QA_ACCEPTANCE_FIXTURE": json.dumps(owner),
            "UIO_QA_FOUR_SERVICE_FIXTURE": json.dumps(other), "UIO_QA_TEN_FIXTURE": json.dumps(seed)}


class TestTen(unittest.TestCase):
    def setUp(self):
        self.env = fixture()
        self.users, self.seed = gate.checked_fixtures(self.env)
        self.tokens = ["owner", "other", "auditor"]
        self.ids = [u["account_id"] for u in self.users]
        self.data = dict(tokens=self.tokens, seed=self.seed, accounts=self.ids)
        self.instances = {svc: f"i-{i:017x}" for i, svc in enumerate(gate.SERVICES)}
        self.images = {svc: f"sha256:{i:064x}" for i, svc in enumerate(gate.SERVICES)}
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)

    def request(self, method, path, token, *, headers=None):
        if method != "GET":
            raise AssertionError("read-only")
        s, study = self.seed, self.seed["study_id"]
        if token is None:
            return 401, {}, None
        if path == "/api/v1/account":
            role = "ADMIN" if token == "auditor" else "STUDY_OWNER"
            return 200, dict(accountId=self.ids[self.tokens.index(token)], roles=[role]), None
        if path.startswith("/api/v1/audit/"):
            if token != "auditor":
                return 404, {}, None
            if path == "/api/v1/audit/access":
                return 200, {"available": True}, None
            if path == "/api/v1/audit/events/" + s["event_id"]:
                return 200, dict(eventId=s["event_id"], environment="QA", resourceId=study, resourceKind="STUDY",
                                 result="SUCCESS", action="READ", actorId=self.ids[0], occurredAt="", correlationId=""), None
        if token != "owner":
            return 404, {}, None
        if path == "/api/v1/studies":
            return 200, dict(studies=[dict(id=study, ownerAccountId=self.ids[0], synthetic=True)]), None
        if not path.startswith("/api/v1/studies/" + study + "/"):
            raise AssertionError("incorrect path")
        key = path.split(study + "/")[1]
        if key != "geography/scope" and (headers or {}).get("X-Study-Version") != "1":
            raise AssertionError("missing pins")
        body = {"geography/scope": dict(studyId=study, synthetic=True, activityCode="cafeteria", maxRadiusM=500,
                revision=dict(scopeReference="synthetic:quito-pilot", scopeVersion=1, controlEpoch=1, studyVersion=1)),
                "evidence/items/" + s["item_id"]: dict(current=dict(id=s["item_id"], review="VERIFIED")),
                "prices": dict(items=[dict(priceId=s["price_id"])]),
                "suppliers": dict(suppliers=[dict(supplierId=s["supplier_id"])]),
                "surveys/" + s["survey_id"]: dict(id=s["survey_id"]),
                "analysis/gaps?studyVersion=1&evidenceVersion=1":
                    dict(plan=dict(cut=dict(key=dict(studyId=study, studyVersion=1, evidenceVersion=1)))),
                "reports/last": dict(reportId=s["report_id"], status="REVIEWED", current=dict(version=1))}[key]
        return 200, body, None

    def invoke(self):
        return gate.verify(self.instances, self.images, "synthetic", (self.users, self.seed),
                           self.temp.name, lambda: "b" * 40)

    def test_probe_and_gate(self):
        with patch("load_workload.time.sleep"):
            measured = probe.exercise(self.request, self.data, scratch=self.temp.name)
        measured["token"] = "must-not-log"
        with patch.object(gate, "sign_in", side_effect=self.tokens), patch.object(gate, "host_test", return_value=measured):
            report = self.invoke()
        self.assertEqual(report["load"]["actualRequests"], 100)
        self.assertEqual(report["source_commit"], "b" * 40)
        self.assertEqual(set(report["load"]["operations"]), set(probe.OPERATIONS))
        saved = (Path(self.temp.name) / "ten-acceptance.json").read_text()
        for value in (*self.ids, self.seed["event_id"], "must-not-log", "dummy-password"):
            self.assertNotIn(value, saved)

    def test_malformed_fixtures(self):
        for key, value in (("environment", "main"), ("study_version", True), ("control_epoch", 0),
                           ("event_id", "/etc"), ("study_id", str(uuid4())), ("evidence_version", -1),
                           ("unknown", 1), ("auditor", {k: self.users[0][k] for k in identity()})):
            with self.subTest(key=key), self.assertRaises(gate.AcceptanceError):
                seed = json.loads(self.env["UIO_QA_TEN_FIXTURE"])
                seed[key] = value
                gate.checked_fixtures(dict(self.env, UIO_QA_TEN_FIXTURE=json.dumps(seed)))

    def test_absent_or_shared_host(self):
        self.instances["reports"] = self.instances["analysis"]
        with self.assertRaises(gate.AcceptanceError):
            self.invoke()
        del self.images["reports"]
        with self.assertRaises(gate.AcceptanceError):
            self.invoke()

    def test_private_denial_and_stale_data(self):
        for target, replacement in (("audit/events", (200, {}, None)), ("reports/last", (200, {}, None)),
                                    ("geography/scope", (403, {}, None)), ("suppliers", (503, {}, None))):
            def altered(method, path, token, **kw):
                if target in path and token == ("other" if target == "audit/events" else "owner"):
                    return replacement
                return self.request(method, path, token, **kw)
            with self.subTest(target=target), self.assertRaises((ValueError, KeyError)):
                probe.exercise(altered, self.data, scratch=self.temp.name)

    def test_rejects_incomplete_or_invalid_measurements(self):
        with patch("load_workload.time.sleep"):
            sample = probe.exercise(self.request, self.data, scratch=self.temp.name)
        for key, value in (("actualRequests", 99), ("passed", False), ("operations", {}), ("unexpectedErrors", False)):
            with self.subTest(key=key), self.assertRaises(gate.AcceptanceError):
                gate.checked_measurements({**sample, key: value})
        for latency in (float("nan"), 2.01, -1, True):
            sample["operations"]["audit"]["p95Seconds"] = latency
            with self.assertRaises(gate.AcceptanceError):
                gate.checked_measurements(sample)

    def test_packaged_probe_rejects_invalid_input_without_details(self):
        result = subprocess.run([sys.executable, "-I", "-c", gate.host_source().decode()],
                                input=b'{"bad":"dummy-password"}', cwd=self.temp.name, capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stderr, b"")
        self.assertEqual(json.loads(result.stdout), {"error": "ten_service_probe_failed"})

    def test_change_during_probe_prevents_acceptance(self):
        with patch("load_workload.time.sleep"):
            result = probe.exercise(self.request, self.data, scratch=self.temp.name)
        heads = iter(["a" * 40, "b" * 40])
        with patch.object(gate, "sign_in", side_effect=self.tokens), patch.object(gate, "host_test", return_value=result):
            with self.assertRaises(gate.AcceptanceError):
                gate.verify(self.instances, self.images, "synthetic", (self.users, self.seed),
                            self.temp.name, lambda: next(heads))
        report = json.loads((Path(self.temp.name) / "ten-acceptance.json").read_text())
        self.assertEqual(report["status"], "failed")
        self.assertNotIn("load", report)

    def test_local_event_must_never_qualify_as_qa(self):
        def local_event(method, path, token, **kwargs):
            status, body, _ = self.request(method, path, token, **kwargs)
            if "eventId" in body:
                body["environment"] = "LOCAL"
            return status, body, None

        with self.assertRaisesRegex(ValueError, "audit_scope"):
            probe.exercise(local_event, self.data, scratch=self.temp.name)

    def test_sessions_must_be_distinct(self):
        with patch.object(gate, "sign_in", return_value="duplicate"), patch.object(gate, "host_test") as host:
            with self.assertRaises(gate.AcceptanceError):
                self.invoke()
            host.assert_not_called()


if __name__ == "__main__":
    unittest.main()
