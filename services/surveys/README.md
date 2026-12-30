# MS-07 Surveys

[SCRUM-30](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-30) starts with
the Java domain rules for RF-021 through RF-024 and RF-045 in the
[requirements](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5799937).

Owners can save an incomplete draft. Approval requires an explicit audience
confirmation, a recruitment plan with a population and method, and 1 to 20 questions.
An optional response target must be between 1 and 500 and requires a sampling rationale.
The response store must independently enforce the quota at submission time. Each question includes
its purpose, rationale, answer type and requiredness. The initial answer types
are free text, single choice and multiple choice. Choice questions have at least
two distinct nonblank options. Free text has none.

The caller supplies a server-generated questionnaire ID, a trusted clock, an
authenticated actor from MS-01 and the current authoritative study from MS-02.
Check [study and parent ownership](../../contracts/authorization/v1/README.md)
on each operation. Approval freezes one content revision and records its owner
and timestamp. It does not publish a form or generate survey responses.

## Storage

Apply the Flyway migration in `src/main/resources/db/migration` to the
service-owned `surveys_db` and supply a PostgreSQL data source with auto-commit.
Only the authenticated service should call `SurveyDrafts`. Each operation
requires a current trusted actor and study. Queries match the study, persisted
owner and questionnaire together. A unique slot from 1 to 5 caps creation per
study even when multiple instances race. Edits increase the content version.
Approval keeps that version and records the approving owner and UTC instant.
Each write checks the expected version and absence of approval in PostgreSQL.

## Local checks

With JDK 25 and Gradle 9.2.1, run `./services/surveys/gradlew -p services/surveys check` at the
repository root. The checks use JUnit and Checkstyle, with locked dependencies.

Run `python scripts/test_survey_database.py` after the Gradle build to run both
database suites with Docker and a disposable PostgreSQL instance.

For manual database integration, use a disposable local PostgreSQL database named
`surveys_test` at 127.0.0.1 owned by `survey_tester`. Set `SURVEYS_TEST_PORT`
and `SURVEYS_TEST_PASSWORD` in the test environment, then run
`./services/surveys/gradlew -p services/surveys postgresTest`. The suite applies Flyway and writes
synthetic data. It checks owner isolation, persisted approval, the five-survey
quota and concurrent edits and approvals.

## Publication, collection and results

Use a single trusted UTC clock for `SurveyDrafts` and `PostgresPublications`.
Set a positive attempt budget per form per minute when constructing the
PostgreSQL adapter. Each form read or submission uses one attempt, including
invalid answers reaching the adapter. The budget is shared across instances.
Malformed requests rejected before storage and unknown tokens still require
edge rate limits. Use a bounded request size and suppress body and token logging
when connecting MS-01.

* `Publications.publish` checks owner, parent and exact approved revision. It
  snapshots that content once and returns an opaque 256-bit random capability
  once. Store only its SHA-256 digest in PostgreSQL. Never use a study or
  questionnaire ID as a public credential.
* `form` returns only title, version, notice version and respondent-facing
  questions. Read and submission are allowed from the opening instant inclusive
  to the closing instant exclusive. Owner closure and revocation stop both
  operations immediately and preserve received responses. All three operations
  serialize on the publication row.
* `submit` requires explicit notice acceptance, the exact form and notice
  versions, a client-generated UUID per attempt series and nonempty answers.
  Positions start at 1. Omit unanswered optional questions. Free text and
  single choice take one value. Multiple choices must be unique listed options.
  While authorized, retries with the same UUID and canonical answers return
  the same receipt, even at capacity. Reusing that UUID with different answers
  fails. This prevents retry duplicates and cannot identify unique people.
  The sample target is planning metadata. The independent hard cap is 500.
* `summary` requires the current owner and study. Valid answers determine each
  question's denominator. A respondent selecting multiple options counts once
  in that denominator. Percentages use two decimal places with half-up rounding,
  or null for a zero denominator. Missing answers and excluded invalid entries
  are separate. Invalid incoming requests never enter the response count. Free
  text contributes to completion counts only. Nothing is sent to models.

Keep the bounded load workload separate from the default checks. Use the same
disposable database settings as above and run
`./services/surveys/gradlew -p services/surveys postgresTest postgresLoad`. Inspect
`services/surveys/build/test-results/postgresLoad/` for JUnit output. The test
uses one initial write, 498 concurrent writes on six workers, eight simultaneous
attempts for the remaining slot, and one authorized replay. It asserts 500
recorded responses, seven quota rejections and the same receipt for the replay.
The domain suite separately checks four out of ten valid respondents (40.00%),
one excluded response, missing answers and zero denominators.

