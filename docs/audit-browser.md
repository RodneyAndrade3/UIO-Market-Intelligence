# Private audit lookup in the shared client (SCRUM-73)

The dashboard asks MS-01 for access when visible. Only an explicit positive
grant reveals the action. No role grants access by itself. The client checks
again every minute and before each lookup. MS-01 verifies the current grant
against the exact resource and local environment for every event request.

The canonical event UUID travels in the authenticated API path. Keep private
API paths out of access logs. The UI does not add identifiers to the navigation
URL, local storage, session storage or application logs. Closing the lookup,
hiding the document or changing account clears the visible result. Failed
lookups reveal no event data. The shared client has no list or write action.

## Browser checks

Use the isolated web and native builds and Playwright installation described in
[the dashboard fixture](../scripts/gap-journey.md). Keep the synthetic origins
and settings. Do not distribute those builds.

- Run `node scripts/audit_browser.cjs` for the offline HTTP fixture from Client
  Browser CI. It covers an ungranted admin and owner, grant recheck, unknown
  event, malformed UUID, temporary failure, retry and revocation.
- For real services follow [the local audit test](audit-lookup.md) through
  startup prerequisites and builds, then run `python scripts/test_audit_browser.py`.
  It reuses the temporary MS-01 and MS-10 stores, mTLS identities, synthetic
  provider, negative cases and load test. Chromium signs in as two administrators.
  Only one receives a grant. The harness supplies its temporary event UUID and
  password through the subprocess environment.

Both checks run Chromium at 1280, 390 and 1366 pixels. The last two use the
native bundle with simulated origins. They do not exercise an installed app.
