"""Offline checks for SCRUM-62. All inputs are synthetic."""

from fnmatch import fnmatchcase
import unittest

from qa_redirects import prepare

ISSUER = "https://abcdefghijklmnopqrst.supabase.co"
ORIGIN = "https://login.example.test"
REPORT = "Signer #1 certificate SHA-256 digest: " + "af" * 32 + "\n"
MANIFEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="ec.uio.marketintelligence"><application>
    <activity android:name=".MainActivity" android:exported="true">
    <intent-filter android:autoVerify="true">
    <action android:name="android.intent.action.VIEW"/>
    <category android:name="android.intent.category.BROWSABLE"/>
    <category android:name="android.intent.category.DEFAULT"/>
    <data android:scheme="https" android:host="login.example.test" android:path="/access/android"/>
    </intent-filter></activity></application></manifest>"""


class RedirectTests(unittest.TestCase):
    def test_provider_and_client_destinations_stay_separate(self):
        config, links = prepare(ISSUER, ORIGIN, ORIGIN, MANIFEST, REPORT, True)
        self.assertEqual(config["google_and_entra_web_redirect_uri"], ISSUER + "/auth/v1/callback")
        self.assertEqual(config["supabase_additional_redirect_patterns"][:2],
                         [ORIGIN + "/access/callback", ORIGIN + "/access/confirmed"])
        self.assertEqual(links[0]["target"]["sha256_cert_fingerprints"], [":".join(["AF"] * 32)])
        self.assertEqual(config["asset_links_url"], ORIGIN + "/.well-known/assetlinks.json")

    def test_native_templates_match_only_the_expected_shape(self):
        config, _ = prepare(ISSUER, ORIGIN, ORIGIN, MANIFEST, REPORT, True)
        for target, pattern in zip([ORIGIN + "/access/android", "http://127.0.0.1:43821/access/windows"],
                                   config["supabase_additional_redirect_patterns"][2:], strict=True):
            address = target + "?state=" + "ab" * 32
            self.assertTrue(fnmatchcase(address, pattern))
            for wrong in (address[:-1], address + "&code=1", address.replace("?", "X"),
                          address.replace("/access/", "/other/"), address.replace("state", "extra")):
                self.assertFalse(fnmatchcase(wrong, pattern))

    def test_qa_requires_real_origins_and_matching_host(self):
        web, android = "https://qa.uiomarket.ec", "https://login.uiomarket.ec"
        xml = MANIFEST.replace("login.example.test", "login.uiomarket.ec")
        config, _ = prepare(ISSUER, web, android, xml, REPORT)
        self.assertEqual(config["mode"], "qa-review-only")
        self.assertEqual(config["supabase_additional_redirect_patterns"][0], web + "/access/callback")
        self.assertTrue(config["supabase_additional_redirect_patterns"][2].startswith(android + "/"))
        for bad in (ORIGIN, "http://host.ec", web + "/", web + ":443", web + "?next=1", ISSUER,
                    "https://*.example.net", "https://user@qa.ec", "https://127.0.0.1"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                prepare(ISSUER, bad, android, xml, REPORT)
        with self.assertRaises(ValueError):
            prepare(ISSUER, web, android, MANIFEST, REPORT)

    def test_rejects_mismatched_or_broad_intent_filters(self):
        for original, wrong in (("autoVerify", "ignored"), ("MainActivity", "Other"),
                                ("marketintelligence", "other"), ("BROWSABLE", "OTHER"),
                                ("android:path=", "android:pathPrefix="), ("https", "http"),
                                ("/access/android", "/access/windows"),
                                ("</intent-filter>", "<data/></intent-filter>")):
            with self.subTest(original=original), self.assertRaises(ValueError):
                prepare(ISSUER, ORIGIN, ORIGIN, MANIFEST.replace(original, wrong), REPORT, True)

    def test_rejects_bad_signatures_and_issuer_paths(self):
        for report in ("", REPORT * 2, REPORT[:-3]):
            with self.assertRaises(ValueError):
                prepare(ISSUER, ORIGIN, ORIGIN, MANIFEST, report, True)
        with self.assertRaises(ValueError):
            prepare(ISSUER + "/auth", ORIGIN, ORIGIN, MANIFEST, REPORT, True)


if __name__ == "__main__":
    unittest.main()
