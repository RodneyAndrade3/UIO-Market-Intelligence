# Local development

SCRUM-21 adds MS-01 authentication and the web access client to the SCRUM-19
foundation below. Read [MS-01 setup](../services/accounts-access/README.md) and
[client setup](../clients/web/README.md) before starting the stack. The credential
generator leaves Supabase URLs/public key empty until an existing project is
approved; MS-01 refuses to start with missing authentication configuration.
`GET /api/v1/account` is now protected, and Nginx/Vite proxy `/api/` to MS-01.
The older foundation checks below verify infrastructure only, not real login.
Flyway V2 adds the external account/role model; V3 requires approval of the exact
provider identity set, preserving applied migrations. Existing accounts require
this explicit additional provisioning. Supply the public project key to MS-01.
Run `npm test` and MS-01 `gradlew clean build`; validate PostgreSQL migrations with
`python scripts/test_accounts_postgres.py --postgres-bin /path/to/postgresql/bin`.
Real invited-account login/logout validation is recorded in the
[SCRUM-21 PR](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/pull/6),
with explicit limits for provider replay/expiry checks. Google/Microsoft OAuth setup
is in [provider configuration](../infra/auth/README.md). Institutional Active Directory
and instructor acceptance of OIDC remain pending; SAML is outside this increment.
SCRUM-22 now provides POST /api/v1/studies through mTLS gRPC. See the
[Studies contract and integration runner](../services/studies/README.md).
## Local mTLS mounts

Run `python scripts/study_tls.py` before starting Compose to generate two-day
synthetic certificates in the ignored `.local/study-tls` directory. To use a
different directory, run `python scripts/study_tls.py --output PATH` and set
`STUDY_TLS_DIR=PATH` in the shell or `.env`. Relative paths are based on the
repository's Compose project directory. Rotate expired files while the services
are stopped, then recreate the affected Compose services and their initializers.

Each local service uses a one-shot initializer from
[the shared Compose template](../compose.study-tls.yaml).
The initializer reads that service's certificate and private key plus the
shared CA. It copies them to a dedicated volume as `root:10001` with mode
`0440`. Host keys retain their OpenSSL permissions. The application keeps its
non-root image user, adds supplementary group `10001` and mounts only its own
prepared volume read-only at `/run/uio-tls`. Its TLS files are `service.crt`,
`service.key` and `ca.crt`. The application depends on successful initialization.

For another local service overlay, extend `prepare` and bind only its signed
certificate and private key read-only at `/tls/source/service.crt` and
`/tls/source/service.key` with `create_host_path: false`. The template already
binds the CA from `STUDY_TLS_DIR`. Give the initializer its own writable volume
at `/tls/prepared` and mount that volume read-only in the application.
Deployment certificates require managed issuance.

## SCRUM-19 foundation reference

This is an executable foundation: two Spring Boot processes, their separate
PostgreSQL instances, a minimal React/MVVM client, Kafka, RabbitMQ and n8n.
Relays and notification delivery are
subsequent tasks. Health endpoints verify bootstrap and database connectivity.

## Prerequisites

- Docker Engine with Compose v2 supporting `up --wait` and BuildKit; Docker Desktop
  must use Linux containers on Windows.
- Python 3.10+ for credential generation and the standard-library smoke checks
  (`python3` may replace `python`).
- An internet connection for the initial image, Gradle and npm downloads.
- Recommended available resources: 4 CPUs, 8 GiB RAM and 10 GiB disk for the full
  stack and initial builds. Lower allocations may need longer startup timeouts.

Docker builds provide JDK 25 and Node 22; local Java, Gradle and Node are optional.
Independent host builds require JDK 25 and Node >=22.12.0.
Set `JAVA_HOME` to JDK 25 if it points to an older installation.

## Start from a clean checkout

Run from the repository root:

```sh
python scripts/setup_local.py
docker compose config --quiet
docker compose up --build -d --wait --wait-timeout 240
python scripts/smoke_local.py
```

