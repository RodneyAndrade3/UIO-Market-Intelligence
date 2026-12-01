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
creates a three-partition Kafka topic and durable RabbitMQ quorum topology.
Transport and topic validation follow the contract below. No cloud resources are changed.
`UIO_DELIVERY_ENABLED=false` permits the independent REST/gRPC regression runner
to test study persistence without brokers; the dedicated delivery suite always
uses all three real dependencies.

```sh
bash services/studies/gradlew -p services/studies --no-daemon clean check bootJar
python scripts/check_study_contracts.py
python scripts/test_studies.py
python scripts/test_event_delivery.py
python scripts/test_event_delivery.py --local-plaintext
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

The delivery runner defaults to mutual TLS and creates only disposable, randomly
named containers, loopback ports, synthetic credentials and its own database.
`--local-plaintext` explicitly selects the isolated local regression. JUnit exercises uncommitted
and rolled-back studies, concurrent duplicate events, atomic projection rollback,
lost Kafka/RabbitMQ confirms, expired leases and fencing, poison/conflicting
events, bounded failure/recovery, mandatory returns, real broker outages, queue
persistence after RabbitMQ restart and actual MS-02 process restart. It preserves
logs under ignored `.local/delivery-*` and removes only its own containers.
CI runs `deliveryTest` and uploads actual JUnit XML, reports and broker logs while
retaining all existing checks. No n8n destination or external provider is called.

## Secure messaging contract

Set `UIO_ENVIRONMENT=qa` and `MESSAGING_PROFILE=mtls` for QA. The default
`local-isolated` profile permits plaintext only in `local`, `test` and `test-*`
environments; it cannot start in QA or another nonlocal environment. These test
names are reserved for disposable local fixtures. Never use them for a release.
Nonlocal delivery cannot be disabled. Invalid profiles, missing credentials,
missing explicit broker endpoints/vhost,
unreadable/empty stores, invalid store passwords, expired client certificates
and invalid quorum values fail startup before workers claim work. Error messages
name the configuration field and omit its value and the underlying store exception.

| Variable | Contract |
| --- | --- |
| `KAFKA_BOOTSTRAP_SERVERS` | Comma-separated private broker DNS names and TLS ports. Advertised broker names must also match server SANs. |
| `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_VHOST` | Private AMQPS DNS name, explicit TLS port (normally 5671), owner-scoped vhost. |
| `RABBITMQ_USER`, `RABBITMQ_PASSWORD` | Dedicated application credentials. RabbitMQ requires both the trusted client certificate and AMQP authentication/authorization. |
| `KAFKA_TLS_TRUSTSTORE`, `RABBITMQ_TLS_TRUSTSTORE` | Readable PKCS#12 files with trusted issuing CA certificate entries, mounted for MS-02 only. |
| `KAFKA_TLS_TRUSTSTORE_PASSWORD`, `RABBITMQ_TLS_TRUSTSTORE_PASSWORD` | Secret store passwords supplied through owner-specific secret distribution. |
| `KAFKA_TLS_KEYSTORE`, `RABBITMQ_TLS_KEYSTORE` | PKCS#12 private-key entries and certificate chains for the MS-02 client identity; clientAuth EKU. |
| `KAFKA_TLS_KEYSTORE_PASSWORD`, `RABBITMQ_TLS_KEYSTORE_PASSWORD` | Secret passwords; the key password must equal its store password. |
| `KAFKA_REPLICATION_FACTOR`, `KAFKA_MIN_INSYNC_REPLICAS` | Nonlocal defaults 3 and 2, respectively; lower values are rejected. Local isolated defaults are 1 and 1; synthetic mTLS tests may explicitly use these too. min-ISR must be positive and no greater than RF. |

Kafka producer, consumer and administrator share the same SSL identity/trust
configuration, TLS 1.2/1.3 and mandatory HTTPS hostname identification. RabbitMQ
uses a validating JSSE trust manager, client key manager and explicit hostname
verification. There is no trust-all or hostname-verification bypass setting and
no plaintext fallback after a TLS failure. Rotate mounted stores/passwords and
restart the service to load a new identity; preserve the durable work and receipts.
The table names are also the exact Spring property keys: the private mounted
application.yaml may supply them as top-level keys instead of environment
variables. The existing `uio.delivery.*` properties remain the local endpoint
contract; nonlocal endpoints require the explicit table keys.

Before publishing or consuming a topic, MS-02 creates it with explicit RF and
min-ISR, or describes the existing topic and verifies every partition's replica
count and the effective `min.insync.replicas`. An existing incompatible topic is
rejected repeatedly, without marking it ready, publishing a fact, consuming an
offset or spending a fact's retry budget. MS-02 does not reassign replicas or alter
an existing topic to make it pass. Operators must review migration/reassignment
and retained records first. Startup validation checks configuration; broker
availability and topic checks retry with the existing bounded worker behavior.
This is not a broker readiness or cloud acceptance signal.

The mTLS suite exercises valid connections, wrong CA, wrong hostname and missing
client certificates for the Kafka administrator, producer and consumer, plus
RabbitMQ wrong credentials and transport failures. It rejects existing RF/min-ISR
mismatches. The full delivery recovery/replay suite runs over the valid secure
connections, including real broker and MS-02 process restarts, lost confirms,
stable original IDs and one logical command per event. Physical at-least-once
redelivery remains intentional. The fixtures use a single broker/member with
RF=1/min-ISR=1; they do not establish QA quorum or zone-loss acceptance.

### Infrastructure dependencies before QA

The [QA runbook](../../infra/terraform/README.md) remains the deployment boundary.
Provisioning brokers and changing Terraform are outside this application change.
The release owner must supply three Kafka brokers with RF=3/min-ISR=2, private
advertised/discovery DNS and serverAuth certificates matching every advertised
name; require client certificates on every application listener, disable public
or plaintext application access and bind the MS-02 certificate principal to
scoped topic/group ACLs. MS-02 needs topic Create/Describe/DescribeConfigs, topic
Write/Read and consumer-group permissions; do not grant cluster administration.
Existing topics need reviewed replica reassignment and effective min-ISR checks.

RabbitMQ needs a private TLS listener with peer verification and missing-client-
certificate rejection, an MS-02 trust policy, dedicated AMQP user/vhost permissions
and three-member durable quorum queues. The automation adapter/n8n consumer needs
its own AMQPS trust, hostname checks and credentials before activation; this change
configures MS-02 only. The existing notification/callback protocol is unchanged.
The current ASCP owner bundle exposes application.yaml, tls.crt, tls.key, ca.crt
and rds-ca.crt; it does not yet expose broker PKCS#12 files. Extend the MS-02-only
owner secret/file mount contract, or provide a separately reviewed read-only
broker store mount, before release. Keep passwords in scoped secret configuration
and verify store paths and configuration in the release manifest without embedding
secret values, private keys or store files in Git, Terraform values or artifacts.

Approved messaging/availability choices, effective roles and quotas, DNS/origin
controls, immutable image digests, broker data/offset/message and n8n recovery,
zone-loss tests and deployed sign-in → study → notification → signed callback
acceptance remain pending. Local success does not authorize AWS deployment,
cleanup, IAM/DNS changes, ECR publication or promotion.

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
