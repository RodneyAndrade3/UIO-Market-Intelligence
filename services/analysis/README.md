# MS-08 Analysis

[SCRUM-67](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-67) implements the
first local gap assessment and owner decision rules for
[RF-025, RF-044 and RF-047](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5799937).
The Java 25 module includes a PostgreSQL journal for versioned assessments.

## Local verification

From the repository root with JDK 25 and Gradle 9.2.1 dependencies cached, run
`services/studies/gradlew.bat -p services/analysis --offline clean check` on Windows
or `sh services/studies/gradlew -p services/analysis --offline clean check` on Linux.
This uses the existing wrapper and the analysis module's own build and lockfile.
JUnit covers the rules and full in-memory workflows, including 32 competing
decisions and 200 synthetic studies on four threads. These are correctness checks.
They do not measure production throughput.

With Docker available, run `python scripts/test_analysis.py` for all checks.
Add `--offline` to use Gradle's dependency cache. The script starts a disposable
PostgreSQL 17.7 database on loopback and verifies migration, concurrent writes,
rollback, historical reads and durability across journal instances. It also
checks local protobuf copies against their canonical files, builds the runnable
JAR and runs mTLS tests using synthetic MS-02 and MS-04 peers. The bounded
load check covers 100 owner reads with four workers. CI builds a local image.

## Trusted input

Only an authenticated service may call `GapAssessments`. On **every** operation,
supply the active, verified MS-01 actor with the study owner role and the latest
MS-02 study owner and key. Follow the [authorization contract](../../contracts/authorization/v1/README.md).
An unknown resource, a different owner, or a different parent study produces
`PrivateResourceNotFound`. The requested key and expected plan revision are
independent of these trusted values.

The caller supplies a consistent `StudyCut`. The study version covers the
objective, optional explicit objective focus, activity and area. The evidence
version covers geographic coverage and observations. Advance the relevant
version whenever those inputs change, including rights or conflict flags.
Versions may advance independently. Neither can go backwards.

The upstream adapter must verify study membership, dates, permitted use,
current source rights and relevance to the objective and area. It must map
only actual customer evidence to `CUSTOMERS`. Place proximity, survey proposals
and hypotheses cannot establish demand. The cut rejects mixed study IDs and
duplicate accepted evidence IDs. It drops unaccepted observations and sorts
the rest by evidence ID. The result retains source and evidence revisions,
observation dates, rights descriptions, conflicts and limitations. Customer
observations require a sample limitation. Use the limitation field for missing
supplier terms. Prices require either a known nonnegative amount or an explicit
unknown reason.

## Interpretation and owner workflow

* `assess` returns the same plan for repeated input, including owner decisions.
  The objective focus, missing customer information and limited geographic
  coverage raise priority. Without a confirmed focus, the rules use the other
  two signals. They do not infer intent from free text.
* A single accepted observation meets the basic presence check for its topic.
  Conflicts keep a gap open. Competition also requires complete geographic
  coverage. A price comparison needs known observations at two distinct
  establishments in the same upstream comparison group. MS-05 must normalize
  product, presentation, quantity, unit, currency, taxes, promotion and time
  window before assigning a group. Zero counts as known. These checks establish
  neither statistical sufficiency nor a market estimate.
* Missing demand for activity `cafeteria` proposes a survey. Residents,
  workers and coffee shop consumers are hypotheses for owner review.
  Recommendations carry a reason, consequence, priority, suggested source,
  collection action and references to related observations when available.
* Each change requires the current key and expected plan revision. The owner
  can edit a proposed action, dismiss it or accept it. Accepted actions must
  start before completion. Completion requires a matching accepted,
  nonconflicting evidence revision in this cut or a nonblank owner outcome.
  Completing an action does not remove the underlying gap. A fresh assessment
  determines whether new evidence closes it.
* The first authorized call observing a newer key marks the old assessment
  stale, even before regeneration. Open recommendations become superseded.
  Completed and dismissed decisions remain visible in history. `read` can
  retrieve a prior key with the current trusted study.

## Optional survey suggestion

For a cafeteria, `SurveySuggestion.from(plan)` returns a Spanish questionnaire
template only while the current customer action is accepted or in progress.
The two optional questions cover purchase frequency and preferences. The
recruitment plan states the limitations of a convenience sample and leaves
the response target unset. This pure function has no external calls. Owners
still need to review, save, approve and publish a questionnaire in MS-07.

## Persistence boundary

The in-memory service remains a reference implementation. `AnalysisJournal`
serializes writes by study and keeps successive plan revisions in `analysis_db`.
Historical reads require the same study version. Each transaction invokes the
trusted adapter's authorization and rights check on the returned cut before
commit. A failed check rolls back mutations, including supersession.

## Private transport

Only the MS-01 workload identity can invoke the private `GapAnalysis` RPCs
`Assess`, `GetPlan` and `Decide`. MS-08 resolves the Draft owner and revision
through MS-02. Before commit it validates visible source IDs with MS-04 and
checks the pinned MS-02 scope again. Source visibility alone does not verify
individual evidence revisions. MS-01 must assemble trusted inputs from the
upstream services and must never forward a client-supplied cut.

The service reads `DB_URL`, `DB_USER`, `DB_PASSWORD`, `SERVICE_CERTIFICATE`,
`SERVICE_PRIVATE_KEY` and `SERVICE_TRUST_CERTIFICATE`. The private port
defaults to 9091 (`ANALYSIS_GRPC_PORT`). Set `STUDIES_GRPC_HOST`,
`STUDIES_GRPC_PORT`, `EVIDENCE_GRPC_HOST` and `EVIDENCE_GRPC_PORT` to
override the peer addresses. HTTP on port 8080 serves health probes.
The public gateway and its projection are separate integration work.

## Report snapshot

The MS-09 identity alone may call `AnalysisSnapshots.GetSnapshot` for the
current plan. It cannot invoke the MS-01 gap commands. MS-08 checks the
delegated study owner and revalidates source visibility before returning
the snapshot. The journal assigns a different snapshot identifier and a
strictly increasing UTC cutoff to each accepted revision.

Only gap interpretations and audience hypotheses are projected. The snapshot
contains no survey responses or invented sample sizes. MS-01 must check the
current evidence version before requesting a report. A visible source alone
cannot guarantee that an observation remains current.
