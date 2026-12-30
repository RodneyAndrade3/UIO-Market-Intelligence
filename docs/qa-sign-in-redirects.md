# QA sign-in redirects (SCRUM-62)

This tool runs offline. It reads a signed APK, checks the Android App Link and
prepares two JSON files for review. It does not change Supabase, register an
application, serve a website, enable a provider or grant account access.

## Before a connected build

Use the **QA** project URL as the issuer. In the existing Google web client and
Microsoft Entra web registration, check the same URI,
`<issuer>/auth/v1/callback`. Keep existing valid registrations. Confirm Google's
test audience and the authorized UCE tenant and account types in Entra before
enabling sign-in in Supabase. Check the email scope and Entra's verified email
claims. Keep provider secrets on the server. Public enrollment is a separate
MS-01 decision.

Configure the shared client and native builds with the same public issuer and
`VITE_NATIVE_OAUTH=true`. Use the exact Android HTTPS origin for
`VITE_NATIVE_AUTH_ORIGIN` and the web origin for `VITE_REGISTRATION_WEB_ORIGIN`.
Build the APK after setting these values. The host in the signed manifest
must match. Windows uses a loopback listener and needs no public listener.

## Prepare and review

Requires Python 3.10+, JDK 21, Android command-line tools (latest) and
build-tools 36.0.0. From the repository root, point `QA_APK` to the signed QA
APK from SCRUM-65. Set `ANDROID_HOME` to the SDK root. The following command
uses only public configuration values.

```powershell
python scripts/qa_redirects.py --sdk "$env:ANDROID_HOME" --apk "$env:QA_APK" --issuer "$env:VITE_SUPABASE_URL" --web "$env:VITE_REGISTRATION_WEB_ORIGIN" --android "$env:VITE_NATIVE_AUTH_ORIGIN"
python -m unittest discover -s scripts -p ci_qa_redirects_test.py -v
```

With the synthetic APK, set both return origins to `https://login.example.test`
and append `--preview`. Never publish the files from
`.local/scrum-62/synthetic-only/`. Real domain candidates go under
`.local/scrum-62/qa-review-only/`. Both directories are ignored by Git.
Use only files from a successful run for the intended build. A signature
check confirms integrity. Independently compare the certificate fingerprint
against the approved QA signing identity before using the file.

* `redirects.json` separates the provider callback from Supabase client
  destinations. Web uses `/access/callback` and `/access/confirmed`. Android
  uses HTTPS at `/access/android`. Windows uses only
  `http://127.0.0.1:43821/access/windows`. Native requests append a per-attempt
  state. The proposed Supabase patterns use `[?]` for the literal question mark
  and 64 single-character positions. The client must check the exact state,
  code and PKCE verifier. Test preservation of state on the hosted project
  before enabling access. Never substitute a site-wide wildcard.
* After approval, serve `assetlinks.json` on the Android host at
  `/.well-known/assetlinks.json` with HTTPS, status 200, JSON content type
  and no redirect. Check the package with
  `adb shell pm get-app-links --user cur ec.uio.marketintelligence` on Android
  12+. Require verified domain ownership and enabled link handling.
* For live QA, check HTTPS account lookup and enrollment, preflight for both
  WebView origins, consent, cancellation, expired attempts, sign-out, a denied
  identity and two-owner isolation. Record actual provider results separately.

[Supabase redirects](https://supabase.com/docs/guides/auth/redirect-urls) ·
[Google](https://supabase.com/docs/guides/auth/social-sign-in/auth-google) ·
[Entra](https://supabase.com/docs/guides/auth/social-sign-in/auth-azure) ·
[Android App Links](https://developer.android.com/training/app-links/configure-assetlinks)
