# Web access client

Shared React/MVVM sign-in and protected dashboard for web, Android and Windows. Supabase Auth
owns credential verification and token renewal. MS-01 must accept the bearer
session before the dashboard appears. Only STUDY_OWNER accounts can create or list studies.
Loading, invalid credentials, expired/rejected sessions, unavailable backend and
remote sign-out failure have explicit states. Public registration is opt-in.
Enabled Google and Microsoft providers add their respective “Continuar con”
buttons; unavailable providers do not block the invited-account form.

Use Node >=22.12.0: `npm ci`, `npm run lint`, `npm test`, `npm run build`, optionally `npm run dev`.
From the repository root, `python scripts/ci_tests.py web clients/web` runs
`npm run test:ci` once and records actual executed/failed/skipped counts.
Vitest writes `vitest.xml` directly into the supplied `CI_JUNIT_DIR` and exits
nonzero on failures. Without that variable, the direct hook uses
`.local/ci/web/junit/` at the repository root. CI uploads this report and
`test-status.json`; neither is application source or a simulated login result.
Vite proxies `/api/` to loopback MS-01 on port 8080. The production Nginx build
proxies the same path to `accounts-access:8080`. Compose waits for MS-01 readiness
before starting Nginx, avoiding an unresolved upstream during initial startup.

Set `VITE_SUPABASE_URL` and `VITE_SUPABASE_PUBLISHABLE_KEY` in an ignored
`clients/web/.env.local` for host builds. Compose passes these as public build
arguments from the root ignored `.env`. Rebuild assets after changes. Only the
provider's public `sb_publishable_...` key is supported; do not pass a secret,
service-role key, signing key, password or access token to Vite or Docker builds.
Browser configuration is public by design. Missing/invalid configuration shows
the pending-access view and provides no test-token shortcut.

Sessions are memory-only, with automatic provider renewal while the page is open;
reloading requires sign-in. Password input is cleared at submission. Sign-out
immediately hides protected content and asks Supabase to revoke this session's
refresh token (`scope: local`). If the network fails, the UI reports that remote
revocation is unconfirmed and allows retry. Supabase access JWTs remain valid until
expiry, bounded by MS-01's 15-minute lifetime check; sign-out does not claim immediate
global JWT revocation. The application never writes session tokens to URLs, logs
or browser storage. The custom SDK storage adapter persists PKCE verifiers,
their flow index and an optional one-use provider marker in this tab's `sessionStorage`, with a ten-minute deadline.
It does not persist access/refresh tokens. A unique SDK storage key per document
also prevents session broadcasts between documents. The authorization code is
exchanged once outside React effects, then discarded; callback parameters are
removed before rendering/provider requests. PKCE redirects use the SDK's stable
default with exact URLs, without its experimental flow-id redirect option.
Rejected, expired or temporarily unverifiable provider sessions also expose a
sign-out control while protected content remains hidden; an unsuccessful password
retry preserves that control so the existing provider session can still be revoked.

Google/Microsoft OAuth uses `signInWithOAuth` and authorization code + PKCE, then
`exchangeCodeForSession` on `/access/callback`. Supabase validates the provider
response; MS-01 independently validates the resulting Supabase JWT and approved
account/identity set before showing protected content. Callback errors and
cancellation produce a neutral retry message. `SIGNED_OUT` invalidates pending
password operations, queued provider events and account checks; only an explicit
fresh sign-in can resume access. See [provider registration and redirect setup](../../infra/auth/README.md).

Configure/approve an actual invited account as described in
[MS-01](../../services/accounts-access/README.md). The invitation view consumes
Supabase's default `type=invite` URL fragment, or an optional one-use `token_hash`
template pointing to `/access/invite`. Credentials are removed from the URL before
rendering or making provider requests. Supabase verifies the session/link and
`getUser()` confirms the current user and confirmed email before showing password
enrollment. The view displays the provider-confirmed email and delegates the new
password to `auth.updateUser()`, then signs out the activation session. MS-01
account/role approval remains separate; accepting a link grants no study access.

Nginx does not log request URLs/referers, and the document and responses use
`Referrer-Policy: no-referrer`. Invitation credentials stay in memory. Password
confirmation/input clearing are presentation behavior; this client adds no password
database, public signup or recovery implementation. The default Supabase mailer
restricts recipients to organization team members and has a low sending limit;
SMTP for other recipients requires a separate approved provider configuration.
Institutional Active Directory acceptance remains pending; a personal Microsoft
login provides no evidence of institutional federation. SAML is outside this increment.

Tests mock provider/API transport only inside test files. They verify protected
state, credentials errors, expiry, renewal, logout races, failed remote logout,
safe public configuration, PKCE storage/SDK interoperability, OAuth callbacks,
provider buttons, invitation validation/enrollment and rendered form
behavior; they do not prove a real provider login or refresh-token revocation.

