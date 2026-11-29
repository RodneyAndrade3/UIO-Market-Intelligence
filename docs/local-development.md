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
Run `python scripts/study_tls.py` before starting Compose to create ignored,
two-day synthetic local certificates. Existing TLS files are never overwritten;
rotate expired files explicitly while services are stopped. Deployment
certificates require managed issuance.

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
