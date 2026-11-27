# Local verification — SCRUM-19

Verified on 2026-11-27 on Windows with Docker Desktop Linux containers (amd64),
Docker Engine 29.4.0 and Compose 5.1.1. Java containers ran Temurin 25.0.5.1.
This is local foundation evidence, not QA, production or business-flow acceptance.

## Results

| Check | Observed result |
| --- | --- |
| Independent Accounts and Access build | Gradle 9.2.1 `clean build dependencies --write-locks` succeeded with Boot 4.2.0 |
| Independent Studies build | Same command succeeded in its own build; no dependency on the other service |
| React build | `npm ci` and `npm run build` succeeded with Node 22.22.2 / Vite 8.4.0 |
| React production dependency audit | `npm audit --omit=dev --audit-level=high`: zero vulnerabilities reported |
| Compose configuration | `docker compose config --quiet` succeeded |
| Complete image build and startup | `docker compose up --build -d --wait --wait-timeout 240` succeeded |
| Extended runtime verification | `python scripts/smoke_local.py --check-persistence --check-recovery` exited 0 |
| Final runtime state | All eight containers running and healthy |
| Secret exclusion | Generated `.env`, build outputs, caches and local logs ignored by Git |

The runtime smoke check produced these results:

```text
PASS two service health probes; business and login routes remain absent
PASS owned schemas, Flyway history, synthetic fixtures and credential isolation
PASS Kafka produce/consume round trip
PASS RabbitMQ publish/get round trip
PASS n8n readiness and web production assets
PASS owned schemas, Flyway history, synthetic fixtures and credential isolation
PASS database volumes and idempotent migration startup after container recreation
PASS database outage affects only owner readiness; liveness and Studies stay UP; owner recovers
```

Each Flyway history contains exactly one successful V1 and each owned schema
exists. The opposite database user's credentials were rejected over the
container network using PostgreSQL password authentication. Both database
containers and both apps were recreated while retaining newly inserted
synthetic persistence probes; the probes survived and were then removed.
Stopping Accounts PostgreSQL made Accounts readiness return 503 while its
liveness and Studies readiness stayed 200. Restarting the database restored
Accounts readiness to 200 without restarting its app.

Kafka and RabbitMQ checks used temporary synthetic infrastructure messages and
removed their topic/queue. n8n has no active workflow or external destination.
Gradle has no unit test sources yet because business behavior is not introduced
in this task; the smoke checks exercise actual containers and PostgreSQL rather
than an in-memory substitute.

## Image records

Observed local image digests after the verified build (not ECR release artifacts):

```text
postgres:17.7-alpine
  sha256:bb377b7239d2774ac8cc76f481596ce96c5a6b5e9d141f6d0a0ee371a6e7c0f2
apache/kafka:4.1.2
  sha256:5cc2a2fd93fa2687b44015eee04fb2c3edd9e526bd64bf8bec5ff1e268772e0e
rabbitmq:4.2.1-management-alpine
  sha256:f1f1ec0bb9b5cb55335a433c00e2f4804bdf90f513e53260ce47b82d2165de24
docker.n8n.io/n8nio/n8n:2.49.8
  sha256:9a83f64039070a846723cdf7d95b85db9ad1e6fadb38cad1ca12eceb04e04f33
uio/accounts-access:local
  sha256:07e727ba8cfcadef2f96db8c6240c6930cbd66f07247ff2285a224a7953a6d8b
uio/studies:local
  sha256:80c308673c07d8797994f56330179613fb282acdca2cf8575e89caf6e8a51889
uio/web:local
  sha256:c3ceaff4c291406595e1d342ed0ed05d793f6d7c37deaec43343d883063797c4
```

The Gradle 9.2.1 wrapper JAR SHA-256 matched
`423cb469ccc0ecc31f0e4e1c309976198ccb734cdcbb7029d4bda0f18f57e8d9`.
The wrapper verifies the distribution SHA-256 from its committed properties file.

## Review boundary

PR #2 (SCRUM-18) was inspected and squashed into `dev` before creating
`chore/SCRUM-19-local-environment` from updated `dev` at
`a6ba0cec41337ce42fd115deab2d6ab4282c7b3c`.
The active rules required a PR and resolved conversations, with zero required
approvals, no bypass actors and no configured required CI checks. There were no
review conversations or changes requested on PR #2.

No login, authorization behavior, study creation, business gRPC method, Outbox
relay, StudyCreated publication, notification delivery, MQTT integration or
cloud deployment is certified by these checks. Those remain their corresponding
implementation tasks, as described in the [module plan](module-plan.md).
