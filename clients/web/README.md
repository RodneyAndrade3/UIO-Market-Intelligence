# Web access client

Minimal React/MVVM access form and initial protected study view. Supabase Auth
owns credential verification and token renewal. MS-01 must accept the bearer
session before the protected view appears; there is no study-creation control.
Loading, invalid credentials, expired/rejected sessions, unavailable backend and
remote sign-out failure have explicit states. There is no public signup.

Use Node >=22.12.0: `npm ci`, `npm test`, `npm run build`, optionally `npm run dev`.
Vite proxies `/api/` to loopback MS-01 on port 8080. The production Nginx build
proxies the same path to `accounts-access:8080` without logging API access.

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
global JWT revocation. No tokens are written to URLs, logs or browser storage.

Configure/approve an actual invited account as described in
[MS-01](../../services/accounts-access/README.md). Invitation link activation and
password enrollment happen in the provider's approved flow outside this client;
this application does not implement its own password or recovery system. Real
Supabase access and institutional SAML remain pending external acceptance.

Tests mock provider/API transport only inside test files. They verify protected
state, credentials errors, expiry, renewal, logout races, failed remote logout,
safe public configuration and rendered form behavior; they do not prove a real
provider login or refresh-token revocation.

Provider reference: [Supabase JavaScript sign-out](https://supabase.com/docs/reference/javascript/auth-signout).
