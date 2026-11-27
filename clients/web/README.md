# Web foundation

Minimal React/MVVM welcome shell. Views render presentation state from view models;
models own the data shape. No login, account or study request exists yet.

With Node >=22.12.0: `npm ci`, `npm run build`, optionally `npm run dev`.
Docker builds and serves static assets: `docker build -t uio/web:local .`.
The [local guide](../../docs/local-development.md) starts it at localhost:3000.
