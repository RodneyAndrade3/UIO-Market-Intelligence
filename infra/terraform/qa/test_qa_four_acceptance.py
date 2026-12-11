"""Verify the opt-in QA harness without contacting AWS or the QA identity provider."""
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

import qa_four_acceptance as acceptance
import qa_four_api_acceptance as api
from qa_acceptance import AcceptanceError


COMMIT = "a" * 40


class SyntheticFacade:
    def __init__(self):
        self.data = {key: str(uuid4()) for key in ("account_id", "study_id", "outsider_id")}
        self.data.update(commit=COMMIT, token="private-owner-token", outsider_token="private-outsider-token")
        self.ids = api.fixture_ids(self.data["study_id"], COMMIT)
        self.result = {key: str(uuid4()) for key in ("discovery_id", "establishment_id", "receipt_id", "csv_item_id")}
        self.read_as_foreigner = 404
        self.synthetic = True
        self.created = False
        self.reviewed = False
        self.imported = False
        self.published = False
        self.writes = 0
        self.receipt = {
            "commandId": self.ids["publish"], "studyId": self.data["study_id"], "type": "ESTABLISHMENT",
            "receiptId": self.result["receipt_id"], "appliedAt": "2026-11-20T00:00:00Z", "appliedCount": 1,
            "items": [{"evidenceId": self.ids["manual_item"], "evidenceVersion": 2,
                       "ownerRecordId": self.result["establishment_id"]}],
        }

    def __call__(self, method, path, session=None, key=None, payload=None, *, headers=None):
        if path == "/api/v1/account":
            if session is None:
                return 401, {}, None
            account = self.data["account_id"] if session == self.data["token"] else self.data["outsider_id"]
            return 200, {"accountId": account, "roles": ["STUDY_OWNER"]}, None
        if session == self.data["outsider_token"]:
            return self.read_as_foreigner, {}, None
        expected = "/api/v1/studies/" + self.data["study_id"]
        if not path.startswith(expected):
            raise AssertionError("wrong study")
        if method != "GET":
            self.writes += 1
            if headers["X-Study-Scope"] != "synthetic:quito-pilot":
                raise AssertionError("missing synthetic study fence")
        route = path[len(expected):]
        center = {"latitude": -0.2202, "longitude": -78.5123}
        if route == "/geography/scope":
            return 200, {"synthetic": self.synthetic, "studyId": self.data["study_id"], "state": "Draft",
                         "maxRadiusM": 500, "center": center, "activityCode": "cafeteria",
                         "revision": {"scopeReference": "synthetic:quito-pilot", "scopeVersion": 1,
                                      "studyVersion": 1, "controlEpoch": 1}}, None
        if route.startswith("/geography/discoveries"):
            recorded = {"id": self.result["discovery_id"], "outcome": "SUCCEEDED", "studyId": self.data["study_id"],
                        "query": {"center": center, "radiusM": 500, "activityCode": "cafeteria"},
                        "source": {"provider": "synthetic-local", "synthetic": True},
                        "coverage": {"outboundRequests": 0, "outboundRequestLimit": 0},
                        "matches": [{"featureId": name, "distanceM": 100, "establishmentId": str(uuid4())}
                                    for name in ("cafe-1", "cafe-2", "campus-1")]}
            if not self.created:
                if key != self.ids["discover"]:
                    raise AssertionError("unstable discovery key")
                self.recorded = recorded
                self.created = True
                return 201, self.recorded, None
            return 200, self.recorded, "true"
        if route.startswith("/evidence/sources/"):
            return 200, {"id": route.split("/")[-1], "version": 1, "rights": payload["rights"]}, None
        if route.startswith("/evidence/items/"):
            self.reviewed |= route.endswith("/review")
            return 200, {"current": {"id": self.ids["manual_item"], "sourceId": self.ids["manual_source"],
                                     "version": 2 if self.reviewed else 1,
                                     "review": "VERIFIED" if self.reviewed else "PENDING",
                                     "value": {"establishment": {"name": "Synthetic QA cafe " + self.ids["manual_item"]}}}}, None
        if route.startswith("/evidence/imports/"):
            if method == "PUT":
                if not isinstance(payload, bytes) or not route.endswith("&type=PRICE"):
                    raise AssertionError("fixture must import a typed CSV")
                if self.recorded["matches"][0]["establishmentId"].encode() not in payload:
                    raise AssertionError("CSV must reference a real synthetic candidate")
            self.imported |= route.endswith("/confirm")
            return 200, {"id": self.ids["csv_batch"], "type": "PRICE",
                         "state": "CONFIRMED" if self.imported else "PREPARED",
                         "rows": [{"value": {"price": {"amount": None}}}],
                         "evidenceIds": [self.result["csv_item_id"]] if self.imported else []}, None
        if route.startswith("/evidence/publications/"):
            self.published |= route.endswith("/dispatch")
            return 200 if self.published else 202, {
                "commandId": self.ids["publish"], "targetId": self.ids["manual_item"], "type": "ESTABLISHMENT",
                "state": "CONFIRMED" if self.published else "PENDING", "receipt": self.receipt if self.published else None,
            }, None
        if route == "/geography/establishments/" + self.result["establishment_id"]:
            return 200, {"id": self.result["establishment_id"], "studyId": self.data["study_id"], "version": 1,
                         "name": "Synthetic QA cafe " + self.ids["manual_item"], "origin": "PUBLISHED_EVIDENCE"}, None
        raise AssertionError("unrecognized operation")


