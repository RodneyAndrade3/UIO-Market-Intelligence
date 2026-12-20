# Android client

This Capacitor shell packages the shared React/MVVM login. Use Node 22, JDK 21
and Android SDK Platform 36. The app targets API 36 and supports API 24 or later.

Install dependencies with `npm ci` in both `clients/web` and `clients/mobile`.
Set the three public configuration values listed in the
[shared build instructions](../web/README.md#native-build). The public gateway
must allow the Android WebView origin `https://localhost` for the API request.

From `clients/mobile` on Windows:

```powershell
npm.cmd run sync
Set-Location -LiteralPath android
.\gradlew.bat --no-daemon :app:assembleDebug
```

The debug APK is written to `android/app/build/outputs/apk/debug/app-debug.apk`
relative to `clients/mobile`. Install it on an authorized test device with
`adb install`. The APK contains the configuration used during the build. An APK
built against simulated endpoints is suitable only for instrumented tests.

## Optional browser sign-in (SCRUM-65)

Email login remains available from API 24. Google and Microsoft sign-in use a
verified Android App Link and the default external browser on Android 12 or
newer (API 31+). Android 11 and earlier cannot check a verified domain through
the same API and must use the email flow. Invitation completion stays on web.

Use the same environment in both the native Vite build and Gradle build.
The following public values are examples for a synthetic build only.

```powershell
$env:VITE_NATIVE_OAUTH = 'true'
$env:VITE_SUPABASE_URL = 'https://project.example.test'
$env:VITE_NATIVE_AUTH_ORIGIN = 'https://login.example.test'
npm.cmd run sync
Set-Location -LiteralPath android
.\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

Both origins require lowercase HTTPS hosts, without a trailing slash, path,
userinfo or port. Keep the OAuth flag unset for the original password build.
Without it, Gradle omits the App Link and the native plugin rejects OAuth.
An enabled synthetic build cannot complete a live callback.

1. Choose a dedicated HTTPS login host. Serve its
   `/.well-known/assetlinks.json` directly as `application/json` without
   redirects. Replace the example fingerprint below with the SHA-256 signing
   certificate fingerprint of the installed APK. Use `.\gradlew.bat :app:signingReport`
   for local builds, or the Play app signing certificate for distributed builds.
   Keep debug certificates on a separate test host. Never publish signing keys.
2. Allowlist the specific Android return path on this host in Supabase.
   The redirect includes `/access/android?state=<64 lowercase hex digits>`.
   Restrict the dynamic part to the state value. Ensure that the web fallback
   strips callback parameters before any request or analytics, logs no query
   strings and returns a neutral error if the app cannot receive the link.
   Register the Supabase provider callback with each identity provider.
3. On a signed build use the following Android commands to verify the domain.
   Require the selected host to report `verified` and app link handling enabled.
   A manually selected link alone is insufficient. Then test one successful
   session per provider, cancellation, timeout and return after process death.
   The local tests validate URL policy only. They cannot attest domain ownership.

```json
[{
  "relation": ["delegate_permission/common.handle_all_urls"],
  "target": {
    "namespace": "android_app",
    "package_name": "ec.uio.marketintelligence",
    "sha256_cert_fingerprints": ["<SHA-256 certificate fingerprint>"]
  }
}]
```

```powershell
adb shell pm verify-app-links --re-verify ec.uio.marketintelligence
adb shell pm get-app-links --user cur ec.uio.marketintelligence
```

`UIOOAuth.available()` reports `{available: true}` only for a verified domain
with link handling enabled on API 31 or later. A default HTTPS browser is
required. `UIOOAuth.open({url, state})` accepts the configured Supabase authorize endpoint
with Google or Azure and S256 PKCE. It returns `{callbackUrl}` only to the
pending call after a matching link arrives. `cancel()` rejects that call.
The verifier and session stay in the client. The plugin retains a single
pending attempt for at most five minutes in memory. Generic plugin listeners
never receive the callback URI. App restart, WebView navigation, expiry and
cancellation invalidate the attempt.

See [Digital Asset Links setup](https://developer.android.com/training/app-links/configure-assetlinks)
and [Android verification](https://developer.android.com/training/app-links/verify-applinks).
