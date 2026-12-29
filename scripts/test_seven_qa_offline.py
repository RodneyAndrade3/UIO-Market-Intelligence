"""Offline MS-01 through MS-07 checks with no cloud, authentication or network dependencies."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4
from zipfile import ZipFile

import test_seven_qa as gate
import qa_seven_probe as probe


def identity():
    return dict(email=str(uuid4()) + "@example.invalid", password="dummy-password",
                account_id=str(uuid4()), subject=str(uuid4()))


def fixtures():
    seed = dict(environment="qa", study_version=2, control_epoch=3, **{k: str(uuid4()) for k in gate.IDS})
    owner = dict(**identity(), publishable_key="sb_publishable_synthetic", study_id=seed["study_id"],
                 idempotency_key=str(uuid4()), request=dict(geographicReference="synthetic:quito-pilot",
                 geographicVersion=1, proposedAudience="fixture", businessIdea="fixture", objective="fixture"))
    other = dict(study_id=seed["study_id"], allow_synthetic_writes=True, outsider=identity())
    return {"UIO_QA_ACCEPTANCE_FIXTURE": json.dumps(owner), "UIO_QA_FOUR_SERVICE_FIXTURE": json.dumps(other),
            "UIO_QA_SEVEN_FIXTURE": json.dumps(seed)}


class TestSeven(unittest.TestCase):
    def setUp(self):
        self.env = fixtures()
        self.users, self.seed = gate.checked_fixtures(self.env)
        self.tokens = ["owner-token", "other-token"]
        self.accounts = [user["account_id"] for user in self.users]
        self.data = dict(tokens=self.tokens, seed=self.seed, accounts=self.accounts)
        self.instances = {svc: f"i-{i:017x}" for i, svc in enumerate(gate.SERVICES)}
        self.images = {svc: f"sha256:{i:064x}" for i, svc in enumerate(gate.SERVICES)}
        self.folder = self.enterContext(tempfile.TemporaryDirectory())
        self.report = Path(self.folder) / "seven-acceptance.json"
        self.enterContext(patch("load_workload.time.sleep"))
        self.login = self.enterContext(patch.object(gate, "sign_in", side_effect=self.tokens))
        self.host = self.enterContext(patch.object(gate, "host_test"))
        self.calls = []

    def request(self, method, path, token, *, headers=None):
        self.assertEqual(method, "GET")
        self.calls.append((token, path))
        if token is None:
            return 401, {}, None
        if path == "/api/v1/account":
            return 200, dict(accountId=self.accounts[self.tokens.index(token)], roles=["STUDY_OWNER"]), None
        s = self.seed
        study = s["study_id"]
        if path == "/api/v1/studies":
            row = dict(id=study, ownerAccountId=self.accounts[0], synthetic=True)
            return 200, dict(studies=[row] if token == self.tokens[0] else []), None
        root = "/api/v1/studies/" + study + "/"
        self.assertTrue(path.startswith(root))
        key = path[len(root):]
        if key.startswith("evidence/"):
            self.assertEqual(headers, {"X-Study-Version": "2", "X-Study-Control-Epoch": "3",
                                       "X-Study-Scope": "synthetic:quito-pilot", "X-Study-Scope-Version": "1"})
        if token == self.tokens[1]:
            return 404, {}, None
        body = {
            "geography/scope": dict(studyId=study, synthetic=True, activityCode="cafeteria", maxRadiusM=500,
                center=dict(latitude=-0.2202, longitude=-78.5123),
                revision=dict(scopeReference="synthetic:quito-pilot", scopeVersion=1, controlEpoch=3, studyVersion=2)),
            "evidence/items/" + s["item_id"]: dict(current=dict(id=s["item_id"], studyId=study, review="VERIFIED")),
            "prices": dict(studyId=study, items=[dict(priceId=s["price_id"])]),
            "suppliers": dict(studyId=study, suppliers=[dict(supplierId=s["supplier_id"])]),
            "surveys/" + s["survey_id"]: dict(studyId=study, id=s["survey_id"]),
        }
        return 200, body[key], None

    def exercise(self, request=None):
        return probe.exercise(request or self.request, self.data, scratch=self.folder)

    def invoke(self, approved_sha=lambda: "b" * 40):
        return gate.verify(self.instances, self.images, "synthetic", (self.users, self.seed), self.folder, approved_sha)

    def test_read_only_acceptance_and_sanitized_evidence(self):
        self.host.return_value = {**self.exercise(), "token": "must-not-log"}
        result = self.invoke()
        self.assertEqual(self.host.call_args.args[:2], (self.instances["accounts-access"], "seven_api"))
        self.assertNotIn("dummy-password", json.dumps(self.host.call_args.args[2]))
        self.assertEqual(result["status"], "passed")
        self.assertEqual(result["source_commit"], "b" * 40)
        self.assertEqual(result["load"]["actualRequests"], 105)
        self.assertEqual(set(result["load"]["operations"]), set(probe.OPERATIONS))
        paths = {path for token, path in self.calls if token is None}
        self.assertEqual(len(paths), 7)
        for path in paths:
            self.assertEqual(self.calls.count((self.tokens[1], path)), 1)
            self.assertEqual(self.calls.count((self.tokens[0], path)), 16)
        saved = self.report.read_text(encoding="utf-8")
        self.assertEqual(json.loads(saved), result)
        for value in (*self.accounts, *self.tokens, *(self.seed[k] for k in gate.IDS), "dummy-password", "must-not-log"):
            self.assertNotIn(value, saved)

    def test_missing_or_invalid_fixtures(self):
        for key in self.env:
            with self.subTest(missing=key), self.assertRaises(gate.AcceptanceError):
                gate.checked_fixtures({k: v for k, v in self.env.items() if k != key})
        for key, value in (("environment", "local"), ("study_version", True), ("control_epoch", 0),
                           ("study_id", str(uuid4())), ("price_id", "../"), ("item_id", "0" * 32),
                           ("survey_id", self.seed["supplier_id"]), ("report_id", str(uuid4()))):
            with self.subTest(key=key), self.assertRaises(gate.AcceptanceError):
                seed = json.loads(self.env["UIO_QA_SEVEN_FIXTURE"])
                seed[key] = value
                gate.checked_fixtures(dict(self.env, UIO_QA_SEVEN_FIXTURE=json.dumps(seed)))
        other = json.loads(self.env["UIO_QA_FOUR_SERVICE_FIXTURE"])
        other["outsider"]["account_id"] = self.accounts[0]
        with self.assertRaises(gate.AcceptanceError):
            gate.checked_fixtures(dict(self.env, UIO_QA_FOUR_SERVICE_FIXTURE=json.dumps(other)))

    def test_inventory_must_be_exact_and_sessions_distinct(self):
        for replaced in ({"analysis": "i-" + "f"*17}, {"surveys": self.instances["studies"]}):
            with patch.dict(self.instances, replaced), self.assertRaises(gate.AcceptanceError):
                self.invoke()
        with patch.dict(self.images), self.assertRaises(gate.AcceptanceError):
            del self.images["surveys"]
            self.invoke()
        self.login.assert_not_called()
        self.login.side_effect = ["same", "same"]
        with self.assertRaises(gate.AcceptanceError):
            self.invoke()
        self.host.assert_not_called()

    def test_denials_and_resource_binding(self):
        owner, other = self.tokens
        for token, target, status, update in (
                (None, "prices", 200, {}), (other, "studies", 200, {"studies": [
                    dict(id=self.seed["study_id"], ownerAccountId=self.accounts[1])]}),
                (other, "suppliers", 200, {}), (other, "surveys/", 403, {}), (other, "prices", 503, {}),
                (owner, "account", 200, {"accountId": self.accounts[1]}),
                (owner, "scope", 200, {"maxRadiusM": 3000}), (owner, "scope", 200, {"synthetic": False}),
                (owner, "evidence/", 200, {"current": {"id": self.seed["item_id"],
                    "studyId": self.seed["study_id"], "review": "PENDING"}}),
                (owner, "prices", 200, {"items": []}), (owner, "suppliers", 200, {"studyId": str(uuid4())}),
                (owner, "surveys/", 200, {"id": str(uuid4())})):
            def altered(method, path, actor, **kwargs):
                actual, body, _ = self.request(method, path, actor, **kwargs)
                if actor == token and target in path:
                    return status, {**body, **update}, None
                return actual, body, None

            with self.subTest(token=token, target=target), self.assertRaises(ValueError):
                self.exercise(altered)

    def test_stale_revision_is_rejected_before_load(self):
        self.seed["control_epoch"] += 1
        with self.assertRaisesRegex(ValueError, "scope_mismatch"):
            self.exercise()

    def test_host_and_issuer_are_checked_before_opening_api(self):
        data = dict(digest=self.images["accounts-access"], issuer="approved")
        config = {"hostname": "accounts-access.uio-qa.internal"}
        bundle = {"application": json.dumps({"uio": {"auth": {"issuer": "other"}}})}
        with patch.object(probe.json, "load", return_value=data), \
                patch.object(probe, "pinned_bundle", return_value=bundle) as pinned, \
                patch.object(probe, "client") as client, patch.object(Path, "read_text") as read:
            read.return_value = json.dumps({"hostname": "other"})
            with self.assertRaisesRegex(ValueError, "gateway_hostname"):
                probe.main()
            pinned.assert_not_called()
            read.return_value = json.dumps(config)
            with self.assertRaisesRegex(ValueError, "issuer_binding"):
                probe.main()
            pinned.assert_called_once_with("accounts-access", config, self.images["accounts-access"])
            client.assert_not_called()

    def test_load_fails_on_repeated_errors(self):
        def outage(method, path, token, **kwargs):
            if len(self.calls) >= 21:
                return 503, {}, None
            return self.request(method, path, token, **kwargs)

        with self.assertRaises(AssertionError):
            self.exercise(outage)

    def test_rejects_incomplete_or_invalid_load(self):
        sample = self.exercise()
        for key, value in (("actualRequests", 104), ("passed", False), ("operations", {}), ("unexpectedErrors", False)):
            with self.subTest(key=key), self.assertRaises(gate.AcceptanceError):
                gate.checked_measurements({**sample, key: value})
        row = sample["operations"]["surveys"]
        for key, value in (("requests", 14), ("unexpectedErrors", 1), ("p95Seconds", float("nan")),
                           ("p95Seconds", 2.01), ("p95Seconds", -1), ("p95Seconds", True)):
            with patch.dict(row, {key: value}), self.assertRaises(gate.AcceptanceError):
                gate.checked_measurements(sample)

    def test_release_must_stay_approved(self):
        self.host.return_value = self.exercise()
        heads = iter(["a" * 40, "b" * 40])
        with self.assertRaises(gate.AcceptanceError):
            self.invoke(lambda: next(heads))
        self.assertEqual(json.loads(self.report.read_text()), {"status": "failed", "stage": "private_e2e_and_load"})

    def test_standalone_probe_sanitizes_bad_input(self):
        path = Path(self.folder) / "probe.py"
        path.write_bytes(gate.host_source())
        with ZipFile(path) as bundle:
            self.assertEqual(set(bundle.namelist()), {"qa_api_acceptance.py", "load_workload.py", "__main__.py"})
        result = subprocess.run([sys.executable, "-I", str(path)], input=b"dummy-password",
                                cwd=self.folder, capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stderr, b"")
        self.assertEqual(json.loads(result.stdout), {"error": "seven_service_probe_failed"})


if __name__ == "__main__":
    unittest.main()
