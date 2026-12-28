# MS-09 Reports

[SCRUM-68](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-68) implements
local composition and review for RF-030, RF-031 and RF-047. The Java entry point
is `ec.uio.reports.application.ReportRevisions`, constructed with a trusted clock.

## Trust and evidence

Each call requires an authenticated actor from MS-01 and the current study,
owner and authorized cut from a trusted lookup. Follow the
[study authorization contract](../../contracts/authorization/v1/README.md).
Never accept identity, ownership, current versions or source rights from a form.
Absent reports, wrong parents and unauthorized accounts share the same
`PrivateResourceNotFound` outcome.

Supply a validated MS-08 snapshot to `create`. Its snapshot UUID, study version,
evidence version and UTC cutoff must match the current cut. Each finding retains
its source reference, version, observation date and rights. Upstream services
must check the source belongs to the study, authorize reuse and validate the
claims. This module preserves those inputs and rejects dates beyond the UTC
cutoff day. Reusing a snapshot UUID with different content fails.

A draft includes the owner, coverage, limitations and all eleven sections.
Empty sections are marked missing. Findings distinguish observations,
interpretations, conflicts, missing commercial values and audience hypotheses.
Only actual survey results carry sample sizes and sampling limitations.
The report warns that proximity cannot establish demographics or demand.
Composition never fills gaps, estimates respondents or computes a viability score.

## Owner review

1. Call `create` or `read` and present the entire revision to the owner.
2. Pass the displayed revision's `expected()` value (UUID, version and digest)
   to `edit` or `review`. An edit replaces the complete list of human notes,
   preserves all evidence and creates a new draft with a fresh revision UUID.
3. Require explicit owner confirmation for `review`. The transition from
   `DRAFT` to `REVIEWED` records the exact revision, reviewer and UTC instant.
   Historical versions remain readable by the authorized owner, including
   reviewed versions followed by further edits.

The digest is lowercase SHA-256 over the compact UTF-8 JSON of the full
`Report` record. Properties sort alphabetically, sections follow topic order
and lists retain their supplied order. Review metadata is outside the content.
An independently encoded fixture verifies the digest.

After observing a newer authorized cut, the instance rejects writes using an
older one. A new snapshot must advance at least one of the study version,
evidence version or cutoff without decreasing any of them. Compose a new
report for changed evidence.

## Local verification

With JDK 25 and the Gradle 9.2.1 wrapper and locked dependencies cached,
run from the repository root on Windows with `JAVA_HOME` pointing to JDK 25.

```powershell
.\services\studies\gradlew.bat -p services/reports --offline clean check
```

On Linux use `sh services/studies/gradlew -p services/reports --offline clean check`.
JUnit exercises domain validation, full review flows and 64 attempts to
approve a single draft on eight threads. This checks correctness under
contention. Checkstyle runs for production and test code.

## Durable revisions and private PDF

Run `python scripts/test_reports_database.py` with Docker and Java 25.
Add `--offline` when dependencies are cached. The script creates disposable
PostgreSQL on loopback and exercises the Flyway migration and persistence rules.

`ReportStore` locks writes per study, validates the exact snapshot and checks
the current owner. Every write requires a trusted final authorization callback.
Reads require the same current cut, including historical versions. The last
report lookup selects the most recently created report on that cut, even when
an older report was subsequently edited. The caller supplies the current
authorized snapshot and must recheck access before returning private data.

PDF rendering requires a review of the exact revision. A local archive writes
private files atomically and requires mode 0700 on POSIX. The archive never
exposes a public storage URL. The client UI is separate work.

## Private gRPC

MS-09 accepts the authenticated MS-01 workload only. MS-01 delegates a
verified active study owner, checks the latest authorized evidence version
and supplies the study revision on writes. MS-09 resolves the Draft scope
from MS-02 and receives the current gap snapshot directly from MS-08.
The server repeats the lookup before committing a write or returning a
private read. A changed analysis cut requires composing a new report.

`Create` starts a draft. `Last` returns the latest revision of the newest
report for the authorized cut. `Read` takes an exact report UUID and version
for that cut. `Edit` and `Review` require the exact displayed revision and
digest. `Export` returns private bytes only for a reviewed revision.

Configure `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and
`SPRING_DATASOURCE_PASSWORD` for the reports database. The server uses
`UIO_REPORTS_PORT`, `UIO_REPORTS_STUDIES_HOST`, `UIO_REPORTS_STUDIES_PORT`,
`UIO_REPORTS_ANALYSIS_HOST` and `UIO_REPORTS_ANALYSIS_PORT`. Use an isolated
`UIO_REPORTS_TLS_DIR` containing only `ca.crt`, `reports.crt` and `reports.key`
and a private `UIO_REPORTS_OBJECT_DIR` for PDF files.

The local verification script also checks canonical protobuf copies, builds
the JAR and tests mTLS with synthetic MS-02 and MS-08 peers. It races eight
approvals across two servers and checks 100 reads. CI builds a local image.

## Optional private object archive

The default `UIO_REPORTS_ARCHIVE=disk` uses the local directory only. An
explicit `s3` value enables the optional write-only adapter. It requires
`UIO_REPORTS_REGION`, `UIO_REPORTS_BUCKET` and a twelve-digit
`UIO_REPORTS_BUCKET_OWNER`. The application requests server-side encryption,
sets private no-store caching, checks the expected bucket owner and returns no
object URL. Restrict the deployment identity to writes under the configured
private prefix and block public bucket access.

The adapter test uses synthetic credentials and a loopback HTTP listener.
No external account or bucket is required for the test suite.