The setup script generates independent database passwords, a RabbitMQ password
and an n8n encryption key in ignored `.env`. It refuses to overwrite an existing
file. `.env.example` contains placeholders only and is not ready to run as-is.
Keep `.env` with the volumes: changing passwords does not update initialized
PostgreSQL or RabbitMQ identities. Never commit it or paste rendered Compose
configuration containing credentials into issues.

Docker Compose reads `.env` for interpolation and passes only the required values
to each container. The two application services receive only their own database
credentials. Separate internal data networks prevent direct access to the other
service's PostgreSQL instance. Published ports bind to loopback.

| Component | Host URL or port | Container address |
| --- | --- | --- |
| React welcome shell | http://localhost:3000 | web:80 |
| MS-01 management health | http://localhost:8080/actuator/health | accounts-access:8080 |
| MS-02 management health | http://localhost:8081/actuator/health | studies:8080 |
| Accounts PostgreSQL | Private / accounts_db | accounts-db:5432 |
| Studies PostgreSQL | Private / studies_db | studies-db:5432 |
| Kafka | localhost:9092 | kafka:29092 |
| RabbitMQ AMQP | localhost:5672 / uio-local vhost | rabbitmq:5672 |
| RabbitMQ management | http://localhost:15672 | rabbitmq:15672 |
| n8n editor | http://localhost:5678 | n8n:5678 |

RabbitMQ management uses the local credentials in `.env`. On first n8n editor
access, create its local owner interactively. That is n8n administration, not a
UIO account. No external notification destination or provider credential is
configured and no workflow is activated.

The databases have no published host ports. Inspect them with
`docker compose exec accounts-db sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB"'`
(replace `accounts-db` with `studies-db` for its owner).

The local databases use their per-instance bootstrap owner for migrations and
runtime. Production migration/runtime role separation belongs to deployment
hardening. Kafka uses a single KRaft node and plaintext loopback/internal
listeners; RabbitMQ has one local administrative identity. n8n uses a named
volume with SQLite for integration metadata, not an additional UIO business
database. These are disposable local settings, not a QA/production topology.

## Migrations, fixtures and health

Each service has an independent Gradle build, wrapper, lockfile, Dockerfile and
`src/main/resources/db/migration/` entry point. Flyway V1 creates only the owned
schema (`accounts` or `studies`). MS-01 V2/V3 add account/approval tables;
MS-02 V2 adds Draft studies, receipts and pending outbox records.
Apply future versions through that owner alone. Do not change an applied migration.

PostgreSQL initialization mounts separate local SQL fixture files under
`infra/local/postgres/`. Each inserts a clearly marked artificial row in
`local_fixtures.bootstrap`, outside the service schema. They contain no real
accounts, studies, business evidence or survey responses. Initialization runs
only for an empty volume. Later synthetic connector samples live under
`contracts/fixtures/` and are not geographic results.

Each app starts only after its database healthcheck. Flyway completes before
readiness succeeds. Readiness includes the owned database; liveness checks the
process independently. Only management health is exposed. No business REST
route or sign-in route exists in either process. MS-01 remains the future sole
public application facade; MS-02's local management port is not a public API.

## Verify persistence and failure isolation

For a disposable local stack, the extended checks briefly recreate the two
database/application containers and stop/restart Accounts PostgreSQL:

```sh
python scripts/smoke_local.py --check-persistence --check-recovery
```

The checks validate both probes, Flyway history, owned schemas and synthetic
fixtures; reject the other service's credentials; round-trip synthetic Kafka and
RabbitMQ messages; check n8n readiness and built web assets; verify named-volume
persistence and migration replay; and confirm database failure affects only the
owner's readiness while its liveness and the other service remain UP.
Temporary topics, queues and persistence rows are removed. No real destination
is contacted. This does not test the future StudyCreated/n8n business workflow.

## Independent builds

