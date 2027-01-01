# MS-03 Geography and Competition

SCRUM-28 delivers local discovery, candidate review and manual establishment entry
through the MS-01 REST facade. MS-03 uses its own Spring Boot build, runtime image,
Flyway migrations and PostGIS database `geography_db`. MS-02 owns study access and
scope. [Study and publication contracts](../../contracts/authorization/v1/study-scope-and-publication.md)

The owner-selected Quito scope uses the saved center and radius. Discovery
queries existing manual and published establishments in this study. The
synthetic source is only used for synthetic scopes. See the
[location contract](../../contracts/authorization/v1/study-scope-and-publication.md#owner-selected-study-areas-scrum-52).

## Run locally

In a fresh checkout, use Java 25, Docker Compose and Python 3.10+. Generate the
untracked local environment and synthetic certificates, then configure the
approved local identity provider as described by [MS-01](../accounts-access/README.md).

```sh
python scripts/setup_local.py
python scripts/study_tls.py
docker compose -f compose.yaml -f compose.geography.yaml up -d --build --wait accounts-access
```

An existing `.env` needs its own `GEOGRAPHY_DB_PASSWORD`. Local TLS folders created
before SCRUM-28 need a fresh synthetic certificate set. Point both services at
certificates from the same local CA. The additional client/server certificates
use `spiffe://uio/ms-03` and `spiffe://uio/ms-04`. Compose prepares a separate
read-only TLS volume for each application. Set `STUDY_TLS_DIR` to use another
synthetic certificate directory. MS-01 and MS-04 dial
`geography-competition:9091` on its internal Compose hostname.
[Local mTLS mount contract](../../docs/local-development.md#local-mtls-mounts)

## REST flow

All paths are relative to `/api/v1/studies/{studyId}/geography` and use the
bearer session of the owner. Start with `GET /scope`. It returns the center,
allowed activity, authorized radius and the exact study revision. For writes,
send `Idempotency-Key` and the headers `X-Study-Version`,
`X-Study-Control-Epoch`, `X-Study-Scope` and `X-Study-Scope-Version`. Take the
values from `revision.studyVersion`, `revision.controlEpoch`,
`revision.scopeReference` and `revision.scopeVersion`.

| Request | Body and result |
| --- | --- |
| `POST /discoveries` | `center` with named `latitude` and `longitude`, integer `radiusM` and `activityCode`. Returns a persisted discovery with HTTP 201. |
| `GET /discoveries/{id}` | Reads the persisted outcome, source, retrieval time, query limits and matches. |
| `GET /establishments/{id}` | Reads the current candidate or manually entered establishment, including its revision and review. |
| `POST /establishments` | `name`, `activityCode`, optional `position` with both coordinates, and `sourceReference`. Returns a pending manual record with HTTP 201. |
| `POST /establishments/{id}/reviews` | `expectedVersion`, `decision` and `reason`. Use `ACCEPTED`, `REJECTED` or `CORRECTED` with `correctedName` and/or `correctedPosition`. Returns the committed revision with HTTP 200. |

An exact authorized retry returns HTTP 200 with `Idempotency-Replayed: true`.
Conflicting requests and stale revisions return 409. Absent studies, foreign
studies and resources outside the requested study return 404. Daily UTC budgets
allow 20 distinct discoveries per study and 40 per owner, counting each
persisted outcome once. Exceeding the budget returns 429. Discovery is
synchronous and returns the persisted result after commit. Manual entry and
review have separate idempotency scopes.

The synthetic connector permits only `cafeteria` as the competitor activity.
The mapping includes university and transit station context. MS-03 uses
spheroidal WGS84 distance. The request limit is 100–3000 m, and the search
circle must fit inside the authorized scope. The Quito v1 scope is limited to
500 m around its catalog center. Each response retains up to 50 matches.
The fixture does not issue network requests. Its features have stable,
study-scoped IDs and reviews append revisions with the owner, date and reason.

`GEOGRAPHY_SOURCE_SCENARIO` selects `COMPLETE`, `PARTIAL` or `FAILED` at process
startup. `COMPLETE` yields `SUCCEEDED` or `EMPTY`. The other scenarios preserve
their limitation in the result. Manual entry remains available in all scenarios.

The Overture connector and pilot coverage acceptance depend on approval of the
zone, activity, source permissions, retention policy and provider budget.
Fixture results have synthetic attribution and unverified coverage.
[SCRUM-27 report](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/15400962)

## Verification

```sh
python scripts/check_geography_contracts.py
python scripts/test_geography.py
docker build --tag uio/geography-competition:local services/geography-competition
```

The acceptance runner uses disposable PostgreSQL and PostGIS containers, a
synthetic identity provider and the real service JARs. It covers both owners,
bounds, filtering, nested-resource isolation, review, replay, quota, provider
scenarios and MS-04’s typed publication contract over mTLS. Run with `--offline`
when Gradle dependencies are already cached. The runner prints the location of
ignored local diagnostic logs and removes its disposable containers.