class FourServiceAcceptanceTest(unittest.TestCase):
    def test_first_run_and_partial_or_full_retry_reuse_same_resources(self):
        facade = SyntheticFacade()
        self.assertEqual(api.exercise(facade, facade.data), facade.result)
        self.assertEqual(api.exercise(facade, facade.data), facade.result)
        self.assertEqual(facade.receipt["items"][0]["evidenceVersion"], 2)

    def test_foreign_access_and_non_synthetic_scope_stop_before_writes(self):
        for change, failure in (("read_as_foreigner", "foreign_scope_exposed"), ("synthetic", "approved_synthetic_scope_changed")):
            with self.subTest(change=change):
                facade = SyntheticFacade()
                setattr(facade, change, 200 if change == "read_as_foreigner" else False)
                with self.assertRaisesRegex(ValueError, failure):
                    api.exercise(facade, facade.data)
                self.assertEqual(facade.writes, 0)

    def test_fixture_requires_write_approval_distinct_account_and_same_study(self):
        fixture = {"email": "owner@example.test", "subject": str(uuid4()), "account_id": str(uuid4()),
                   "study_id": str(uuid4()), "publishable_key": "sb_publishable_example"}
        outsider = {"email": "observer@example.test", "subject": str(uuid4()), "account_id": str(uuid4()), "password": "private"}
        document = {"allow_synthetic_writes": True, "study_id": fixture["study_id"], "outsider": outsider}
        self.assertEqual(acceptance.checked_outsider(json.dumps(document), fixture)["publishable_key"],
                         fixture["publishable_key"])
        for variant in ({**document, "allow_synthetic_writes": False}, {**document, "study_id": str(uuid4())},
                        {**document, "outsider": {**outsider, "account_id": fixture["account_id"]}}):
            with self.subTest(variant=variant):
                with self.assertRaises(AcceptanceError):
                    acceptance.checked_outsider(json.dumps(variant), fixture)

    def test_load_is_read_only_and_collects_no_fixture_ids(self):
        facade = SyntheticFacade()
        result = api.exercise(facade, facade.data)
        before = facade.writes

        def bounded(folder, suite, endpoints, sample, verify, **limits):
            self.assertEqual((limits["duration"], limits["rps"], limits["workers"], limits["max_p95_seconds"]),
                             (20, 4, 4, 2))
            for index, endpoint in enumerate(endpoints):
                sample(index, endpoint)
            metrics = {endpoint: {"requests": 20, "p50Seconds": .1, "p95Seconds": .2, "maximumSeconds": .3,
                                  "unexpectedErrors": 0} for endpoint in endpoints}
            report = {"targetRequestsPerSecond": 4, "maximumRequests": 80, "plannedSeconds": 20, "elapsedSeconds": 20,
                      "actualRequests": 80, "maximumConcurrency": 4, "unexpectedErrors": 0, "maxP95SecondsPerOperation": 2,
                      "operations": metrics, "passed": True, "samples": []}
            (folder / "load.json").write_text(json.dumps(report), encoding="utf-8")

        from contextlib import nullcontext
        from types import SimpleNamespace
        with tempfile.TemporaryDirectory() as temp, \
                patch.dict("sys.modules", {"load_workload": SimpleNamespace(run_load=bounded)}), \
                patch("qa_four_api_acceptance.tempfile.TemporaryDirectory", return_value=nullcontext(temp)):
            report = acceptance.checked_load(api.load_reads(facade, {**facade.data, "resource_ids": result}))
        self.assertTrue(acceptance.within_load_limits(report))
        self.assertEqual(facade.writes, before)
        self.assertTrue(all(value not in json.dumps(report) for value in result.values()))
        report["operations"]["evidence_item"]["p95Seconds"] = 2.1
        self.assertFalse(acceptance.within_load_limits(report))

    def test_live_acceptance_checks_the_running_baseline_digests(self):
        account = "000000004171"
        digests = {owner: "sha256:" + str(i) * 64 for i, owner in enumerate(acceptance.OWNERS, start=1)}
        active = {"environment": "qa", "expected_account_id": account, "enable_application_release": True,
                  "enable_qa_four_service_gateway": True, "qa_auth": {"issuer": "https://fixture.invalid/auth/v1"},
                  "app_digests": {owner: digests[owner] for owner in acceptance.BASE_OWNERS}}
        four = {"environment": "qa", "expected_account_id": account, "source_commit": COMMIT, "app_digests": digests}
        env = {"GITHUB_REF": "refs/heads/qa", "GITHUB_SHA": COMMIT,
               "UIO_QA_ACCOUNT_ID": account, "UIO_QA_RELEASE_BUCKET": "uio-qa-recovery-test",
               "UIO_QA_RELEASE_MANIFEST_KEY": acceptance.BASELINE, "UIO_QA_EXPANSION_MANIFEST_KEY": acceptance.MANIFEST}
        with patch.dict("os.environ", env), patch.object(acceptance, "read_object", side_effect=[active, four]):
            self.assertEqual(acceptance.release(COMMIT), (account, digests, active["qa_auth"]["issuer"]))
        drift = {**active, "app_digests": {**active["app_digests"], "studies": "sha256:" + "f" * 64}}
        with patch.dict("os.environ", env), patch.object(acceptance, "read_object", side_effect=[drift, four]):
            with self.assertRaisesRegex(AcceptanceError, "accepted_four_service_release_mismatch"):
                acceptance.release(COMMIT)

    def test_sanitized_reports_fail_before_deployment_or_fixture_when_ref_is_wrong(self):
        with patch.dict("os.environ", {"GITHUB_REF": "refs/heads/main", "GITHUB_SHA": COMMIT,
                                       "UIO_QA_ACCOUNT_ID": "123456789012", "UIO_QA_RELEASE_BUCKET": "uio-qa-recovery-test",
                                       "UIO_QA_RELEASE_MANIFEST_KEY": acceptance.BASELINE,
                                       "UIO_QA_EXPANSION_MANIFEST_KEY": acceptance.MANIFEST}), \
                patch("qa_four_acceptance.read_object") as read, tempfile.TemporaryDirectory() as temp:
            report = acceptance.verify(COMMIT, "private-fixture-password", "")
            acceptance.write_reports(Path(temp), report)
            self.assertEqual(report["error"], "approved_four_service_qa_required")
            read.assert_not_called()
            for artifact in Path(temp).iterdir():
                self.assertNotIn("private-fixture-password", artifact.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()