The PostgreSQL suites use synthetic test data. They exercise competing submissions
for the last slot after 499 accepted responses, duplicate receipts across
concurrent retries, owner isolation, consent, rate limits, close and revoke.
This workload measures the application and database together. It does not
exercise a network endpoint.

## Service and trust boundaries

Run `./gradlew check bootJar` in this module and launch `build/libs/surveys.jar`
on Java 25. Spring Boot runs Flyway before the gRPC service starts. Configure
the following variables through the runtime environment.

| Variables | Purpose |
| --- | --- |
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | PostgreSQL JDBC connection for `surveys_db` only |
| `SERVICE_CERTIFICATE`, `SERVICE_PRIVATE_KEY`, `SERVICE_TRUST_CERTIFICATE` | Paths to the MS-07 certificate, key and trusted CA. The certificate needs client and server usage, the server DNS SAN and `spiffe://uio/ms-07`. |
| `SERVER_PORT` | Health port, default 8080. Readiness at `/actuator/health/readiness` includes PostgreSQL. |
| `SURVEYS_GRPC_PORT` | Internal gRPC port, default 9091, maximum request size 256 KiB |
| `STUDIES_GRPC_HOST`, `STUDIES_GRPC_PORT` | MS-02 TLS target, defaults to `studies:9091` |
| `SURVEYS_ATTEMPTS_PER_MINUTE` | Form-level attempt limit, default 120 |

Both methods in the [gRPC contract](../../contracts/protobuf/uio/surveys/v1/surveys.proto)
require an authenticated MS-01 certificate with the URI SAN `spiffe://uio/ms-01`.
MS-01 remains the public REST facade. MS-07 resolves every owner request
against MS-02 with a two-second deadline over mTLS. Reads request `SURVEY_READ`
and writes require an expected study revision and request `SURVEY_WRITE`.
The caller must be active, verified, a study owner and the current owner of
the matching study in Draft state. Bind this module with matching MS-02
operations 9 and 10 and the MS-07 workload policy before integration.
The internal `Actor` and `Study` records must never come from a public request.

All gRPC payloads are UTF-8 JSON. Unknown properties, duplicate keys, trailing
documents and null objects are rejected. The owner request carries `access`
and the questionnaire `id` except for LIST and CREATE.

| Action | Payload | Reply |
| --- | --- | --- |
| LIST | Empty | `items` containing revisions and status (DRAFT, APPROVED, PUBLISHED, EXPIRED, REVOKED or CLOSED) |
| CREATE | `content` | Revision |
| READ | Empty | Revision |
| EDIT | `version`, `content` | Revision |
| APPROVE | `version`, `audienceConfirmed` | Approved revision |
| PUBLISH | `version`, ISO UTC `opensAt` and `closesAt`, `noticeVersion` equal to `v1` | `token` once |
| CLOSE, REVOKE | Empty | Empty object |
| SUMMARY | Empty | Summary of submitted responses |

Empty means either absent bytes or `{}`. A scheduled publication appears
as PUBLISHED before opening. The token only works during its active window.
`PublicForm` requests use the token in the private transport message. Reads
return Form, while `submit=true` takes a Submission and returns a Receipt.
This path intentionally omits personal account context. Serve the approved
v1 notice at the facade, require consent and enforce edge limits separately.

## Optional MS-01 facade

Set `UIO_SURVEYS_ENABLED=true` and `UIO_SURVEYS_HOST` on MS-01. The port
defaults to 9091 and can be overridden with `UIO_SURVEYS_PORT`. The client
uses the existing MS-01 workload certificate and trust chain.

The [REST contract](../../contracts/rest/studies-v1.openapi.yaml) documents
the owner routes, revision headers and two public POST operations. Send the
publication token in the request body only. Keep the token and response data
out of URLs and logs. The client must present the v1 notice before submission.

Run `python scripts/test_surveys.py --output .local/ci/surveys` from the
repository root with Java 25 and Docker. This starts seven local services,
two synthetic owners and disposable databases. The test checks approval,
private summaries, explicit consent, replay and closing. A 20-second load
exercise sends 100 requests at five per second, including reads, denied
cross-owner access and retries. JSON and JUnit results go to the output path.

## Remaining integration

RF-021 covers saved drafts and explicit approval of the reviewed version
here. The accepted-gap handoff from MS-08, interactive owner editing through
the clients, retention and environment acceptance remain separate. Never
log tokens or response contents. This service does not automatically recruit
respondents or generate synthetic answers in production.
