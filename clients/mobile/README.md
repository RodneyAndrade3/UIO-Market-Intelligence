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

The package supports the invited-account form for accounts with an enrolled
password. The invitation and the Google and Microsoft callbacks still require
the supported web client. Platform callback acceptance is tracked in
[SCRUM-42](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-42).
