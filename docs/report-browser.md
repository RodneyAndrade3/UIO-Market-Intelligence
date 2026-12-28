# Private report review and PDF checks (SCRUM-72)

Open Informe privado on a synthetic Quito pilot study (500 m). First assess the
current evidence in Brechas de información. A missing or disabled gateway, an
outdated analysis or a loss of access prevents the client from displaying an
unverified report. Consult the latest version after an uncertain write before
retrying. The client keeps owner notes separate from the evidence, requires
explicit review and shows the approved SHA-256 alongside the revision number.

The authenticated gateway issues short-lived single-transfer tickets and checks
source rights during transfer. The client checks the byte count, PDF signature
and SHA-256 before initiating a save. It never places a ticket in a URL or
browser storage. On cancellation it requests revocation if still authenticated.
After logout an unused ticket expires on the server in at most five minutes.
See [the gateway limits](../services/accounts-access/README.md#private-report-gateway-scrum-72).

## Running the checks

Follow [the dashboard fixture](../scripts/gap-journey.md) through its test builds
for web and native mode. Keep its synthetic origins, default pilot and disabled
external catalog. Do not distribute those builds.

- `node scripts/dashboard_surveys.cjs --synthetic --reports` runs the isolated
  Client Browser CI scenario without service credentials.
- `python scripts/test_report_journey.py --offline` checks and builds MS-01
  through MS-09, then starts local services with disposable PostgreSQL stores
  and synthetic identities. MS-09 uses the MS-02 Gradle wrapper. Omit
  `--offline` for an empty dependency cache. Use `--no-build` only with current
  bootJar outputs for all nine services.

The service journey exercises MS-05 price publication, the authorized MS-04
projection and the MS-08 analysis before creating a private report. It checks
wrong owners, edits, digest mismatches, historical versions, PDF integrity,
replay, revocation and loss of source rights. Chromium creates fresh studies
for the owner review and download journey. The test does not assess load or
the correctness of the PDF layout.

Chromium uses the web bundle at 1280 px and the native bundle at 390 and 1366 px.
The simulated Android origin exercises a mock Capacitor document picker,
including cancellation and retry. The browser and Windows runs exercise a
short-lived Blob URL. Both native simulations use the Windows CSP. They do
not verify device storage or an installed WebView. The Android app uses the
system document picker and never accepts a destination from JavaScript.
The owner controls the downloaded file. The pilot does not provision S3.