```sh
cd services/accounts-access
./gradlew clean build
docker build -t uio/accounts-access:local .
```

Studies has the same commands in `services/studies/`. On Windows use
`./gradlew.bat`. Neither build needs the repository root or the other service.
The independent contexts are also used by Compose. There is no shared parent
application build or shared persistence entity module.

For the client, run `npm ci && npm run build` in `clients/web/`; `npm run dev`
starts the optional Vite development server. Compose serves the production build
through Nginx. No proxy to business APIs exists yet.

Versions are pinned in build files and lockfiles. Gradle verifies the downloaded
distribution checksum; the committed wrapper JAR was checked against Gradle's
published SHA-256. To intentionally update Java dependency locks, run
`./gradlew dependencies --write-locks` inside the affected service and review its
diff. Resolve from official registries and verify compatibility before updates.

## Stop, restart and diagnose

```sh
docker compose ps
docker compose logs --tail 100 accounts-access studies
docker compose down
docker compose up -d --wait --wait-timeout 240
```

`down` preserves named volumes, fixtures, broker data and n8n configuration.
Do not use `down -v` for an ordinary restart. For an intentional disposable reset,
`docker compose down -v` permanently removes this project's local volumes;
then restart using the retained `.env`. To rotate all generated credentials,
remove `.env` only after that deliberate volume reset and rerun setup.

If ports are occupied, stop the conflicting local process or adjust only the
host side of the Compose port mapping (and smoke URLs). If a component is
unhealthy, inspect its logs and Docker resource allocation before retrying
`up --build --wait`. A mismatch after editing credentials requires restoring
the original `.env` or a deliberate disposable reset.

## Sources and delivery boundary

[SCRUM-19](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-19) and
[Deployment and Operations](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5701640)
define this foundation. The complete product retains ten application databases
plus Valkey; the eight future service databases, Valkey and the MS-10 MQTT path
are not started by this two-service task. gRPC, Kafka and RabbitMQ remain
mandatory; their roles and later work are recorded in [module plan](module-plan.md).

See [dependency decisions](dependency-decisions.md) for verified build versions
and the educational-reference review. CI/CD, AWS deployment, authentication,
business contracts and the actual n8n notification are separate backlog work.
## Foundation acceptance

Use Java 25, Docker Linux containers, Python 3.10+ and OpenSSL.
To reproduce the CI job with 500 measured requests, run
`python scripts/test_foundation.py --api-only --load-duration 100`.
This mode signs in through the synthetic provider and calls the API directly.
It skips the web container, Chromium, browser assertions and screenshots.

For a manual browser run, install the locked web dependencies with
`npm ci --no-audit --no-fund` in `clients/web`, then run
`npx playwright install chromium` there. From the repository root, run either command below.

```sh
python scripts/test_foundation.py
python scripts/test_foundation.py --load-duration 100
```

The default is a short 30-second load check. The second command runs for
100 seconds. Use `--load-duration 900` for the 15-minute RNF-001 baseline.
Both runs create disposable, uniquely named containers, databases, an n8n volume,
temporary credentials and mTLS material under ignored `.local/foundation-*`.
They reuse the SCRUM-24 bootstrap, production workflow, adapters and validators.
They do not read the shared `.env`, modify shared volumes or connect to AWS.
Only their own containers, networks and volume are removed.

Application workloads use an internal Docker network without internet egress.
A local ingress proxy exposes the web, synthetic identity provider, readiness
and controlled destination on random loopback ports. It is the only container
attached to both the private network and an ingress network. Images and package
downloads happen during preparation, separately from the business runtime.

