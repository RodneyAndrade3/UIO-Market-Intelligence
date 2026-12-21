# Windows desktop client

Tauri packages the shared React/MVVM UI in a Windows app using Edge WebView2.
The Windows build requires Node 22, Rust with the x64 MSVC target, the C++ build
tools and the Windows SDK. The installer uses NSIS in per-user mode.

Install dependencies with `npm ci` in both `clients/web` and `clients/desktop`.
Set the public configuration in the
[shared build instructions](../web/README.md#native-build). The API gateway must
permit `https://tauri.localhost` for the Windows WebView.

Run `npm run build` from `clients/desktop` to build the frontend and the installer.
With the [standalone Tauri Cargo CLI](https://v2.tauri.app/reference/cli/),
run `npm run build:frontend` and `cargo tauri build --bundles nsis` instead.
The per-user installer is written to `src-tauri/target/release/bundle/nsis/`.

The default build supports password sign-in and does not register native
OAuth commands. Accept existing invitations in the web client.

## Optional Google and Microsoft login (SCRUM-66)

Set `VITE_NATIVE_OAUTH=true` and the same HTTPS `VITE_SUPABASE_URL` in the
environment for both the shared frontend build and Cargo. Use the project
origin only, for example `https://project.example.test`. Rebuild the Windows
app after changing either value. Never put a provider secret in Vite variables.

The shared client creates the PKCE verifier and a random state of 64 lower-case
hexadecimal characters. It invokes `oauth_open` through
`window.__TAURI__.core.invoke` with `{url, state}` and exchanges the code in
the returned `{callbackUrl}` using the same verifier. It can invoke
`oauth_cancel` with no parameters to abandon the current attempt. The Rust
bridge runs only for the local main WebView and opens the system browser only
for the configured Supabase authorization endpoint. It accepts Google and
Azure with S256 and requires the email scope for Azure.

Use the provider-to-Supabase callback in [the OAuth setup](../../infra/auth/README.md).
The Supabase-to-app redirect must allow the fixed loopback host, port and path
`http://127.0.0.1:43821/access/windows` with the per-attempt `state` query.
Verify that the approved redirect configuration preserves that parameter.
The listener binds only to loopback before opening the browser. It expires in
five minutes and accepts only one valid return. A busy port fails closed.
Keep the app open while authenticating. Password access remains available when
the browser flow is unavailable.

From `clients/desktop/src-tauri`, after generating the native frontend, run
`cargo test --locked --features custom-protocol` and
`cargo build --locked --features custom-protocol`. Tests use synthetic URLs
and a disposable local listener. Real provider consent, account authorization
by MS-01 and a packaged WebView round trip need separate verification.

## Windows CI

Changes to the shared UI or Windows shell trigger a Windows build with
synthetic endpoints. The workflow checks Rust formatting, builds the app
and per-user installer, runs the OAuth tests, and records SHA-256 checksums
in the job summary. It does not install the app or sign in to an external account.
