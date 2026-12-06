# Geographic source and implementation scope for SCRUM-27

Recommend **Overture Maps Places** as the primary geographic source for the
academic pilot, subject to approval of the activity, pilot area and source
policy. Use the public, versioned GeoParquet release to load a bounded extract
and query it in MS-03. This supports repeatable results by release, dedicated
source rights and deterministic category and distance filters. Plan an online
refresh through an MS-03 connector and retain the approved extract for
authorized queries. An owner can enter evidence while the connector is
unavailable. Live acceptance requires an authorized real query through MS-03
against the approved scope.
[SCRUM-27](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-27) ·
[SCRUM-28](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-28) ·
[Overture public catalog](https://docs.overturemaps.org/getting-data/cloud-sources/)

## Project decisions and reviewed baseline

- Remote `dev` at `4315edde4d9e648ef18c54b03db18cc7b8f51209` includes the
  versioned QA messaging release. MS-01/MS-02 have QA evidence for the first
  increment. The December 8 promotion is a separate release activity.
  [Base commit](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/commit/4315edde4d9e648ef18c54b03db18cc7b8f51209) ·
  [SCRUM-25](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-25) ·
  [SCRUM-26](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-26)
- The requirements call for one activity and a bounded area of Quito. DEC-01
  and DEC-02 still call for confirmation of scope, coverage and source rights.
  The reviewed Jira tickets, Confluence and remote branch contain no approval
  for a specific activity, center/area or provider. Google Maps appears as an
  option subject to permissions. The repository labels its Quito scope
  `SYNTHETIC_UNVERIFIED`; the example places declare `provider: none`.
  The existing MS-02 v1 scope catalog and StudyCreated schema encode the
  synthetic foundation. Introduce an additive/versioned reference to an
  authoritative pilot scope before accepting real studies and keep existing
  v1 consumers working. The coordinates below are a technical sample.
  [Requirements, DEC-01/02 and RF-039](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5799937) ·
  [Architecture](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5668868) ·
  [Study scope fixture](../contracts/fixtures/geography/study-scope-v1.json) ·
  [Synthetic places](../contracts/fixtures/geography/synthetic-places.json)
- RF-039/RF-042 and sequence D08 give MS-03 the geographic job, connector
  calls, radius, candidates and coverage. The data model's Study workflow
  table lists generic research requests, runs and provider receipts under
  MS-04. Use MS-03 as the authority for geographic records and receipts.
  MS-04 owns source permissions, evidence review and publication receipts
  and references the geographic records by ID. Confirm this interpretation in
  review. Keep databases, builds and deployable artifacts independent.
  [Model, B02a.1/B02a.2/B04](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/6062101) ·
  [Sequence D08](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/6160385) ·
  [Repository service boundaries](module-plan.md)

## Provider comparison

| Source | Coverage and query | Storage, attribution and redistribution | Model use | Quotas and costs |
| --- | --- | --- | --- | --- |
| **Overture Maps Places** | Global composite POIs, monthly releases with variable local completeness and freshness. Select the area using STAC and the GeoParquet bounds, then filter the Places taxonomy and apply an exact WGS84 circle. The current schema uses `basic_category` and `taxonomy`. `confidence` estimates existence. Places can represent named schools, offices and similar POIs. Area-level land use would require its own source review. | Places combines contributions under CDLA-Permissive-2.0, Apache-2.0 and CC0-1.0. Preserve release, GERS feature ID and version, field-level provenance and the Overture citation. Follow each source's license and redistribution notices. The listed licenses set no fixed local retention period. Overture keeps only the last two releases in its public buckets. Review retention, purge and any joins to ODbL data separately. | For data under CDLA-Permissive-2.0, the license permits computational analysis and leaves results, including model outputs, unrestricted. Apply the terms of the contributing source to other inputs. Require app approval for external inference and minimization before MS-08 can use even aggregates. Start with raw POIs and training disabled by project policy. | Public anonymous reads. No per-search subscription, metered API SKU or guaranteed capacity is published for this dataset. Budget refresh reads, bytes, cache, PostGIS and any hosting or egress. [Places guide](https://docs.overturemaps.org/guides/places/) · [Attribution and licenses](https://docs.overturemaps.org/attribution/#places) · [CDLA](https://cdla.dev/permissive-2.0/) · [AWS Open Data registry](https://registry.opendata.aws/overture/) · [Release and retention policy](https://docs.overturemaps.org/release-calendar/) |
| **OpenStreetMap via Overpass** | The Ecuador extract is available. Volunteer coverage and tagging vary by area. Query `node/way/relation` by allowlisted tags and `around` meters. After retrieval, apply the MS-03 radius rule and mark any representative geometry. OSM IDs are keyed by element type plus ID. | ODbL 1.0, credit © OpenStreetMap contributors with a license link. No fixed general retention limit in the license. Public use of a derivative database can trigger share-alike and availability of the derivative or qualifying alterations. Preserve the OSM layer and source lineage. | OSMF defines attribution and derivative-data obligations for ML, including substantial training extracts made public and models that reproduce data. Keep prompts and downstream redistribution gated by source-use policy. | FOSSGIS publishes a guideline of 10,000 queries, 1 GB and 10 minutes of processing per day, with dynamic slots and 429/504 possible. Private.coffee publishes free access, no rate limit and fair use without availability guarantees. Use a versioned regional extract or a dedicated service if reliability becomes a requirement. [Ecuador data](https://download.geofabrik.de/south-america/ecuador.html) · [Overpass QL](https://wiki.openstreetmap.org/wiki/Overpass_API/Overpass_QL) · [Instance guidance](https://wiki.openstreetmap.org/wiki/Overpass_API#Public_Overpass_API_instances) · [FOSSGIS limits](https://dev.overpass-api.de/overpass-doc/en/preface/commons.html) · [Private.coffee terms](https://overpass.private.coffee/) · [ODbL](https://opendatacommons.org/licenses/odbl/1-0/) · [OSMF attribution and ML](https://osmfoundation.org/wiki/Licence/Attribution_Guidelines) |
| **Google Places API (New)** | Nearby Search takes a circle up to 50 km, supported types and a field mask, and returns at most 20 ranked results. Verify Ecuador feature availability and local completeness on the precise method before selecting it. Google lists Ecuador for Places Aggregate, a separate API. | Google branding and third-party attributions apply. Standard terms prohibit general caching/export and mixing Places content with a non-Google map. Place IDs can be held indefinitely. The non-EEA Places terms allow latitude/longitude caching for up to 30 consecutive days and require deletion thereafter. The planned persistent evidence and export would need a separately verified permissions fit. | Standard terms restrict deriving content, including the cited point-in-polygon example, and improving models through training, testing, validation or fine-tuning. External model inference also needs verified permitted use for the workflow. | Requires an enabled project, billing and credentials. The published global Nearby Search Pro cap is 5,000 monthly events at no charge for the SKU, then USD 32 per 1,000 in the first paid tier. Field masks can trigger higher SKUs. Quotas are per method/project, and this project's available quota was unverified. [Nearby Search](https://developers.google.com/maps/documentation/places/web-service/nearby-search) · [Policies](https://developers.google.com/maps/documentation/places/web-service/policies) · [Platform terms](https://cloud.google.com/maps-platform/terms) · [Service terms §15](https://cloud.google.com/maps-platform/terms/maps-service-terms) · [Billing and quotas](https://developers.google.com/maps/documentation/places/web-service/usage-and-billing) · [Pricing](https://developers.google.com/maps/billing-and-pricing/pricing) · [Aggregate coverage](https://developers.google.com/maps/documentation/places-aggregate/coverage) |

## Reproducible public source check

The repeat anonymous Places download completed on **2026-12-06 at 14:46:46
in Quito (19:46:46 UTC)**. The public STAC catalog and S3 endpoint responded over
HTTPS. The AWS Open Data registry documents anonymous access without an AWS
account; there is no project-specific provider quota to allocate for this
public download. The tested configuration used the catalog index, one
explicit download command and a small rectangle in Quito. The client may
issue multiple metadata and range requests. The test did not meter those
underlying requests or egress. GeoJSON was 4,235,086 bytes, with about 6 seconds
elapsed for the CLI command.
[Open Data registry](https://registry.opendata.aws/overture/) ·
[Overture STAC and hosting](https://docs.overturemaps.org/getting-data/cloud-sources/)

| Item | Observed |
| --- | --- |
| Release and scope | `2026-11-18.0`, schema `v2.0.0`, Places; WGS84 center (latitude −0.2009, longitude −78.4916), radius 600 m; reference activity for the probe was cafés. |
| Returned and filtered | 3,326 features in the bounding box; 593 excluded by GeographicLib's WGS84 inverse distance; 2,733 unique feature IDs with points inside. Zero repeated IDs, missing IDs, missing points or invalid point coordinates in this sample. |
| Candidate categories | 50 café candidates (23 `cafe`, 27 `coffee_shop`) and 29 context candidates (19 `college_university`, 6 `corporate_or_business_office`, 4 `shopping_mall`). The counts match the independent review. |
| Raw download SHA-256 | `9f7fae96a132a366f0e2f3d35d6ebe0cdf1f4f5a6e17df87dd8d213ee6e6c52c`. The digest describes these file bytes; compare counts and categories for a semantic replay. |
| Overpass checks | The FOSSGIS `/api/status` responded HTTP 406 and Private.coffee's `/api/status` responded HTTP 500 from this host. Slot/capacity was unconfirmed. No Overpass place query was sent. |
| Google Places check | No authorized API project/credential and remaining quota were verified. No Google Places query was sent. |

The repeated download has the same SHA-256 as the original. The increase from
4 to 29 context candidates comes from recognizing `college_university` and
`corporate_or_business_office` in this release. The probe still uses
`taxonomy.primary` with `basic_category` as the fallback. It accepts two
finite WGS84 coordinates in longitude/latitude order and excludes invalid
points before computing distance. These are geographic candidates with
deduplicated GERS identifiers. Verifying establishments and assessing
coverage for the approved pilot still require a comparison with independently
known local places. The test retained only aggregates in Git and reports.
[Release history](https://docs.overturemaps.org/release-calendar/) ·
[Places taxonomy](https://docs.overturemaps.org/guides/places/taxonomy/)

### Observed source provenance and licenses

Attribution for the sample is Overture Maps Foundation, Places, release
`2026-11-18.0`, accessed 2026-12-06. The table counts each dataset/license
pair once per unique feature within 600 m. The same feature can contribute to
several rows because `sources` includes feature- and field-level sources.

| Dataset label in the sample | Observed license | Features within 600 m | Café or context candidates |
| --- | --- | ---: | ---: |
| Overture | CDLA-Permissive-2.0 | 2,733 | 79 |
| meta | CDLA-Permissive-2.0 | 2,694 | 78 |
| Microsoft | CDLA-Permissive-2.0 | 18 | 0 |
| PinMeTo | CDLA-Permissive-2.0 | 2 | 0 |
| Uberall | CDLA-Permissive-2.0 | 5 | 0 |
| Foursquare | Apache-2.0 | 11 | 1 |
| AllThePlaces | CC0-1.0 | 3 | 0 |

- **CDLA-Permissive-2.0.** Make the license text available with any shared
  data covered by CDLA. Keep the source and field provenance in retained
  evidence. [CDLA, section 2](https://cdla.dev/permissive-2.0/)
- **Apache-2.0.** For redistribution of Foursquare data or derivatives,
  provide the Apache license, keep applicable attribution and copyright
  notices, identify modifications where required, and include the applicable
  attribution from the Foursquare NOTICE. Overture identifies its schema
  transformation in the attribution notice.
  [Overture Places attribution and Foursquare NOTICE](https://docs.overturemaps.org/attribution/#places) ·
  [Apache-2.0, section 4](https://www.apache.org/licenses/LICENSE-2.0)
- **CC0-1.0.** The public-domain dedication applies to the AllThePlaces
  contribution. Any other contributions to a feature retain their applicable
  terms. [Overture Places attribution](https://docs.overturemaps.org/attribution/#places) ·
  [CC0](https://creativecommons.org/publicdomain/zero/1.0/)

Keep the release, source dataset, license and `sources[].property` field
scope when deciding which data may be displayed, retained or redistributed.
A missing license needs verification against the source terms.
[Overture SourceItem schema](https://docs.overturemaps.org/schema/reference/common/source_item/)

Reproduce in PowerShell from the repository root with Python 3.12, outbound
HTTPS and the public pinned release. Use the official client's STAC path.
The warning filter turns fallback to a full dataset scan into an error.
Keep files in a fresh temporary directory and retain only the summary
subject to the approved policy. If the release ages out, record a new
release and observation time explicitly instead of comparing it as the same
snapshot.

```powershell
$ScrumProbe = Join-Path ([System.IO.Path]::GetTempPath()) ('uio-scrum27-' + [guid]::NewGuid())
py -3.12 -m venv $ScrumProbe
if ($LASTEXITCODE -ne 0) { throw 'Could not create the probe environment.' }
$ScrumPython = Join-Path $ScrumProbe 'Scripts/python.exe'
$ScrumOutput = Join-Path $ScrumProbe 'quito-places.geojson'
& $ScrumPython -m pip install overturemaps==2.1.1 pyarrow==26.0.1 geographiclib==2.1
if ($LASTEXITCODE -ne 0) { throw 'Could not install the probe dependencies.' }
& $ScrumPython -B -c 'from pyarrow.fs import S3FileSystem; import overturemaps'
if ($LASTEXITCODE -ne 0) { throw 'PyArrow S3 support is unavailable.' }
& $ScrumPython -B -W 'error:Could not use the STAC index' -m overturemaps download `
  --release 2026-11-18.0 --bbox=-78.4971,-0.2064,-78.4861,-0.1954 `
  --type place -f geojson --connect_timeout 8 --request_timeout 15 -o $ScrumOutput
if ($LASTEXITCODE -ne 0) { throw 'The source query did not complete.' }
& $ScrumPython -B docs/evidence/scrum-27-overture-summary.py $ScrumOutput
if ($LASTEXITCODE -ne 0) { throw 'Could not summarize the sample.' }
```

[Official client](https://docs.overturemaps.org/getting-data/overturemaps-py/) ·
[Summary script](evidence/scrum-27-overture-summary.py).

The synthetic checks exercised 16 malformed positions, including latitude
91°, out-of-range longitude and incomplete or null coordinates. The script
counted them under `invalidCoordinates` and excluded them before the
distance calculation. Missing or unsupported geometry is counted under
`withoutPoint`. A point at 599.9 m was included and a point at 600.1 m was
excluded. The checks also covered taxonomy fallback and source aggregation
without emitting record identifiers.

## Proposed MS-03 contract

| Concern | Minimum behavior |
| --- | --- |
| Authority and scope | Via MS-01 REST and authenticated internal gRPC, require active `STUDY_OWNER`, verified workload identity, authoritative study ownership/lifecycle and exact nested resource access. Pin `studyId`, `studyVersion`, `controlEpoch` and `scopeRef@version`; read the center, radius and activity from that authorized revision. Fail closed on stale versions, foreign scope or unavailable authoritative access. Recheck before exposing or committing a result. |
| Coordinates and matching | Named finite WGS84 latitude/longitude within valid ranges and the approved scope. Integer radius **100–3000 m** inclusive; approved activity code and versioned mappings for competitor and context categories. Use PostGIS `geography(Point,4326)`, construct points in longitude/latitude order, apply spheroidal `ST_DWithin` and return distance in meters. Do not round for eligibility. Exercise the RF-010 boundary with its 5 m validation tolerance. Report missing geometry separately; disclose representative points and any use of area geometry. [PostGIS radius](https://postgis.net/docs/ST_DWithin.html) · [PostGIS distance](https://postgis.net/docs/ST_Distance.html) |
| Requests and budget | Use a stable `requestId` / idempotency key in the actor/study/operation scope and a canonical request hash; replay returns the same job and a changed payload with the same key yields 409. Propose one online extract refresh per approved area and release, with one active refresh per environment to start. Normal searches use the staged extract. Prevent an unbounded catalog scan. Set and expose server-held limits and consumption for actual outbound requests, attempts, bytes, deadline and candidates; count catalog/metadata/range reads and retries, reserve durably before dispatch, and stop at the first exhausted limit. Measure transport costs before choosing numerical HTTP/byte caps. Keep the baseline of at most two active jobs per owner and pages of at most 50 results. Expose zero outbound requests for a local query. On async acceptance, commit job and outbox in `geography_db` before 202, with a job-status link and at-least-once RabbitMQ work. Resist duplicate charging and writes across retries and workers. [Requirements and capacity](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5799937) |
| Place and evidence IDs | Job has its own ID and provider receipt. Canonical establishment/candidate IDs are internal and scoped by study. Keep provider namespace + dataset + feature ID, feature version, release, category, point/geometry quality, distance and provenance, subject to rights. Deduplicate repeated feature keys within the scope and across refreshes; preserve revisions. Similar names and nearby points trigger a review suggestion. Persist a human merge/correction decision with source links. Keep manual records distinct and traceable. |
| Coverage and results | Return status `SUCCEEDED`, `EMPTY`, `PARTIAL` or `FAILED`, provider/dataset/release, retrieval time, center/radius, scope/mapping versions, attribution/license, applied limits and receipt ID. Report counts by competitor and context, geolocated and missing coordinates, duplicates, out-of-radius and truncation, and give separate reasons for unavailable data, denied rights, stale coverage, throttling, budget exhaustion and provider failures. `EMPTY` means a completed eligible search returned zero matches; any unresolved coverage or transport loss must remain visible even with zero matches. Preserve manual entry and study editing on discovery failure. Coverage describes observed data, with no claims about all competitors, population, demand or profitability. |

## Proposed MS-04 contract and acceptance

- Source versions record reference, method, responsible actor, observation
  and acquisition dates, coverage, license and attribution. Record separate
  policy flags for retrieval, storage, display, redistribution/export,
  external inference and model training, with field scope, approval reference,
  expiry and revocation. Administrators manage source permissions. Owners act
  only on their study and its attached evidence. Unknown or revoked rights deny
  the relevant operation. Check rights at read, publish, snapshot, export and
  model dispatch, including derived fields. Start with permitted fields only
  and omit raw provider payloads, personal contacts and attachments from
  model input. Retain minimal audit metadata and support owner-scoped purge.
- Implement manual entry and typed CSV staging up to the documented 5 MB.
  Validate rows, report errors, surface possible duplicates and require
  confirmation before durable import. Persist an authorized async batch and
  targeted work before 202. Record Pending, Verified or Discarded with reason,
  actor, version and date. A correction appends a revision and freshness uses
  the original observation date. Attachments, when included, use private
  access, scoped metadata and integrity checks. A restricted evidence
  reference can remain visible only to the extent its source policy permits.
- Publish via versioned commands to the authoritative destination, using
  `commandId`, study and evidence/source versions, control epoch and a
  receipt. Destination commits its inbox, business result and receipt
  atomically; replay applies once and returns the original receipt. MS-03
  owns establishment/geography records, MS-05 comparable products,
  presentations and dated prices, and MS-06 suppliers, inputs, verified contact
  references and quotes. Keep absent prices null with an explicit reason.
  Preserve pending/failed publication until the destination confirms it.
  Publish committed facts via Kafka where consumers need them. Each typed CSV
  batch targets one owning service; persist result and errors rather than
  silently applying a subset. Use owner-local transactions and versioned
  contracts.
  [RF-013–020 and RF-043](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5799937) ·
  [Data ownership](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/6062101) ·
  [Study authorization contract](../contracts/authorization/v1/README.md)

## Recommended SCRUM-28 order

1. **MS-03 local contract and geography.** Establish versioned scope and job
   contracts with MS-01/MS-02 and the independent PostGIS store. Use synthetic
   connector data to check authorization, bounds, 100 m and 3000 m, category
   mapping, deduplication, idempotency, manual fallback and all four outcomes.
2. **MS-04 in parallel after contract agreement.** Implement source versioning
   and rights, manual entry, CSV staging and validation, review, private
   evidence and the durable publication envelope. Exercise replays, permission
   revocation and cross-study isolation. A test double can prove MS-04's
   contract behavior while MS-05/MS-06 are pending.
3. **MS-03 real connector after scope and rights approval.** Use the approved
   release/scope, verify actual request/byte limits, complete a real results
   trace and validate local coverage against establishments and context known
   to the owner. Show attribution, UI review, empty/partial/failure and manual
   recovery. Keep coverage and permitted references available to MS-04 and
   later MS-08/MS-09 under their contracts.
4. **MS-03/05/06 real publication receipts.** Close geographic review through
   MS-03, then test one true typed price batch in MS-05 and supplier/quote
   batch in MS-06 from MS-04, including duplicate delivery and a rejected
   record. Publishing prices and suppliers in the pilot depends on those
   actual services. MS-08/MS-09 inherit permission and uncertainty metadata.
   External LLM, surveys and demand validation are later acceptance work.
   [SCRUM-28](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-28) ·
   [RF-039, RF-042, RF-043, RF-047](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5799937)

## Owner decisions and acceptance boundaries

- **Before accepting real geography**, approve a single activity and its
  taxonomy, a circle within a bounded Quito area and the coverage check
  against independently known local places, with a pass criterion suited to
  competitors and each context category. Approve the provider, permitted
  fields, attribution, retention and export/inference permissions, the
  connectivity and measured provider budget for the target environment, and
  who can approve owner-provided commercial evidence. Candidate counts can
  support audience hypotheses subject to validation.
- **Local development** can start with synthetic identities and fixtures,
  PostGIS and source policy/transport doubles once the increment is authorized.
  Actual acceptance requires the approved pilot connector, authentic study
  authorization, provenance and review, and typed publication receipts from
  the owners. The public sample tests source access and local filtering. QA and end-to-end
  acceptance require the implemented services.
- **Learner Lab and Bedrock.** SCRUM-20 already documents read-only IAM and
  service inventory in `us-east-1`, denied Bedrock and managed broker
  discovery, and unverified quota headroom. SCRUM-25 records later
  functioning QA in a second Academy account. Reuse that evidence. Current
  roles, credit, region, service quota and egress must be checked in the
  actual target session before deployment of MS-03/MS-04. Bedrock model,
  invocation permissions, quotas and cost remain a gate for MS-08.
  The public data probe uses anonymous access independently of the lab.
  [SCRUM-20](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-20) ·
  [SCRUM-25](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-25) ·
  [Deployment and operations](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5701640)
- **Identity.** SCRUM-21 recorded real UCE Microsoft OIDC access through the
  current Supabase project, separately from the pending instructor decision
  on RI-013 and SAML/Active Directory acceptance. Supabase project SAML is
  unavailable on Free. Published Pro/Team usage includes 50 SSO MAU, then
  USD 0.015 per additional MAU, beyond the base paid plan. The institution
  and instructor own the IdP/acceptance decision. MS-03/MS-04 use the
  existing owner-authorization contract for local work.
  [SCRUM-21](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-21) ·
  [Supabase SAML project guide](https://supabase.com/docs/guides/auth/enterprise-sso/auth-sso-saml) ·
  [SSO usage and pricing](https://supabase.com/docs/guides/platform/manage-your-usage/monthly-active-users-sso)
