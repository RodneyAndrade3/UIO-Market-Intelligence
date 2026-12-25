# MS-04 Sources and Evidence

SCRUM-28 adds an independent Java 25 and Spring Boot service. Its Flyway migration owns
the `evidence` schema in `evidence_db`. It stores immutable source and evidence versions,
CSV preparations and durable publication commands and receipts. Study identity and
lifecycle come from MS-02. Establishments commit through MS-03. PostgreSQL access is
local to MS-04.

## Run locally

The optional Compose overlay uses the repository's MS-01 gRPC client certificate.
Combine it with the MS-03 overlay and the updated synthetic certificate generator from
`feat/SCRUM-28-geography-competition`. Use a fresh ignored certificate directory and
configure MS-01 as documented in its README. Add an independent random
`EVIDENCE_DB_PASSWORD` to the local Compose environment before first initialization.

```sh
python scripts/setup_local.py
python scripts/study_tls.py
docker compose -f compose.yaml -f compose.geography.yaml -f compose.evidence.yaml up --build -d --wait
```

The gRPC workloads use the same synthetic CA. Set `STUDY_TLS_DIR` to the
certificate directory if you generated it outside `.local/study-tls`. A one-shot
initializer copies only the MS-04 key, certificate and CA certificate into the
`evidence-study-tls` volume. The key is mode `0440` with group `10001`. MS-04
mounts this volume read-only and runs as its image's unprivileged user with access
through supplemental group `10001`.

Only MS-01 exposes evidence REST. MS-04 authenticates the MS-01 workload using
mTLS and its `spiffe://uio/ms-01` URI SAN. MS-04 checks the live StudyAuthorization
contract for each operation using the verified account in that envelope. Missing or
foreign resources, including a resource under the caller's other study, return 404.
The clients send an MS-02 revision via the four headers below on mutations. The
MS-03 companion exposes the revision under `GET /api/v1/studies/{studyId}/geography/scope`.

- `X-Study-Version`
- `X-Study-Control-Epoch`
- `X-Study-Scope`
- `X-Study-Scope-Version`

Use a verified owner token in `Authorization: Bearer …`. Routes below are relative to
`/api/v1/studies/{studyId}/evidence`. All resource IDs are UUIDs. Use a fresh ID for
each new operation and reuse it for a retry of that operation.

| Method and path | Request |
| --- | --- |
| `PUT /sources/{sourceId}` | JSON `details` and `rights` as shown below |
| `PUT /sources/{sourceId}/rights` | JSON `expectedVersion` and replacement `rights` |
| `PUT /items/{evidenceId}` | JSON `sourceId` and `value` containing exactly one of `establishment`, `price`, `supplier` |
| `GET /items/{evidenceId}` | Current revision, provenance, current rights, freshness, review history |
| `POST /items/{evidenceId}/review` | JSON `expectedVersion`, `decision` (`VERIFY`, `CORRECT`, `DISCARD`), `reason` and `correction` for `CORRECT` |
| `PUT /imports/{batchId}?sourceId=…&type=PRICE` | Raw `text/csv` with the header for `PRICE`, `ESTABLISHMENT` or `SUPPLIER` |
| `GET /imports/{batchId}` | Preparation and eventual confirmation, including errors by physical line number |
| `POST /imports/{batchId}/confirm` | JSON `{"confirmed":true}`, creates all pending evidence in one transaction |
| `PUT /publications/{commandId}` | JSON `targetId` and `importBatch`. Target a verified manual item or a batch with every item verified |
| `POST /publications/{commandId}/dispatch` | Attempt delivery or replay by the same command ID |
| `GET /publications/{commandId}` | Read the durable phase and the owner receipt or definitive rejection |

The source describes an owner-provided record. Use `CSV` for import.

```json
{
  "details": {
    "reference": "synthetic://owner-observations/1",
    "method": "MANUAL",
    "coverage": "One observation in the synthetic Quito pilot area",
    "license": "Synthetic owner declaration",
    "attribution": "Synthetic study owner",
    "observedOn": "2026-10-01",
    "acquiredOn": "2026-10-01"
  },
  "rights": {
    "storage": true,
    "display": true,
    "redistribution": true,
    "modelUse": false,
    "approvalReference": "synthetic-local-declaration",
    "validUntil": null,
    "revoked": false
  }
}
```

The local increment records the owner's declaration for supplied data. Source rights have
separate storage, display, redistribution and model-use grants. Revocation and expiry apply
to existing records and pending commands. Provenance retains the original source version
whose details support the evidence. Administrative approval of third-party licenses,
downstream withdrawal after acknowledgment, and model dispatch are subsequent integrations.

## Preparation and publication

