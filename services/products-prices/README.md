# MS-05 · Products and prices

This Spring Boot service owns `prices_db`. PostgreSQL and Flyway store immutable observations and
publication receipts. The Java 25 build is independent of the other services. The protobuf snapshots
in `src/main/proto` mirror the canonical files under `contracts/protobuf/uio`.

## Access and publication

MS-04 sends verified price evidence through `PricePublication.ApplyPrices`. The gRPC server requires a
trusted mTLS certificate with SAN `spiffe://uio/ms-04`. MS-04 checks storage, display and redistribution
rights at dispatch. MS-05 records the evidence, original source and rights policy versions, method,
attribution, observation date, establishment, promotional flag and tax status. Before each read,
MS-05 requests current source rights over mTLS from MS-04. Only allowed prices enter pagination,
totals, comparisons and exclusions. A rights service outage fails the read. MS-05 never reads
another service's database.

* MS-02 authorizes the verified owner against the current synthetic Draft. A write requires an exact
  study, control and scope revision. Authorization is repeated before committing, including on replay.
* MS-03 validates a batch of establishment IDs under the same study revision. Only its latest
  `ACCEPTED` or `CORRECTED` records matching the activity and geographic scope qualify. MS-03 permits
  approved records without coordinates. Reads recheck the current establishment status.
* A per-study lock serializes writers. The receipt, digest and every revision commit together.
  The same command and payload return the original receipt, including its timestamp. A changed
  payload or different study with that command ID conflicts. Correlation IDs can vary on retry.
  An unchanged row in a corrected CSV batch keeps its revision. A correction must advance the
  evidence version and preserve the original source, source version and observation date.
* A study holds at most 1,000 current price observations. Corrections retain the price ID and
  append a revision. The public list shows the latest revision only.

MS-04 accepts the original ten price CSV columns or the same header followed by
`,category,characteristics`. The two optional fields are also accepted in manual JSON. Legacy
payloads retain their original fingerprints. Amount is a nonnegative decimal or an explicit
unknown reason. Quantity is strictly positive. Both accept up to twelve integer and six fractional
digits. Currency is an ISO 4217 code.

## Read model

Only `spiffe://uio/ms-01` may call `Prices.ListPrices` or `Prices.ComparePrices`. The REST facade forwards
the owner's JSON projection under `/api/v1/studies/{studyId}/prices`. Both operations have zero-based
pages, stable price-ID ordering and a size between 1 and 50. The list includes product and price IDs,
current revision, source and evidence references, original terms, freshness and establishment status.

The comparison path `/compare?productId={id}&currency=USD&unit=kg` uses the product ID from the list.
Product identity includes study, trimmed case-insensitive name, category and characteristics.
Absent metadata stays unclassified. Presentation, quantity and unit belong to the quoted package.
The comparison accepts g/kg, ml/l and individual units. It rejects mixed dimensions and defaults
to kg, l or unit. USD is the default currency. There is no foreign exchange conversion.

For example, a USD 1 bag of 500 g contributes USD 2 per kg. For each eligible price the calculation
divides the quoted amount by its quantity expressed in the target unit. Division rounds half-even at
24 decimal places. Statistics cover all current matching revisions before pagination. The result
includes `asOf` (UTC date), unit, currency, sample count, min, max, arithmetic mean and median.
An even sample uses the mean of its two middle values. Fewer than two eligible observations return
`INSUFFICIENT_DATA`. An empty sample has null statistics. A known zero stays in the sample.

Each item identifies its exact price revision and normalized amount or first exclusion reason.
The reasons in priority order are inactive establishment, stale (30 days or older), unknown
amount, currency mismatch, promotion and excluded or unknown taxes. The response counts each
reason and never silently changes the sample to fill a page.

## Build and tests

```sh
./gradlew build
# Supply PRICES_TEST_DB_URL ending in /prices_db, PRICES_TEST_DB_USER and
# PRICES_TEST_DB_PASSWORD for an isolated disposable PostgreSQL database.
# To include the mTLS workload test, generate temporary identities with
# scripts/study_tls.py from the repository and set PRICES_TEST_TLS_DIR to that directory.
./gradlew postgresTest
```

The runtime requires `DB_URL`, `DB_USER`, `DB_PASSWORD`, `SERVICE_CERTIFICATE`, `SERVICE_PRIVATE_KEY`
and `SERVICE_TRUST_CERTIFICATE`. The default endpoints are `studies:9091` and
`geography-competition:9091`, overridden by `STUDIES_GRPC_HOST`, `STUDIES_GRPC_PORT`,
`GEOGRAPHY_GRPC_HOST` and `GEOGRAPHY_GRPC_PORT`. Set `EVIDENCE_GRPC_HOST` and `EVIDENCE_GRPC_PORT`
to override `sources-evidence:9091`. The server uses `PRICES_GRPC_PORT` (default 9091).
HTTP port 8080 exposes Actuator health probes. The local Compose stack adds `compose.prices.yaml`
to the study, geography and evidence services.

## Local price verification

Enable the MS-01 price endpoints with `UIO_PRICES_HOST` and optional `UIO_PRICES_PORT` (9091 by default).
The client uses the existing MS-01 study TLS identity and sets a five-second deadline per request.
Set `PRICES_GRPC_HOST` on MS-04 to publish to MS-05. The Compose overlay sets both hosts.

From the repository root with Docker, Java 25, Python and OpenSSL available, run
`python scripts/test_commercial.py prices --load-output .local/ci`.
The test starts MS-01 through MS-05 with disposable databases and a synthetic identity provider.
Two owners exercise publication, replay, source revocation, pagination, comparison and isolation.
The load phase schedules 120 requests over 30 seconds across list, comparison and cross-study reads.
Each operation must meet the two-second p95 limit. The JSON and JUnit reports are in `.local/ci/prices/`.
