# Web access client

Minimal React/MVVM access form and initial protected study view. Supabase Auth
owns credential verification and token renewal. MS-01 must accept the bearer
session before the protected view appears; there is no study-creation control.
Loading, invalid credentials, expired/rejected sessions, unavailable backend and
remote sign-out failure have explicit states. There is no public signup.

Use Node >=22.12.0: `npm ci`, `npm test`, `npm run build`, optionally `npm run dev`.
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
or browser storage.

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
Institutional SAML remains separate from invited-account acceptance.

Tests mock provider/API transport only inside test files. They verify protected
state, credentials errors, expiry, renewal, logout races, failed remote logout,
safe public configuration, invitation validation/enrollment and rendered form
behavior; they do not prove a real provider login or refresh-token revocation.

Provider reference: [Supabase JavaScript sign-out](https://supabase.com/docs/reference/javascript/auth-signout).
