# Local owner workflow across MS-01 through MS-08

Run from the repository root with Java 25, Docker, Python 3, OpenSSL, Node 22.12+
and the Gradle dependencies cached. Install Chromium for the local Playwright
package. The test uses a synthetic identity provider and temporary client
certificates. REST and database connections use loopback and dynamic ports.
Only the fixture enables the optional analysis and survey routes.

Build the isolated web and native clients with synthetic origins first. Do not
distribute either build. Then run the integration script.

~~~powershell
npm.cmd --prefix clients/web ci --no-audit --no-fund
& ./clients/web/node_modules/.bin/playwright.cmd install chromium
$env:VITE_SUPABASE_URL = 'https://auth.example.test'
$env:VITE_SUPABASE_PUBLISHABLE_KEY = 'sb_publishable_dashboard_fixture'
$env:VITE_API_ORIGIN = 'https://gateway.example.test'
$env:VITE_SURVEY_WEB_ORIGIN = 'https://web.example.test'
$env:VITE_OWNER_LOCATIONS = 'false'
$env:VITE_MENU_CATALOG_URL = ''
npm.cmd --prefix clients/web run build
npm.cmd --prefix clients/web run build:native
$env:JAVA_TOOL_OPTIONS = '-XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1'
python scripts/test_gap_journey.py --offline
~~~

Use --no-build only after producing bootJar for all eight services on the
same revision. Omit --offline for a cold Gradle cache. MS-08 uses the
MS-02 wrapper with -p services/analysis. Docker needs PostgreSQL 17.7 Alpine,
PostGIS 15-3.4 Alpine and Node 22.22.2 Alpine images.

The REST checks cover owner isolation, an empty synthetic Quito study,
MS-07 consent and duplicate submissions, explicit questionnaire creation,
MS-03 through MS-06 publication, omitted prices, stale evidence and revoked
source access. Chromium then creates one new study per viewport and exercises
an optional editable survey draft. It runs the shared web and native bundles
without installing an Android or Windows application. No external account,
cloud resource or deployment is required. The test prints pass markers, keeps
service logs locally and writes the survey load report to .local/gap-survey-load.
Treat logs and generated certificates as local-only test materials.
