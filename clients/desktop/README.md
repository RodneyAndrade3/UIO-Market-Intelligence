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

The package supports the invited-account form for accounts with an enrolled
password. Use the web client to accept an invitation. The Google and Microsoft
callbacks on Windows are still tracked in
[SCRUM-66](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-66).

## Windows CI

Changes to the shared UI or Windows shell trigger a Windows build with
synthetic endpoints. The workflow checks Rust formatting, builds the app
and per-user installer, and records SHA-256 checksums in the job summary.
It does not install the app or sign in to an external account.
