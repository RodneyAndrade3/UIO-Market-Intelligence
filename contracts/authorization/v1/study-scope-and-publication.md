# Local study authorization and establishment publication

SCRUM-28 adds `StudyAuthorization.ResolveStudyScope` without changing the
existing `Studies` service or its creation contracts. Compile the flat proto
copies with their dependencies on the proto include path.

| TLS client URI SAN | Allowed operation at MS-02 |
| --- | --- |
| `spiffe://uio/ms-03` | `GEOGRAPHIC_READ`, `GEOGRAPHIC_WRITE` |
| `spiffe://uio/ms-04` | `EVIDENCE_READ`, `EVIDENCE_WRITE` |
| `spiffe://uio/ms-05` | `PRICE_READ`, `PRICE_WRITE` |
| `spiffe://uio/ms-06` | `SUPPLIER_READ`, `SUPPLIER_WRITE` |
| `spiffe://uio/ms-07` | `SURVEY_READ`, `SURVEY_WRITE` |
| `spiffe://uio/ms-08` | `ANALYSIS_READ`, `ANALYSIS_WRITE` |
| `spiffe://uio/ms-09` | `REPORT_READ`, `REPORT_WRITE` |

MS-02 checks the client certificate against the requested operation. Every
write requires the current study revision. Only MS-05, MS-06 and MS-08 can query
`SourceRights.VisibleSources` on MS-04 over mutual TLS. This permission does
not grant these workloads access to the MS-01 evidence command interface.

A verified active STUDY_OWNER actor comes from MS-01. The receiving service
revalidates actor eligibility, authoritative study owner, Draft state, revision
and scope. Absent/foreign studies return NOT_FOUND, stale study version or epoch
and scope mismatch return FAILED_PRECONDITION. An unavailable owner service
fails the request. A write must supply all four expected revision fields.
A read can omit the revision to resolve the current one. Local v1 scopes begin
at study version 1 and control epoch 1. MS-02 resolves the stored reference and
version from the same catalog used to create the study. The supported scope
`synthetic:quito-pilot@1` authorizes activity `cafeteria` within 500 m of
WGS84 latitude -0.2202, longitude -78.5123. The discovery circle must fit inside
that scope. A production lifecycle with coordinated cross-owner fencing
requires a separate increment.

## Owner-selected study areas (SCRUM-52)

To create an owner-selected study, send `geographicReference` = `owner:quito`,
`geographicVersion` = 1 and a `location` object with numeric WGS84 `latitude`,
`longitude` and integer `radiusM` from 100 to 3000 inclusive. The center must
be within the Quito search envelope (latitude −0.5 to 0.1, longitude −78.7 to
−78.3). This rectangle approximates the search area. It does not establish
municipal jurisdiction. The study circle is fixed at creation. The pilot
reference rejects location overrides.

MS-01 forwards the typed location. MS-02 migration V6 stores the point and radius
atomically with the Draft. The location contributes to the idempotency hash.
The original pilot hash is unchanged. The owner can read the point via
`GET /api/v1/studies/{id}/geography/scope`. The StudyCreated event and receipts
carry the status OWNER_SELECTED, synthetic=false and coverage metadata without
the exact point. Upgrade consumers to understand the additional status before
allowing new owner-selected studies.

MS-03 authorizes discovery, manual records and publications using the saved
circle. Owner-area discovery applies PostGIS distance checks to the latest
non-rejected manual and published records for that study. It does not query
an external directory, insert duplicates or fall back to synthetic points.
An empty result describes study records only.

`EstablishmentPublication.ApplyEstablishments` accepts only the authenticated
MS-04 workload with URI SAN `spiffe://uio/ms-04`. MS-04 validates permission and
human approval of each exact evidence/source revision before dispatch and
revalidates before retry. MS-03 obtains current geographic write authorization
from MS-02 and validates the batch before committing. Each item contains UUIDs
for evidence and source, positive versions, name, activity, RFC 3339 observation
timestamp and permitted attribution. Coordinates are optional as a pair and,
when present, must fit inside the authorized study circle. Maximum batch size
is 50. MS-03 stores revisions by study, evidence ID and evidence version, with
an establishment ID stable across revisions. No cross-owner SQL is used.

MS-03 commits the command ID and exact result with the batch in one transaction.
An authorized replay returns the identical receipt. Reuse of a command ID with
different semantic content returns ALREADY_EXISTS. A receipt carries the
command, study, commit time and resulting establishment IDs by evidence revision.
An invalid or conflicting item rejects the whole batch. MS-04 treats gRPC OK
as the committed acknowledgement and keeps publication pending when no receipt
was obtained.
