# Studies (MS-02)

Java 25 / Spring Boot 4.2.0, independently built with Gradle 9.2.1. Plain Java
domain rules and application ports sit inside gRPC and owned JDBC adapters.
MS-02 alone writes `studies_db`; MS-01 has no study SQL or credentials. Flyway V1
is preserved; V2 adds Draft studies, immutable receipts and pending outbox records.
V3 adds durable fact delivery, inbox receipts and addressed notification work.
MS-02 runs the relay/projection workers; MS-01 retains the public REST facade.

## CreateStudy v1 and service identity

The canonical [Protobuf](../../contracts/protobuf/uio/studies/v1/studies.proto)
is copied into each independent Docker context. Generated Java stays in ignored
`build/`. `python scripts/check_study_contracts.py` rejects stale Protobuf,
geographic fixture and served OpenAPI snapshots; CI runs it too.

The server requires mTLS and a client certificate issued by its configured trust
CA with URI SAN `spiffe://uio/ms-01`. A trusted chain for another service fails
authorization. MS-01 verifies the server chain and DNS hostname. There is no
plaintext mode or network-only authentication. The trusted MS-01 envelope holds
the verified internal account, provider issuer/subject, current active/verified
state and roles, plus a generated correlation UUID. MS-02 validates it and
requires STUDY_OWNER locally. Certificate issuance must restrict who can obtain
the MS-01 identity; that workload is trusted to assert only verified actors.

MS-01 uses a five-second deadline; the server limits messages to 32 KiB. Invalid
input maps to INVALID_ARGUMENT / HTTP 400; conflicting content to ALREADY_EXISTS /
409; missing owner permissions to PERMISSION_DENIED / 403; storage/lock failures
to UNAVAILABLE / 503. Deadline expiry maps to 504 and identity/protocol failures
to 502. Retry uncertain outcomes with the same key and content: a commit may
precede a lost response.

## Geography and audience

Only `synthetic:quito-pilot`, version 1, is available before MS-03. Its fabricated
contract describes a 500 m circle in Quito and always returns `synthetic: true`
and `SYNTHETIC_UNVERIFIED`. The study stores a reference and coverage/status,
never places, competitors, provider records or simulated validation success.
Incomplete input, unknown reference and unsupported version have explicit errors.
Replacing this adapter with authorized MS-03 integration needs separate acceptance.
Audience text is a proposed hypothesis; omission/blank means UNKNOWN. The API
cannot assert validated customer evidence. No discovery, inference or surveys run.

## Atomic creation and retry

Each owner and `CreateStudy:v1` operation has an independent key namespace.
Keys contain 1–128 ASCII letters, digits, `.`, `_`, `:`, or `-`. SHA-256 of the
versioned business fields binds content; JSON field order and actor correlation
are not content. Strings are preserved exactly; omitted/empty audience are
equivalent. Identical input returns the immutable creation snapshot (HTTP 200),
changed content returns 409, including competing concurrent requests. Another
owner never receives that owner's receipt or study. No read/list/update route
is added. Receipts have no automatic expiry.

A PostgreSQL transaction-scoped advisory lock serializes owner/operation/key
across processes, with a three-second lock timeout. Hash collisions only
serialize unrelated requests. A composite primary key durably constrains receipts.
Study, receipt and StudyCreated outbox commit in one transaction; any insert
failure rolls back all three. Original snapshots survive service restart.
Outbox columns hold event identity, environment, schema/aggregate versions,
correlation and occurrence time, alongside JSON payload. The
[event schema](../../contracts/events/studies/v1/StudyCreated.schema.json)
describes the envelope assembled from those columns. A committed row becomes
eligible for the Kafka relay; commit alone does not establish publication.

## Delivery and recovery

The MS-02 workers publish committed facts to Kafka, project them into one
logical command using the owned inbox/receipt transaction, and dispatch to
RabbitMQ with confirms and mandatory routing. See the
[event delivery contract](../../contracts/events/README.md) and
[SCRUM-24 command/idempotency contract](../../contracts/commands/README.md).
The n8n consumer and signed callback remain SCRUM-24.

Each durable claim commits before broker I/O, increments attempts and holds a
60-second lease with a unique fencing token. Concurrent workers use PostgreSQL
`FOR UPDATE SKIP LOCKED`. A restart can reclaim expired leases; an expired final
attempt becomes FAILED. Only the current token can finish or reschedule work.
Five attempts use exponential backoff starting at two seconds, capped at five
minutes. Broker calls have bounded timeouts. The scheduler polls every second;
Kafka infrastructure failures back off up to one minute while keeping offsets
uncommitted. Pending inbox rows are processed independently from Kafka replay.
No payload/credential/exception message is logged; only failure class names are
stored. SQL/broker outages cannot establish successful publication.

Inspect failures using the owner's SQL connection:

```sql
SELECT event_id, delivery_state, attempts, next_attempt_at, last_error FROM studies.outbox
WHERE delivery_state = 'FAILED';
SELECT id, topic, partition_id, record_offset, attempts, last_error FROM studies.event_inbox
WHERE delivery_state = 'FAILED';
SELECT command_id, event_id, attempts, last_error FROM studies.notification_command
WHERE delivery_state = 'FAILED';
```