Provider reference: [Supabase JavaScript sign-out](https://supabase.com/docs/reference/javascript/auth-signout).

The [foundation acceptance runner](../../docs/local-development.md#foundation-acceptance)
adds real Chromium navigation against an isolated signed synthetic provider and the
packaged services. Screenshots and JUnit distinguish browser login/protected-view
checks from REST creation, also available through the dashboard. Playwright is exactly locked
as development tooling. This does not replace real provider/institutional acceptance.

## Native build

Run `npm run build:native` from `clients/web` to build the shared UI into
`.local/native-client/dist/` at the repository root. In addition to the public
Supabase settings, set `VITE_API_ORIGIN` to the HTTPS origin of the API gateway
that exposes MS-01. The gateway must allow the actual Android and Windows origins
and GET/POST preflights for Authorization, Content-Type, Idempotency-Key, X-Study-Version, X-Study-Control-Epoch, X-Study-Scope and X-Study-Scope-Version. The build rejects a missing or invalid
API origin. The account check sends the token only to that HTTPS URL, with
cross-origin cookies and redirects disabled. A successful Supabase sign-in
still requires MS-01 authorization before the protected view appears.

Native clients retain password access. Users accept invitations in the web
client. The optional native Google and Microsoft flow uses the system browser
and requires the corresponding shell and configuration described below.

## Optional email registration (SCRUM-59)

The invitation-only UI remains the default. Enable `VITE_EMAIL_REGISTRATION=true`
only with email confirmation required in Supabase, a working HTTPS route for
`POST /api/v1/account/enrollment` and SCRUM-58 enabled in MS-01. Allowlist the
exact web URL ending in `/access/confirmed` in the matching Supabase project.
Serve the web application on that route. For native builds, also supply
`VITE_REGISTRATION_WEB_ORIGIN` as the HTTPS origin of the matching web login.
Plain HTTP is accepted only on the local development web origin.

Email verification happens at the provider. On return the web app removes the
query and fragment and asks the user to sign in explicitly. No code exchange
or automatic login occurs on this route. A link opened on another device does
not require transferring session tokens. Users can go back to the native app
and log in after confirming. The email flow tries enrollment only after password
login returns a signed session and the account lookup responds 401. Access
requires a successful account lookup, including after an enrollment replay.
Provider OAuth and invitation callbacks keep their existing separate routes.

### Optional social enrollment on web (SCRUM-60 and SCRUM-61)

Enable `VITE_GOOGLE_ENROLLMENT=true` only after MS-01 supports Google enrollment
and the Supabase Google provider and exact web callback have been approved.
Enable `VITE_MICROSOFT_ENROLLMENT=true` separately after reviewing the Entra
registration, supported account types, verified email and Supabase Azure setup.
Both flags default to off. Native OAuth has a separate switch. The provider marker
expires with the PKCE verifier in this tab. A successful exchange for that
attempt and the same Supabase subject allows a single enrollment request if
the account lookup returns 401. MS-01 decides identity and permissions. The
client checks the account again after 204. Unmatched callbacks,
restored sessions and refresh events retain the existing approval check.

## Native Google and Microsoft access (SCRUM-64 to SCRUM-66)

Build the shared client and the selected platform from the same configuration.
Use the existing public Supabase URL, publishable key and HTTPS API origin.
Turn on `VITE_NATIVE_OAUTH=true` only when the corresponding native adapter is
included. Keep this value and `VITE_SUPABASE_URL` in the environment for the
platform build as well as Vite. Android additionally requires
`VITE_NATIVE_AUTH_ORIGIN` as an exact HTTPS origin with a verified App Link.
Supply the public API and Auth URLs without a trailing slash. Never include
provider secrets, service keys or account credentials in the app.

1. Keep the Google and Entra application callbacks pointing to Supabase.
   In the correct Supabase project, authorize the return targets described in
   the [Android guide](../mobile/README.md) and [Windows guide](../desktop/README.md).
   Each target needs a per-request `state` query value (64 lowercase hex digits).
   Limit the allowed redirects to the intended scheme, host, port and path.
   Check the real redirect in each environment before opening enrollment.
2. Confirm each provider is enabled for the intended accounts. Existing
   approved accounts can use sign-in independently of new enrollment. Enable
   `VITE_GOOGLE_ENROLLMENT` and `VITE_MICROSOFT_ENROLLMENT` separately only
   when the matching [MS-01 policy](../../services/accounts-access/README.md)
   and HTTPS route are ready. The default for both flags is off.
3. Run `npm ci`, `npm run lint`, `npm test` and `npm run build:native` in
   `clients/web`. The platform packages use `.local/native-client/dist`.
   The SDK tests use an isolated token endpoint and verify the S256 challenge
   against the verifier submitted for the original flow. They require no AWS
   credentials or provider account.
4. On a device, launch sign-in from the app. Keep it open until the system
   browser returns. The return is valid for one attempt for five minutes.
   If the process closes, start again. Verify successful login, denied consent,
   cancellation, logout, repeated callbacks and isolation with two accounts.
   The API must permit the appropriate WebView origin and bearer header.
   Confirm new users receive only STUDY_OWNER and no study owned by another user.

The shared app accepts a code only for the original destination and state. It
uses the locally stored Supabase flow identifier for exchange and requests the
current account from MS-01. A new enrollment is followed by a fresh account
lookup. No browser callback directly grants access.

## Dashboard (SCRUM-50)

MS-01 checks the session and requests owned studies through MS-02. Pages contain
up to 50 studies, most recent first. The selection lasts for the current session.
The dashboard thumbnail plots WGS84 positions relative to the authorized
center. The expanded map for an owner-selected location shows streets and
the study's geolocated records. MS-03 determines eligibility in PostGIS.

The panel counts current non-rejected competitors and visible non-discarded
price and supplier evidence, including records awaiting review. Supplier
entries count quotes, not distinct commercial entities. Each feed prioritizes
pending items and caps the preview at 100. The UI indicates truncation and
missing services. A review requires a reason, the current item version and
study revision. The report summarizes these same records. Commercial publication requires
separate confirmation in a price or supplier form.

### Guided study creation

For a study owner, **Nuevo estudio** opens a full page in the shared web,
Windows and Android client. Selecting a field changes the local Spanish
hint and static SVG pose. By default the form uses the fixed 500 m synthetic
Quito pilot (`synthetic:quito-pilot` version 1) supported by dev.

### Competition and location

Open **Análisis de competencia** on the dashboard to view saved cafés and
review individual records. **Buscar competidores** starts a new query against
MS-03 using the authorized center, radius and revision. The **Entorno** tab
shows context from the latest query. Pilot results are synthetic. Its Leaflet
map uses a local grid and makes no requests to street or address providers.

Leave `VITE_OWNER_LOCATIONS` unset on dev. Set it to `true` at build time
only for a backend that supports `owner:quito` version 1. The location picker
then accepts a map click, marker drag, address or decimal coordinates in
Quito. Confirm a radius from 100 to 3000 m or explicitly choose **Usar zona
de prueba**. Escape leaves the current selection intact. A rejected custom
location stays on the form and is never retried as a pilot.

Street maps load Leaflet on demand. The visible tiles are fetched from
[OpenStreetMap](https://operations.osmfoundation.org/policies/tiles/), which
receives map tile indices and the origin. [Photon](https://github.com/komoot/photon)
receives only submitted address queries and the search envelope. Coordinates
entered as a pair bypass geocoding. No study text, account credentials or
access tokens accompany these requests. A service outage still permits
coordinate entry. Use a provider with suitable capacity and terms before
high-volume deployment. Browser regression tests isolate both providers.

Creation requires a business idea and an objective. The audience is optional.
Retrying unchanged input after a failed submission reuses the idempotency key
while the form is open. Cancel or Escape discards the form. A successful
submission selects the new study on the dashboard.

### Prices and suppliers

For an owner of a synthetic Quito v1 Draft, **Comparar precios** and
**Proveedores y cotizaciones** open the shared commercial views. Prices are
also available from **Análisis de competencia**. Both workflows use the
existing authenticated study API through MS-01. The pilot remains at 500 m.

* Capture prices for an accepted or corrected establishment by hand, by local
  Spanish OCR, or with the ten-column CSV template. Review up to 50 products at
  a time. Images stay on the device. Vite bundles the worker, WebAssembly and
  Spanish language data. Native builds expand the language file before packaging.
* Each form requires source metadata, an observation date and permission to
  store, display and redistribute the observations. Model use is disabled.
  MS-04 registers the source, prepares any CSV, verifies evidence and dispatches
  publication. An unchanged retry in the open form reuses the same identifiers.
  Only a matching receipt confirms publication.
* MS-05 supplies normalized prices, exclusions and summary statistics. A missing
  amount needs a reason and remains distinct from zero. When service access
  fails, refresh the view before adding more records.
* MS-06 supplies averages by input, kind, minimum quantity, unit, currency,
  coverage, delivery and payment terms. The API does not identify participants
  in each aggregate. The offer list stays separate. A current verified USD
  offer can be used to simulate the cost of one ingredient per serving. An
  optional MS-05 sales median uses at least two eligible observations.
* External menus are off by default. Only set the public build variable
  `VITE_MENU_CATALOG_URL` for an approved HTTPS JSON feed without credentials.
  Explicit requests omit the session and referrer. Matching and permission
  checks run locally. Manual capture remains available during catalog outages.

### Surveys (SCRUM-30)

An authenticated study owner opens **Encuestas** from a synthetic
Quito pilot study in Draft state.
Manual drafts support recruitment details, an optional justified target and
up to 20 questions. Approval requires a saved revision and explicit audience
confirmation. Publication is separate and requires a future closing time.
Owners see the sharing link only in the successful publication view. Save it
before navigating away. Closing the form or revoking its link blocks new
responses. Summary results show counts and percentages without raw answers.

The web app shares from its own HTTPS origin (loopback HTTP is for local
development only). For Android and Windows configure `VITE_SURVEY_WEB_ORIGIN`
as the project's public HTTPS web origin, without a path, credentials or query.
The native app can also use `VITE_REGISTRATION_WEB_ORIGIN` if both share the
same web site. Without a web origin native publication is disabled to avoid
issuing links that would point back at the device.

Respondents open `/#/survey/<token>` in a web browser. The app removes the
fragment before displaying the form and posts the capability only in JSON to
`/api/v1/public/surveys/form` and `/api/v1/public/surveys/responses`. It skips
account initialization on that route and sends no account credentials. The
gateway must allow these POST routes and must never log their request bodies.
Participation requires acceptance of notice v1. If a reply is lost, retry in
the same tab to reuse the original request ID and answers. Closing or refreshing
the tab discards the attempt.

If MS-01 has its optional survey routes disabled, the owner view shows the
unavailable state and offers a refresh. It cannot save local drafts in that
state. Public forms require the same gateway on the web origin.

### Information gaps (SCRUM-71)

Open **Brechas de información** on a synthetic Draft study in the 500 m Quito
pilot. Select **Evaluar evidencias** to assess the authorized evidence through
MS-01. A refresh evaluates a new cut only when versions change. The dashboard
does not construct the evidence set or infer demand from nearby competitors.
The screen distinguishes audience hypotheses from verified observations.

The owner can edit, accept or dismiss a proposal, start an accepted action and
complete it with an eligible evidence revision or an explicit outcome. Completion
records the action. Only a new assessment can establish whether the gap closed.
On a failed decision refresh before acting again. Superseded plans are read-only.
An accepted or started customer action may provide an editable MS-07 suggestion.
Review it under **Encuestas**. Saving a draft, approving and publishing are
separate owner actions.

The optional gateway uses the current authenticated study client. No additional
frontend secrets or external origins are required. With the analysis gateway
disabled the screen shows an unavailable state and a retry option. For the
local eight-service exercise see [the gap journey](../../scripts/gap-journey.md).

### Local verification

For isolated tests only, set the following environment variables before building
both clients from the repository root. Never distribute these test builds.
Use local Node, Chromium for Playwright, Docker, Java 25 and cached Gradle dependencies.

```powershell
$env:VITE_SUPABASE_URL = 'https://auth.example.test'
$env:VITE_SUPABASE_PUBLISHABLE_KEY = 'sb_publishable_dashboard_fixture'
$env:VITE_API_ORIGIN = 'https://gateway.example.test'
$env:VITE_SURVEY_WEB_ORIGIN = 'https://web.example.test'
npm.cmd --prefix clients/web run build
npm.cmd --prefix clients/web run build:native
node scripts/dashboard_browser.cjs
node scripts/commercial_browser.cjs
node scripts/dashboard_surveys.cjs --synthetic
node scripts/dashboard_surveys.cjs --synthetic --gaps
python scripts/test_dashboard.py --commercial
python scripts/test_survey_client.py
```

The first runner uses controlled HTTP responses at five browser sizes and saves
screenshots under `.local/dashboard`. The second checks the price and supplier
screens, OCR and Windows CSP with simulated responses. The synthetic survey check runs
the owner and participant flows with in-memory responses and no services.
The gap check covers a disabled route, owner decisions and optional survey
draft creation. All four run in Client Browser CI. Leave `VITE_MENU_CATALOG_URL` unset for these tests.
The Python dashboard runner routes the web client to six local services, disposable
stores and a synthetic identity provider. Omit `--commercial` to use the
original four-service flow. The survey runner starts MS-01 through MS-04
plus MS-07 and a synthetic identity provider. Both survey checks cover a
disabled gateway, sharing, consent, retry after a lost response and closure.
No native application installation is required.

To exercise a future owner-location backend with mocked responses only,
set `VITE_OWNER_LOCATIONS=true`, repeat the two builds above and run
`node scripts/dashboard_browser.cjs --owner-locations`. Rebuild with that
variable unset before running the service test against the current API.
