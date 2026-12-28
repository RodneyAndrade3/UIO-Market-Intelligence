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
exposes a public storage URL. Network transport and UI are separate work.