Chromium exercises the existing anonymous view, wrong-password rejection,
password login, protected study view and sign-out. The browser's signed session
then creates a study through REST; no study-creation screen exists or is added.
The runner verifies Kafka inbox records, RabbitMQ work, a successful persisted
n8n execution, visible local notification, signed callback and MS-02 result.
Authentication evidence uses an isolated RSA/JWKS/password provider implementing
the required Supabase protocol subset. MS-01's issuer, signature, expiry, active
account, role and exact provider-approval checks stay enabled. This is synthetic
evidence; real Google/Microsoft and institutional SCRUM-21 acceptance stays pending.
The synthetic issuer has an HTTPS identifier, while its explicitly configured
JWKS/directory endpoints use the validator's existing loopback HTTP allowance.
MS-01 shares only the disposable provider's network namespace for that loopback;
provider TLS and real provider behavior are not established by this fixture.

Negative cases cover missing/forged sessions, wrong role, revoked account/provider
approval, owner-field injection, owner-scoped idempotency, conflicting payloads,
idea/objective bounds and unsupported geography/version. The current REST
contract has no separate activity field or owner read/update routes: unknown
fields and access to those routes are rejected, rather than simulated as delivered
product features. Existing gRPC authorization tests remain separate evidence.

HTTP, Kafka, RabbitMQ and callback retries retain their identifiers and must keep
one logical study, command, notification and result. The recovery case commits an
HTTP request while both brokers are down, restarts MS-02 and the brokers, then
reconciles the original IDs. It also exercises the destination and facade callback
outages. After broker readiness, the runner explicitly restarts n8n and republishes
the same stored workflow to clear trigger deactivation/backoff after lost broker DNS; this is operator-style runtime
recovery, not a claim of immediate automatic n8n reconnection. It then verifies
destination readiness and redelivers the exact original command, because bounded
n8n attempts can dead-letter during that outage. This operator-style recovery must
also deduplicate an original delivery still in flight. Callback retry after worker
restart retains the exact durable body. Existing component suites retain
their lost-acknowledgement, poison-message, lease and retry-exhaustion coverage.

The load mix is 80% `/api/v1/account` reads, 19% idempotent
`POST /api/v1/studies` replays and 1% new creations, across 20 synthetic owners. Twenty initial creates
exercise the asynchronous pipeline, whose final cardinalities must match. An
open arrival schedule targets 5 requests/s with at most 20 concurrent workers;
the 30/100/200/900-second profiles cap measured requests at 150/500/1000/4500. CI uses
the 100-second profile, which reports short local evidence. The 900-second
profile remains available for sustained evidence. HTTP calls time out
at 10 seconds and the existing gRPC deadline is 5 seconds. Stop after five
unexpected errors or scheduling delay above two seconds. Route p95 must remain
at most two seconds and unexpected errors below 1%, both by route and separately
for reads, replays and new creations; workload truncation also
fails. MS-01 restarts before measurement so protected JVM/JWKS/directory paths
are cold; process-to-readiness time is outside interactive route latency. Provider
sessions renew before their real expiry. This mix does not benchmark unique
study creation at 5/s or establish capacity of unimplemented routes.
The functional setup, seeds and measured traffic create at most 26/29/34/69 logical
studies in the 30/100/200/900-second profiles,
below ten per owner, with
the same number of logical events, commands, notifications and persisted outcomes.

Reports include route latency samples, counts, errors, stop conditions, drain time,
recovery timing, JUnit, screenshots, a sanitized correlation trace, executed JAR
SHA-256 values, source SHA/dirty status and container image IDs/registry digests.
JUnit distinguishes browser, integration/functional and load checks. Unit/security
evidence also includes a real SQLite snapshot/file-release regression, so Windows
can remove private n8n snapshots after exporting the sanitized execution records.
Existing unit/security
and component JUnit remain in their existing service/web jobs. Publish only the
CI allowlist: never upload `.env`, TLS, n8n SQLite databases or credentials.

Synthetic geography remains `SYNTHETIC_UNVERIFIED`, audiences remain hypotheses,
and no paid geographic/model adapter, demand/demographic inference or survey
publication participates. Local results do not satisfy RNF-026's QA saturation
curve, QA/main release deployment or authorized production load checks. SCRUM-25
deployment, desktop/mobile execution and complete product acceptance remain pending.
