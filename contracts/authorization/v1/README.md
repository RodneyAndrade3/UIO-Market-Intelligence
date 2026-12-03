# Study authorization contract v1

This contract defines authorization semantics for subsequent services. SCRUM-22
implements creation through REST and authenticated gRPC; the six later operations
below remain contracts without endpoints.
The executable MS-01 policy is `StudyAccessPolicy`; its tests cover every operation.

## Trusted inputs

MS-01 verifies the provider JWT before resolving `(issuer, subject UUID)` through
`accounts.external_identity`. The internal `accountId UUID` is the stable actor and
future study owner; roles and active/verified status come from `accounts_db` on
every authenticated request. Email, request body owner fields, headers and
`user_metadata` never establish identity or permissions. Unknown, disabled,
unverified and roleless accounts receive HTTP 401 from the current account route.

The CreateStudy v1 actor envelope contains verified `accountId`, provider
`issuer` and `subject`, and correlation data. A service must authenticate the
calling workload and trust this envelope only from the authorized MS-01 path.
An arbitrary client-supplied envelope grants nothing. CreateStudy requires an
MS-01 mTLS certificate and its authorized URI SAN before trusting the envelope;
MS-02 also requires active, verified STUDY_OWNER context. Creation uses the same
JWT/local/provider approval checks as current-account access. Owner fields are
rejected in REST input. [Transport and retry contract](../../../services/studies/README.md).

## Owner and nested-resource rules

For each operation below, require an active, verified account with `STUDY_OWNER`
and `actor.accountId == persistedStudy.ownerAccountId`. `ADMIN` and `OPERATOR`
do not bypass ownership, including when combined with `STUDY_OWNER`.

| Operation | Authoritative checks required in its owning service |
| --- | --- |
| `GEOGRAPHIC_QUERY` | Persisted study owner and requested study scope |
| `EVIDENCE_ENTRY` | Study owner; any evidence/source relation belongs to that study |
| `EVIDENCE_IMPORT` | Study owner; import batch and any nested evidence belong to that study |
| `GAP_ASSESSMENT` | Study owner; assessment/snapshot belongs to that study |
| `SURVEY_DRAFT` | Study owner; questionnaire belongs to that study |
| `REPORT` | Study owner; report/revision belongs to that study |

Load a resource's persisted parent study and its owner from authoritative storage.
Check the exact resource-to-study relation, even if the caller owns both studies.
Never construct ownership or parentage from untrusted request values. Knowing a
study/resource UUID grants no access. Absent/foreign private resources and wrong
parent relations have the same `PrivateResourceNotFound` outcome, mapped to HTTP
404 at a future facade. The policy cannot authenticate a caller or load resources;
its inputs must already satisfy these trust boundaries. Lifecycle restrictions,
source permissions, immutable versions and job quotas remain additional checks
for subsequent increments.

Tests exercise all six operations with owner success, foreign owners (including
administrators), mismatched nested parents, admin/operator-only roles, disabled
accounts and unverified identities. These are contract tests, not evidence that
future service endpoints exist.
