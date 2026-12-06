# Service boundaries and module plan

The backend uses hexagonal architecture: transport adapters map into application
ports; use cases depend on plain Java domain rules; storage and broker adapters
implement outbound ports. Domain code must not import Spring, JDBC, transport
DTOs or persistence objects. Each service owns one database and its migrations,
build, image and release. Calls cross versioned contracts, never SQL/entity imports.

| ID | Service / intended module | Owned database | Responsibility | SCRUM-19 status |
| --- | --- | --- | --- | --- |
| MS-01 | services/accounts-access | accounts_db | Current account and role checks, authentication, sole public REST facade and gRPC routing | Executable bootstrap, Flyway, health; no account/login behavior |
| MS-02 | services/studies | studies_db | Business idea, objective, ownership, lifecycle, study authorization and consistent-cut coordination | Executable bootstrap, Flyway, health; no study creation |
| MS-03 | services/geography-competition | geography_db | Authorized nearby competitor/context discovery, WGS84 radius, attribution and coverage | Local synthetic discovery, review and manual fallback; approved live coverage pending |
| MS-04 | services/sources-evidence | evidence_db | Owner evidence entry/import, provenance, permissions, review, private attachments and typed publication orchestration | Planned |
| MS-05 | services/products-prices | prices_db | Comparable products, currencies, dated prices, normalization and explicit unknowns | Planned |
| MS-06 | services/suppliers-quotes | suppliers_db | Supplier relevance, coverage, published offers versus confirmed quotes, conditions and contact provenance | Planned |
| MS-07 | services/surveys | surveys_db | Editable questionnaire drafts, recruitment plan, owner approval, immutable publication, actual responses and deterministic summaries | Planned |
| MS-08 | services/analysis | analysis_db | Gap assessment, prioritized collection, questionnaire generation, versioned snapshots, deterministic metrics and grounded interpretation | Planned |
| MS-09 | services/reports | reports_db | Source-grounded revisions, sample limitations, private PDF and human approval | Planned |
| MS-10 | services/audit-retention | retention_db | Audit projections, retention/purge, backup verification and minimal operational MQTT publication | Planned |

SCRUM-21 extends MS-01 with JWT verification, current account resolution and
[study authorization contracts](../contracts/authorization/v1/README.md), and the
web client with minimal access views. SCRUM-22 adds MS-02 Draft creation, mTLS gRPC, owned persistence and atomic outbox.
The SCRUM-19 status column above records the original foundation. The eight planned paths above are a
module plan, not claims that those services exist. Ten owned PostgreSQL databases
plus one derived Valkey cache remain the full target. Brokers and n8n are
integration infrastructure, not additional application microservices.

## Contracts and synthetic fixtures

- `contracts/protobuf/`: versioned internal gRPC contracts. Add CreateStudy in its
  owning task; callers forward verified identity and owners authorize locally.
- `contracts/events/`: versioned Kafka committed facts, including later StudyCreated.
- `contracts/commands/`: addressed RabbitMQ work, correlation and outcome schemas.
- `contracts/fixtures/`: explicitly synthetic samples for later connector and
  contract tests. These never prove provider permissions or actual discovery.
- `workflows/n8n/`: sanitized workflow exports, without credentials or recipients.

gRPC, Kafka and RabbitMQ are mandatory. Their future end-to-end path is MS-01
REST → authenticated internal gRPC → MS-02 owned commit/outbox → Kafka fact →
deduplicated RabbitMQ notification work → n8n → signed outcome callback through
MS-01. SCRUM-19 starts the brokers and n8n, but does not implement that path.

An eventual outbox needs atomic owner transaction writes, durable pending reads,
publish acknowledgement handling, retry/recovery and deduplicated consumers.
The educational example's incomplete relay is not reused or treated as delivery
evidence. SCRUM-22 implements the atomic pending outbox; SCRUM-23 adds its Kafka
relay and the MS-02 inbox/command worker with durable RabbitMQ dispatch. See
[delivery and recovery](../services/studies/README.md#delivery-and-recovery).

MQTT remains the isolated MS-10 → n8n operational telemetry path: TLS, topic ACLs,
QoS 1, event IDs, non-retained messages and bounded expiry; no study contents or
survey answers. Add it with MS-10 integration. WebSocket remains conditional on
a justified need for live updates, with authoritative reads/bounded polling for recovery.

## Client and delivery sequencing

`clients/web/src/models/`, `viewmodels/` and `views/` separate data, presentation
state and React rendering. SCRUM-21 adds invitation enrollment, sign-in/sign-out
and an initial protected study view. Study creation remains SCRUM-22; mobile and
desktop shells are planned.

SCRUM-21 supplies MS-01 sign-in/access and the owner authorization contract for
review. Follow with MS-02 study behavior and durable messaging/n8n work in their
own tasks. Independent service CI,
immutable image releases and Learner Lab QA deployment belong to SCRUM-25.
No cloud infrastructure is applied by this foundation.

Geographic discovery belongs to MS-03, commercial evidence review to MS-04,
gap/questionnaire/interpretation work to MS-08, real survey responses to MS-07
and human-reviewed reports to MS-09. Audience suggestions remain hypotheses;
synthetic places or place proximity do not establish demographics or demand.
Automated internet-wide commercial crawling remains outside mandatory pilot acceptance.

Sources: [Architecture and Scope](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5668868),
[Requirements](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5799937)
(RO-019, RO-024, RD-009), and
[SCRUM-19](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-19).
