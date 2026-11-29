# Studies (MS-02)

Java 25 / Spring Boot 4.2.0, independently built with Gradle 9.2.1. Plain Java
domain rules and application ports sit inside gRPC and owned JDBC adapters.
MS-02 alone writes `studies_db`; MS-01 has no study SQL or credentials. Flyway V1
is preserved; V2 adds Draft studies, immutable receipts and pending outbox records.
No business REST endpoint or broker publisher runs here.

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
describes the envelope assembled from those columns. `published_at` stays null.
Kafka/RabbitMQ relay, retry and delivery belong to SCRUM-23; a committed row does
not establish publication.

## Configuration and checks

Runtime requires `DB_URL`, `DB_USER`, `DB_PASSWORD`, `SERVICE_CERTIFICATE`,
`SERVICE_PRIVATE_KEY` and `SERVICE_TRUST_CERTIFICATE` (PEM files). gRPC listens
on `STUDIES_GRPC_PORT` (9091 default), without a Compose host port. Health uses
HTTP 8080. `UIO_ENVIRONMENT` defaults to local. Deployment must supply managed
service certificates; no AWS or PKI deployment is performed.

```sh
bash services/studies/gradlew -p services/studies --no-daemon clean check bootJar
python scripts/check_study_contracts.py
python scripts/test_studies.py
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

Implementation reference: [gRPC Java TLS and client authentication](https://github.com/grpc/grpc-java/blob/master/SECURITY.md).
