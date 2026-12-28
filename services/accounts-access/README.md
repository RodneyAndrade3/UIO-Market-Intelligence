# Accounts and Access (MS-01)

Independent Java 25 / Spring Boot 4.2.0 service, built with Gradle 9.2.1. Domain
rules use plain Java; application ports resolve accounts; inbound Spring Security
and REST adapters verify sessions; JDBC accesses only `accounts_db`. Supabase handles
passwords. Optional enrollment verifies the current identity before creating a local owner. POST /api/v1/studies creates an owned Draft
through the MS-02 gRPC contract; MS-01 never writes studies_db.

`GET /api/v1/account` returns the verified internal `accountId` and current roles,
with `Cache-Control: no-store`. Bearer headers are required. Health probes remain
public management signals. POST /api/v1/studies requires STUDY_OWNER; authenticated
GET /openapi.yaml serves its OpenAPI contract. POST /api/v1/account/enrollment
requires a signed bearer and an enabled enrollment method. MS-01 remains
the sole public application facade; no public API is added to MS-02.

## Configuration and account approval

Supply `DB_URL`, `DB_USER`, `DB_PASSWORD`, `SUPABASE_ISSUER` and
`SUPABASE_JWKS_URI` outside Git. Supply `SUPABASE_PUBLISHABLE_KEY` using the same
public `sb_publishable_...` project key as the client, never a service-role/secret
key. MS-01 checks authenticated identity membership at `<issuer>/user` (optional
`SUPABASE_USER_URI` override must use HTTPS, or loopback HTTP for local tests).
Set `SUPABASE_AUDIENCE` (default `authenticated`)
and `SUPABASE_JWT_ALGORITHM` (default `ES256`, alternatively `RS256`) to match the
existing project's asymmetric signing configuration. The usual issuer is
`https://<project-ref>.supabase.co/auth/v1`, with JWKS at
`<issuer>/.well-known/jwks.json`. URLs require HTTPS except explicit loopback
development providers. Missing configuration prevents startup. Symmetric signing,
unsigned tokens and an algorithm selected by the token itself are not supported.

## Optional verified Google and Microsoft enrollment

Approved users continue to use the current account lookup. Enable new Google
owners with `uio.auth.google-enrollment=true` and Microsoft owners independently
with `uio.auth.microsoft-enrollment=true`. For either provider, set
`uio.auth.enrollment-since` to the approved UTC launch instant for the environment.
Keep that instant fixed on redeploy. Accounts created before it, unconfirmed
identities, linked identities and disabled accounts require review. Use the
same enrollment endpoint with an empty POST and the signed Supabase bearer.
The server selects the provider from the current verified identity. An HTTP
204 only indicates enrollment. Fetch the account to authorize access.

## Optional self-service email enrollment

Set `UIO_AUTH_EMAILENROLLMENT=true` to enable `POST /api/v1/account/enrollment`
in an environment approved for self-service. The default keeps the invitation flow.
After email confirmation, send the signed Supabase bearer and an empty body.
MS-01 checks the subject and the single email identity with the provider and grants
only STUDY_OWNER. On 204, fetch `GET /api/v1/account` as usual. Repeat requests
preserve the account. Disabled accounts, linked providers and conflicting bindings
require review. The following manual steps still apply to invited accounts.

Flyway V1 remains unchanged. V2 adds accounts, external identities and constrained
roles, with inactive and unverified defaults. Use the owned database's authorized
administrative connection and parameterized SQL to provision an approved account:

1. Confirm access to the existing Supabase project. Disable public signup there,
   invite the approved pilot account and confirm its email/activation in Supabase.
   The application neither creates projects nor sends invitations.
2. Generate an internal account UUID. Insert `accounts.account(id)` and bind
   `accounts.external_identity(issuer, subject, account_id)` to the exact provider
   issuer and user UUID; never bind by email or user-editable metadata.