Send UTF-8 CSV with a header, up to 5,000,000 bytes. The per-batch limits are 50
establishments (MS-03 contract), 1,000 prices and 100 suppliers. The preparation
retains typed rows and diagnostics. Confirmation rejects all rows together if any
are invalid or if a concurrent import created a duplicate. The source observation date
applies to every row in its batch. Use separate sources for distinct observation dates.
Price observations distinguish the amount, promotion, tax status and unknown reason.
The price CSV accepts the ten columns below or those same columns followed by
`category,characteristics`. Both extra fields are optional in JSON.
Supplier quotes also distinguish price and quote terms, including validity, delivery and conditions.
Identical observations and quotes are duplicates. Empty amounts require an explicit reason
and remain null. An amount of zero is preserved.

```csv
name,activity,address,latitude,longitude
product,presentation,quantity,unit,currency,amount,unknownReason,establishmentId,promotion,taxStatus
name,input,location,coverage,contactReference,unit,minimumQuantity,currency,amount,unknownReason,validThrough,delivery,conditions
```

Before queuing establishments, MS-04 checks name and attribution length, the study
activity and any WGS84 coordinates against the authorized study circle. MS-03 verifies
the scope again when applying the command.

The idempotency identity is the publication UUID. MS-04 commits the request before
returning 202 and dispatch uses that recorded version of each item. A timeout,
missing or malformed receipt, or any other uncertain owner outcome keeps the command
pending. Retry dispatch with the original UUID. A study revision change blocks
dispatch of the queued revision.

MS-03 returns definitive validation errors for invalid establishment fields, an
out-of-scope location or activity, and invalid evidence revisions. These errors follow
the owner receipt lookup and roll back the entire batch. MS-04 records the error code
and time in a terminal `REJECTED` state. After correcting and verifying the affected
evidence, queue the revised target with a new command UUID. Replay of a confirmed
command returns its original receipt. Republishing a previously delivered target
remains outside this increment.

The MS-02 StudyAuthorization and MS-03 EstablishmentPublication protobuf snapshots
come from [414a5d3](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/commit/414a5d393577d3d7a406e217bbb54dc6a103fdbc).
The establishment transport uses the owning contract's name, activity, optional
coordinates, evidence/source versions, observation date and attribution. The supplied
address remains in local evidence.

### Supplier publication

Set `SUPPLIERS_GRPC_HOST` and optionally `SUPPLIERS_GRPC_PORT` (default 9091)
to send verified suppliers to MS-06 over mutual TLS. Without a configured
destination, commands remain pending. MS-04 checks storage, display and
redistribution rights when queuing and dispatching. A mismatched receipt leaves
the command pending for retry with the same ID.

Manual JSON accepts an optional `confirmationReference` in the form
`quote:<uuid>` with a known amount and a valid-through date. A known zero
is preserved. An unknown amount requires a reason. Legacy JSON and CSV
records without a confirmation reference keep their original fingerprints.
Use lowercase UUIDs in references. If provided, `contactReference` must be
`contact:<uuid>`. Dispatch rejects free-text contacts before contacting MS-06.
Correct and verify those records before queuing a new command.

### Price publication and source visibility

Set `PRICES_GRPC_HOST` and optionally `PRICES_GRPC_PORT` (default 9091) to route
verified prices to MS-05 over mutual TLS. Without a configured host the command
stays pending. The receipt must match the study, command and every evidence
revision before MS-04 confirms publication. An unknown price carries a reason.

Only the MS-05 and MS-06 workloads can call `SourceRights.VisibleSources` here. Each read
requires the expected study revision and up to 1,000 distinct source IDs.
Current storage, display and redistribution rights must all permit use.
Revoked, expired and unknown sources are omitted. This check grants no model
permission. Recheck on every read.

## Verification

From the repository root with Java 25 and Docker:

```sh
bash services/sources-evidence/gradlew -p services/sources-evidence build
bash services/accounts-access/gradlew -p services/accounts-access check
docker build -t uio/sources-evidence:local services/sources-evidence
```

Generate temporary identities with `python scripts/study_tls.py --output .local/evidence-tls`
and set `EVIDENCE_TEST_TLS_DIR` to that directory's absolute path.
For the real PostgreSQL tests, start a disposable PostgreSQL database named
`evidence_db`, then pass its JDBC URL and credentials via `EVIDENCE_TEST_DB_URL`,
`EVIDENCE_TEST_DB_USER` and `EVIDENCE_TEST_DB_PASSWORD`. Run
`bash services/sources-evidence/gradlew -p services/sources-evidence postgresTest`.
The CI workflow provides a disposable server and publishes JUnit reports.

| Integration | Coverage |
| --- | --- |
| MS-04 and PostgreSQL | Real migrations, concurrent confirmation, promotion and quote variants, duplicate rollback, audit revisions and durable publication outcomes |
| StudyAuthorization | Contract double, including owner and exact resource-to-study checks and local rights revocation |
| MS-03 establishments | Protobuf contract and definitive versus uncertain result classification tested over gRPC. The combined check also runs both services with the real study authority and disposable databases |
| MS-05 prices | mTLS source visibility and revocation, typed publication and receipt validation with a simulated price owner |
| MS-06 suppliers | mTLS source visibility, revocation and command isolation, publication retries and receipt checks with a simulated supplier service |
