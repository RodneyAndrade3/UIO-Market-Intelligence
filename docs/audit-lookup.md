# Private audit lookup on a development machine

MS-01 exposes a read-only view of one MS-10 audit event. It is disabled by default. The server connects to MS-10 at 127.0.0.1 with mTLS and accepts only LOCAL events. Neither a role nor study ownership grants access.

For the local integration, set `UIO_AUDIT_ENABLED=true` and `UIO_AUDIT_PORT` on MS-01. The gateway uses its existing `SERVICE_CERTIFICATE`, `SERVICE_PRIVATE_KEY` and `SERVICE_TRUST_CERTIFICATE`. Use a separate database for MS-10 retention and another for its suppression journal. Never copy test certificates into a deployment.

* `GET /api/v1/audit/access` returns availability without listing events.
* `GET /api/v1/audit/events/{eventId}` requires a canonical UUID and an active account with an explicit grant for the event, resource and environment. The gateway checks permission before and after the RPC. The forwarded grant expires within 30 seconds or sooner at the database deadline.
* Missing, mismatched, revoked and expired permissions return HTTP 404. Successful responses carry `Cache-Control: no-store`. There is no public enrollment, search, export or destructive operation.
* The migration creates an empty grant table. Only the disposable fixture inserts test grants. Operator provisioning for a deployed environment is outside this change.

## Reproduce from the repository root

Use Java 25, Python 3.12 in a virtual environment, OpenSSL and a running Docker engine. Use the corresponding gradlew.bat wrappers on Windows.

```sh
python -m pip install --only-binary=:all: grpcio==1.86.1 grpcio-tools==1.86.1 protobuf==7.37.1
bash services/accounts-access/gradlew -p services/accounts-access check bootJar
bash services/studies/gradlew -p services/audit-retention installDist
python scripts/test_audit_lookup.py
```

The fixture runs two JVMs, a synthetic sign-in provider and three disposable PostgreSQL databases on loopback. It checks two independent users, wrong resource, expiry and revocation. The load phase alternates 50 authorized reads with 50 denied reads at five requests per second with at most four workers. Each operation must meet a two-second p95 limit with zero unexpected results. The test measures isolation under bounded traffic. Production capacity remains unmeasured.

Audit Lookup CI retains only `services/accounts-access/build/audit-lookup/load.json` and `load-junit.xml`. They contain timings, operation labels and integrity results. No credential, event body or private key belongs in these artifacts.