3. After verifying the invitation and confirmed email, set `email_verified = TRUE`,
   grant the appropriate `accounts.account_role` and set `active = TRUE`. The
   pilot study owner needs `STUDY_OWNER`. Do not auto-provision from JWT claims.
4. Set `active = FALSE` to revoke application access immediately on the next
   request. Role/status changes are read on each request. Provider-side disable
   alone does not invalidate already issued offline-verified access tokens.

V3 adds `accounts.approved_provider_identity(issuer, subject, provider, identity_id)`.
Existing accounts fail closed until this additional approval is provisioned. Using
the trusted Supabase administrative user/identity view, verify each exact
`auth.identities.id` UUID and provider (`email`, `google` or `azure`) for the
approved Supabase subject, then insert those pairs with parameterized SQL. Do not
approve from an email match or copy a browser-supplied identity list. The application
never inserts these approvals or links identities automatically.

After JWT and local account validation, MS-01 obtains the current identity set
from Supabase's authenticated `/user` endpoint using the verified bearer and
public project key. Its user UUID must equal the JWT subject, and its nonempty
identity set must exactly equal the approved local set. A new provider linked by
Supabase therefore inherits no application access, even for the same email; it
requires explicit review. Removed/replaced identities also require reconciliation.
Provider failures/malformed responses deny access without logging their bodies.
The bounded three-second remote identity check adds a provider dependency to each
authenticated request; there is no cached allow decision or offline fallback.

Configure the provider's access-token lifetime to at most 900 seconds. MS-01
requires signature, exact issuer, configured audience, UUID subject, `iat`, `exp`,
valid `nbf` when present, a lifetime <=15 minutes, non-anonymous `authenticated`
provider role and approved local account state. Timestamp validation has no
expiry grace. Only the configured JWKS supplies signing keys; unknown keys trigger
normal library refresh, and verification failures deny access. JWKS requests have
bounded timeouts. Do not enable HTTP/header/claim debug logging with real sessions.

The [authorization contract](../../contracts/authorization/v1/README.md) covers
geography, evidence entry/import, gaps, survey drafts and reports. Later services
must load authoritative owners/parents and authenticate internal workloads before
using forwarded identity. CreateStudy now uses the authenticated transport described
in the [Studies contract](../studies/README.md).

## Build and tests

From this directory with JDK 25: `./gradlew clean build` (Windows: `gradlew.bat`).
Ensure `JAVA_HOME` points to JDK 25. Unit and HTTP security tests generate private
RSA/EC keys in test memory and serve public JWKS on random loopback ports. They
use the production signature verifier/filter chain; no test signer, token issuer
or validation bypass is packaged in the application.

To validate V1→V3 migration, constraints, JDBC identity/approval lookup, disabling, replay
and retained synthetic data against a fresh PostgreSQL database, run from the repo:

```sh
python scripts/test_accounts_postgres.py --postgres-bin /path/to/postgresql/bin
```

The runner starts a new authenticated loopback-only cluster under ignored `.local`,
uses random credentials and stops it in `finally`; it never connects to existing
databases. PostgreSQL 17+ and the same JDK are required. Alternatively set
`TEST_DB_URL`, `TEST_DB_USER`, `TEST_DB_PASSWORD` and run `./gradlew postgresTest`
against a fresh database named `uio_accounts_test_<suffix>` only. The explicit
integration task fails if these variables are absent; it is not silently skipped.

`docker build -t uio/accounts-access:local .` uses only this independent service
context. PostgreSQL integration tests run separately from the image build.

## Provider acceptance and institutional boundary

