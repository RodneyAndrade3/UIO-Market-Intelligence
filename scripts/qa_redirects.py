"""Produce local SCRUM-62 review files from a signed QA APK. Never writes to a service."""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
from xml.etree import ElementTree as ET

PACKAGE = "ec.uio.marketintelligence"
NS = "{http://schemas.android.com/apk/res/android}"
WINDOWS = "http://127.0.0.1:43821/access/windows"
ANDROID_PATH = "/access/android"
# Supabase globs: literal question mark, then 64 single-character positions.
# Both native clients independently require the exact random lowercase hex value.
STATE = "[?]state=" + "?" * 64
PREVIEW_HOST = "login.example.test"


def hostname(origin, preview):
    match = re.fullmatch(r"https://((?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63})", origin)
    if not match or len(match[1]) > 253:
        raise ValueError("Expected an exact lowercase HTTPS origin without port or path")
    host = match[1]
    if preview:
        if host != PREVIEW_HOST:
            raise ValueError("Preview requires the synthetic Android host")
    elif host.split(".")[-1] in {"test", "invalid", "example", "local", "localhost"} or (
            ".".join(host.split(".")[-2:]) in {"example.com", "example.net", "example.org", "supabase.co"}):
        raise ValueError("A project-controlled QA host is required")
    return host


def verify_manifest(xml, host):
    root = ET.fromstring(xml)
    if root.get("package") != PACKAGE:
        raise ValueError("Unexpected APK package")
    activities = root.findall("./application/activity")
    filters = [f for activity in activities for f in activity.findall("intent-filter")
               if f.get(NS + "autoVerify") == "true"]
    if len(filters) != 1:
        raise ValueError("Expected one verified App Link filter")
    link = filters[0]
    main = next(a for a in activities if link in a)
    data = link.findall("data")
    expected = {NS + "scheme": "https", NS + "host": host, NS + "path": ANDROID_PATH}
    if (main.get(NS + "name") not in {".MainActivity", PACKAGE + ".MainActivity"}
            or main.get(NS + "exported") != "true"
            or [a.get(NS + "name") for a in link.findall("action")] != ["android.intent.action.VIEW"]
            or {c.get(NS + "name") for c in link.findall("category")} != {
                "android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"}
            or len(data) != 1 or data[0].attrib != expected):
        raise ValueError("APK does not match the requested Android callback")


def fingerprint(report):
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]{64})\s*$",
                         report, re.MULTILINE)
    if len(digests) != 1:
        raise ValueError("Expected exactly one signing certificate")
    return ":".join(re.findall("..", digests[0].upper()))


def prepare(issuer, web, android, manifest, report, preview=False):
    if not re.fullmatch(r"https://[a-z0-9]{20}\.supabase\.co", issuer):
        raise ValueError("Invalid Supabase project URL")
    hostname(web, preview)
    host = hostname(android, preview)
    verify_manifest(manifest, host)
    links = [{"relation": ["delegate_permission/common.handle_all_urls"], "target": {
        "namespace": "android_app", "package_name": PACKAGE,
        "sha256_cert_fingerprints": [fingerprint(report)]}}]
    redirects = {
        "mode": "synthetic-only" if preview else "qa-review-only",
        "google_and_entra_web_redirect_uri": issuer + "/auth/v1/callback",
        "supabase_additional_redirect_patterns": [
            web + "/access/callback", web + "/access/confirmed", android + ANDROID_PATH + STATE,
            WINDOWS + STATE],
        "asset_links_url": android + "/.well-known/assetlinks.json",
        "webview_origins_for_api_review": ["https://localhost", "https://tauri.localhost"],
    }
    return redirects, links


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--sdk", required=True, type=Path)
    parser.add_argument("--issuer", required=True)
    parser.add_argument("--web", required=True)
    parser.add_argument("--android", required=True)
    parser.add_argument("--preview", action="store_true")
    args = parser.parse_args()
    tools = args.sdk.resolve() / "cmdline-tools/latest"
    signer = args.sdk.resolve() / "build-tools/36.0.0/lib/apksigner.jar"
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if os.getenv("JAVA_HOME") else "java"

    def inspect(*command):
        return subprocess.check_output([java, *command], text=True, timeout=45)

    apk = str(args.apk.resolve(strict=True))
    report = inspect("-jar", str(signer), "verify", "--print-certs", apk)
    manifest = inspect("-Dcom.android.sdklib.toolsdir=" + str(tools), "-classpath",
                       str(tools / "lib/apkanalyzer-classpath.jar"),
                       "com.android.tools.apk.analyzer.ApkAnalyzerCli", "manifest", "print", apk)
    redirects, links = prepare(args.issuer, args.web, args.android, manifest, report, args.preview)
    target = Path(__file__).resolve().parents[1] / ".local" / "scrum-62" / redirects["mode"]
    target.mkdir(parents=True, exist_ok=True)
    for name, payload in (("redirects.json", redirects), ("assetlinks.json", links)):
        (target / name).write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    print(f"Review files only: {target}")


if __name__ == "__main__":
    main()