Preserve failed rows and diagnostic evidence. Repair broker availability,
topology/permissions or a deployed handler defect first. Confirm the original
environment and identity, then reset only the reviewed FAILED row in a local
transaction. For example, bind `:command_id` to the selected UUID:

```sql
BEGIN;
SELECT command_id, event_id, body FROM studies.notification_command
WHERE command_id = :command_id AND delivery_state = 'FAILED' FOR UPDATE;
UPDATE studies.notification_command
SET delivery_state = 'PENDING', attempts = 0, next_attempt_at = now(),
    lease_token = NULL, lease_until = NULL
WHERE command_id = :command_id AND delivery_state = 'FAILED';
COMMIT;
```

Use the same procedure for `studies.outbox/event_id` or `studies.event_inbox/id`.
Retain original bodies, event/command/correlation IDs and receipts; never delete
receipts or regenerate IDs to retry. Malformed, foreign-environment or conflicting
identity records stay quarantined unless a reviewed compatible handler can
process the unchanged record. Poison work is never automatically requeued after
its attempt budget. Kafka may advance past a terminal quarantine because the raw
record is retained in SQL. Dead-lettered RabbitMQ consumer work follows the
separate recovery contract. These guarantees establish one logical command and
at least once physical delivery; they do not prove exactly once notification.

## Configuration and checks

Runtime requires `DB_URL`, `DB_USER`, `DB_PASSWORD`, `SERVICE_CERTIFICATE`,
`SERVICE_PRIVATE_KEY` and `SERVICE_TRUST_CERTIFICATE` (PEM files). gRPC listens
on `STUDIES_GRPC_PORT` (9091 default), without a Compose host port. Health uses
HTTP 8080. `UIO_ENVIRONMENT` defaults to local. Deployment must supply managed
service certificates; no AWS or PKI deployment is performed.

Delivery is enabled by default. Set `KAFKA_BOOTSTRAP_SERVERS`, `RABBITMQ_HOST`,
`RABBITMQ_PORT`, `RABBITMQ_USER`, `RABBITMQ_PASSWORD` and `RABBITMQ_VHOST`;
Compose supplies the local values and scopes topics/queues to `UIO_ENVIRONMENT`
(lowercase letters, digits and hyphens, at most 32 characters). The local worker
creates a three-partition Kafka topic with replication factor one and durable
RabbitMQ quorum topology. Broker ACLs, TLS, replication and provisioning for
nonlocal deployments require deployment hardening. No cloud resources are changed.
`UIO_DELIVERY_ENABLED=false` permits the independent REST/gRPC regression runner
to test study persistence without brokers; the dedicated delivery suite always
uses all three real dependencies.

```sh
bash services/studies/gradlew -p services/studies --no-daemon clean check bootJar
python scripts/check_study_contracts.py
python scripts/test_studies.py
python scripts/test_event_delivery.py
docker build -t uio/studies:local services/studies
```

Windows uses `gradlew.bat` and JAVA_HOME pointing to JDK 25. Integration needs
Docker Linux containers and OpenSSL (`--openssl PATH` overrides discovery).
The runner creates a disposable PostgreSQL 17 container with separate test
databases, random credentials and temporary certificates under ignored `.local`.
It checks V1 upgrades, retained data, concurrent keys/content, injected outbox
failure/rollback, login regressions, real REST→mTLS/gRPC→SQL, owner isolation,
service identity negatives and replay after process restart. It stops only its
own container/processes; existing local databases are untouched.
`-PstudyIntegration check` attaches the corresponding integration task to each
service check with explicit test variables; absent variables fail. Ordinary
unit/image builds need no database. The CI integration job runs the full runner.

The delivery runner creates only disposable, randomly named containers, loopback
ports, synthetic credentials and its own database. JUnit exercises uncommitted
and rolled-back studies, concurrent duplicate events, atomic projection rollback,
lost Kafka/RabbitMQ confirms, expired leases and fencing, poison/conflicting
events, bounded failure/recovery, mandatory returns, real broker outages, queue
persistence after RabbitMQ restart and actual MS-02 process restart. It preserves
logs under ignored `.local/delivery-*` and removes only its own containers.
CI runs `deliveryTest` and uploads actual JUnit XML, reports and broker logs while
retaining all existing checks. No n8n destination or external provider is called.

Implementation reference: [gRPC Java TLS and client authentication](https://github.com/grpc/grpc-java/blob/master/SECURITY.md).
Delivery references: [Kafka producer acknowledgements and idempotence](https://kafka.apache.org/41/javadoc/org/apache/kafka/clients/producer/KafkaProducer.html),
[RabbitMQ publisher confirms](https://www.rabbitmq.com/docs/confirms) and
[RabbitMQ Java client](https://www.rabbitmq.com/client-libraries/java-api-guide).

## Notification result reception

`Studies.RecordNotificationOutcome` is private and uses the same required MS-01
mTLS workload identity as study creation. MS-02 verifies environment plus the
existing command/event/correlation relationship before persisting one logical
result in `studies.notification_outcome`. Concurrent identical callbacks replay;
contradictory callbacks are rejected and recorded for review. Broker dispatch
remains distinct from that result. A callback timeout does not authorize a new
command or notification ID. See [callback protocol](../../contracts/commands/README.md)
and [n8n execution, controlled destination and recovery](../../workflows/n8n/README.md).