Automated isolated tests do not demonstrate a real Supabase login. Confirm the
project and invitation, complete the web client's provider-verified invitation
activation/password enrollment, approve its local mapping and demonstrate
sign-in, protected access, rejected credentials, expiry and sign-out/renewal
revocation before accepting real-provider authentication. The initial real-provider
validation is recorded in the [SCRUM-21 PR](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/pull/6):
invitation/password enrollment, protected sign-in, rejected credentials and
provider-audited logout. Expiry and authorization negatives use isolated keys;
direct real refresh-token replay and wall-clock expiry were not exercised.
Google/Microsoft registration and exact redirect/Entra configuration are described
in [provider setup](../../infra/auth/README.md). Their real end-to-end flows need
separate acceptance; password login and isolated tests do not prove social login.
Institutional Active Directory configuration, authorized tenant access and instructor
acceptance of OIDC remain pending. Personal Microsoft accounts cannot satisfy that
requirement. SAML is outside this implementation and does not block basic login;
no subscription or AWS change is part of this increment.

Implementation reference: [Spring Security JWT resource server](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html)
and [Supabase signing keys](https://supabase.com/docs/guides/auth/signing-keys).

## Study facade

POST /api/v1/studies retains all JWT, account and provider approval checks on
creation and replay. It derives the owner from the resolved account, rejects
owner/actor fields and requires STUDY_OWNER even for ADMIN. Supply
STUDIES_GRPC_HOST (default studies), STUDIES_GRPC_PORT (9091), SERVICE_CERTIFICATE,
SERVICE_PRIVATE_KEY and SERVICE_TRUST_CERTIFICATE as PEM paths. The client checks
the MS-02 certificate chain and hostname; plaintext is unsupported. The channel
is initialized on first study use so login remains independent of MS-02 startup.

The [OpenAPI](../../contracts/rest/studies-v1.openapi.yaml) and
[Bruno example](../../contracts/rest/bruno/README.md) document 201 creation, 200
replay, 400 validation, 409 conflict and retryable uncertain outcomes. Run
`python scripts/test_studies.py` from the repository root for isolated real
REST/gRPC/PostgreSQL tests, including the existing account migration suite.
Institutional/provider acceptance pending above is unchanged by these tests.

## Automation result callback

`POST /api/v1/notification-outcomes` uses a separate HMAC identity, freshness
window and durable nonce table, independent of user JWTs. Configure the shared
`UIO_NOTIFICATION_CALLBACK_SECRET` outside source control and set
`UIO_ENVIRONMENT` consistently with MS-02 and automation. Without a sufficiently
long secret the route returns 503. Verified results cross the existing mTLS
channel through `RecordNotificationOutcome`; no automation process receives
accounts or studies database credentials. See the exact
[signed-byte and retry contract](../../contracts/commands/README.md#notification-outcome-and-callback)
and [real workflow acceptance runner](../../workflows/n8n/README.md).

## Private report gateway (SCRUM-72)

MS-09 is disabled by default. For the local pilot enable the MS-04 and MS-08
clients, then configure UIO_REPORTS_ENABLED=true, UIO_REPORTS_HOST and
UIO_REPORTS_PORT (default 9091). The reports channel uses the MS-01 workload
certificate and trusted CA. Only active verified study owners can use these
routes. The pilot requires synthetic:quito-pilot@1 and an up-to-date analysis.
The gateway checks the current owner, study revision, evidence version and
analysis revision. MS-09 validates the snapshot and source permissions.

See the [studies API](../../contracts/rest/studies-v1.openapi.yaml) for the
request shapes. Review and export bind the exact revision UUID, version and
content digest. Export issues a private 256-bit ticket for one transfer. Send it
only in a POST body, never in a URL, header, log or browser store. Sequential
1 MiB blocks require bearer authentication and a new authorization check on every request.
The transfer ends on the last block, explicit revocation, failed reauthorization
or expiry after five minutes. Check the separate PDF SHA-256 before saving.

The pilot keeps transfers in a single gateway process. Restarting it invalidates
all tickets. The limits are two transfers per owner and four globally, including
pending renders, with at most 20,000,000 bytes per PDF. The local MS-09 archive
is separate. No public links, distributed ticket store or S3 integration are
configured. Revocation cannot remove files the owner has already saved.
