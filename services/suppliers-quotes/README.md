# MS-06 Suppliers and Quotes

MS-06 owns supplier and quote revisions in the `suppliers` schema of
`suppliers_db`. Flyway creates the schema. The Java 25 service reads only that
database. REST traffic enters through MS-01.

## Publish an observation

Use the [MS-04 evidence flow](../sources-evidence/README.md) to register a source
with an observation date and permission for storage, display and redistribution.
Submit an evidence item with one `value.supplier`, verify it, queue publication
and dispatch the saved command. For example, the following supplier reports
a confirmed quote under the owner's synthetic declaration.

```json
{
  "name": "Synthetic mill",
  "input": "Coffee beans",
  "location": "Quito",
  "coverage": "Centro",
  "contactReference": "contact:8a494fb2-19f9-454c-8697-bd1c70b99509",
  "unit": "kg",
  "minimumQuantity": 5,
  "currency": "USD",
  "amount": 12.50,
  "validThrough": "2026-12-31",
  "delivery": "Pickup",
  "conditions": "Prepaid",
  "confirmationReference": "quote:fe8d030a-bbbe-4009-957a-e21277a92c14"
}
```

| Evidence | Returned kind |
| --- | --- |
| Amount, validity and explicit `quote:<uuid>` confirmation reference | `CONFIRMED_QUOTE` |
| Known amount without a confirmation reference, including zero | `PUBLISHED_OFFER` |
| Null amount with an explicit `unknownReason` | `QUOTE_NEEDED` |

Amounts are nonnegative decimals. Minimum quantities are positive. Both allow up
to twelve integer and six fractional digits. The currency is an ISO 4217 code.
Validity must include the observation date. A verification or publication receipt
alone cannot confirm a quote. Existing MS-04 supplier documents and CSV rows
omit the optional confirmation reference and retain their previous fingerprints.

Use lower-case canonical UUIDs for both references. The contact field is optional
and accepts only `contact:<uuid>`. Correct and reverify legacy free text before
publication. Keep raw contact details out of all fields. References point to
owner-held records. MS-06 validates the reference format and relies on verified
MS-04 evidence for provenance. It does not contact suppliers or resolve private
details. MS-04 checks the source rights when queuing and dispatching. MS-06
rechecks them with MS-04 over mTLS before each read. Only authorized offers
contribute to business details, quotes, history, pagination and comparisons.
A rights service outage fails the entire read.

## Read suppliers

Send an authenticated study owner request through MS-01. The REST routes are enabled
when `UIO_SUPPLIERS_HOST` is set. The optional `UIO_SUPPLIERS_PORT` defaults to 9091.
MS-04 uses `SUPPLIERS_GRPC_HOST` to publish to MS-06. The supplier Compose overlay
configures both hosts. See the [REST contract](../../contracts/rest/studies-v1.openapi.yaml).

| GET path | Result |
| --- | --- |
| `/api/v1/studies/{studyId}/suppliers?input=Coffee%20beans&limit=20&offset=0` | Total matching businesses, page of suppliers with their matching quotes, and comparisons across all matches |
| `/api/v1/studies/{studyId}/suppliers/{supplierId}` | Business, current quotes and published evidence history, newest revision first per evidence ID |

The input filter is optional and matches the entire normalized input. Name plus
location identifies a business within a study. Normalization trims and collapses
whitespace and ignores case. A corrected name or location may therefore move an
observation to another supplier. The cap is 100 current suppliers per study and
100 observations per command. Pages default to 20 and accept 1 to 50 suppliers.

Each quote carries its evidence and source IDs and versions, policy version at
queue time, attribution and observation date. MS-06 marks it `REVIEW_DUE` on day
90 from observation in UTC. Validity includes the stated final day. Comparisons
group by input, coverage, kind, currency, unit, minimum quantity, delivery and
conditions. Each business contributes its newest observation for matching terms.
A conflicting amount or validity on the same newest day excludes that sample.
Unknown, undated, expired and review-due observations stay visible and do not
contribute to means. Averages round half up to six decimal places.

## Authorization and retries

The [canonical contracts](../../contracts/protobuf/uio/suppliers/v1) are copied
locally for independent builds. The server requires mTLS and verifies the client
URI SAN. Only `spiffe://uio/ms-04` may call `SupplierPublication.ApplySuppliers`.
Only `spiffe://uio/ms-01` may call `Suppliers.ListSuppliers` and
`Suppliers.GetSupplier`. MS-02 resolves the current owner and synthetic Draft
scope for every request. Writes carry the expected revision and recheck it
before commit.

A per-study lock serializes publications. The immutable evidence revisions and
receipt commit in one transaction. A retry with the same study, command and
content returns the original receipt, even when the correlation ID changes.
Changed content under the same command, stale revisions and changed content at
the same revision conflict. Source identity, source version and observation date
stay fixed across corrections. A rejected row rolls back the batch.

## Local checks

Use a fresh synthetic TLS directory, a separate `SUPPLIERS_DB_PASSWORD` and
the prerequisites of the MS-04 Compose overlay. The service uses `DB_URL`,
`DB_USER`, `DB_PASSWORD`, `SERVICE_CERTIFICATE`, `SERVICE_PRIVATE_KEY` and
`SERVICE_TRUST_CERTIFICATE`. The default MS-02 endpoint is `studies:9091`.
Override it with `STUDIES_GRPC_HOST` and `STUDIES_GRPC_PORT`. Set
`EVIDENCE_GRPC_HOST` and `EVIDENCE_GRPC_PORT` to override the default MS-04
endpoint `sources-evidence:9091`. The gRPC server
uses `SUPPLIERS_GRPC_PORT` (default 9091). HTTP on 8080 exposes health probes.

```sh
python scripts/study_tls.py
docker compose -f compose.yaml -f compose.geography.yaml -f compose.evidence.yaml \
  -f compose.suppliers.yaml up --build -d --wait
bash services/suppliers-quotes/gradlew -p services/suppliers-quotes build
```

For the PostgreSQL tests, set `SUPPLIERS_TEST_DB_URL` to the JDBC URL of a
disposable database ending in `/suppliers_db`, plus `SUPPLIERS_TEST_DB_USER`
and `SUPPLIERS_TEST_DB_PASSWORD`. Set `SUPPLIERS_TEST_TLS_DIR` to the absolute
path of the generated certificate directory for the required mTLS identity test.
The database tests use MS-02 and MS-04 contract doubles. The combined script exercises
the services together.

```sh
bash services/suppliers-quotes/gradlew -p services/suppliers-quotes postgresTest
python scripts/test_commercial.py prices suppliers --load-output .local/ci
```

The combined test starts all six Java services locally with disposable PostgreSQL
and PostGIS databases, temporary certificates and a synthetic identity provider.
Two study owners verify replay, isolation, pagination and source revocation.
The load test sends 120 requests over 30 seconds for each destination. Each
operation must meet a two-second p95 limit. Inspect the JSON and JUnit reports
under `.local/ci/prices/` and `.local/ci/suppliers/`. To check only the supplier
flow, omit `prices` from the command.
