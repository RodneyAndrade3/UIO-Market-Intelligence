# Four-service release to AWS QA

Service CI builds all four Java owners on a QA push. Its local integration job
starts the same JARs used for the immutable Docker images. It runs synthetic
authenticated calls over gRPC/mTLS, verifies PostgreSQL/PostGIS persistence and
publishes both bounded local load reports in `qa-owner-integration-results`.
An expansion-only promotion keeps these checks and the tested images while
skipping the automatic deployment and its live acceptance job for MS-01 and
MS-02. A promotion that also changes an input outside the reviewed expansion
and CI paths continues through the ordinary deployment.

## Prepare QA with separate approval

1. Review and provision the isolated `infra/terraform/qa/expansion-ec2` root in
   the approved QA account. Prepare the pinned owner TLS and database bundles
   with the existing workload CA and use the reviewed first-seed documents.
   Save the `qa_expansion` output with each approved `bundle_version` added to
   its owner entry as `qa/ec2/expansion/approved-runtime.json` in the protected
   QA recovery bucket. Encrypt it with the approved QA data key. This manifest
   contains references and versions only. When retaining the existing MS-01/MS-02
   images, include `baseline_source_commit` with the full QA commit of their
   last accepted release. The release verifies that commit belongs to the
   current QA history.
2. Separately review the existing EC2 runtime configuration with
   `enable_qa_four_service_gateway=true`. The reviewed change targets the
   existing MS-01 SSM document and association. Keep the deployed digests,
   private domain, other feature flags and bundle versions from the accepted
   baseline. The gateway uses `geography-competition.<private-domain>:9091`
   and `sources-evidence.<private-domain>:9091` with its existing mTLS key and CA.
   Apply the reviewed gateway change separately, verify MS-01 readiness and
   reconcile the existing accepted baseline manifest. The usual QA push job
   preserves the accepted settings in subsequent digest updates.
3. Verify Service CI passed on the exact current `qa` commit. Its MS-03 and
   MS-04 image artifacts remain available for three days. The expansion checks
   the accepted two-owner manifest against its separately pinned
   `qa/ec2/releases/<baseline_source_commit>.json` archive. The gateway
   opt-in is the only allowed difference. The expansion verifies the deployed
   MS-01 and MS-02 digests and readiness before publishing either new image.
   Keep the historical archive intact when reconciling the accepted manifest.
4. Confirm the protected `qa` environment has valid Academy credentials, the
   existing `UIO_QA_ACCEPTANCE_FIXTURE`, and an approved
   `UIO_QA_FOUR_SERVICE_FIXTURE` for a distinct synthetic owner. The second
   fixture contains `allow_synthetic_writes`, `study_id` matching the approved
   first fixture, and `outsider` with its `email`, `password`, `subject` and
   `account_id`. Keep these values in protected environment secrets.

## Run after approval

The `QA four-service release` workflow uses GitHub Actions manual dispatch.
GitHub requires a manually dispatchable workflow file on its default branch
before dispatching it for `qa`. The current default branch lacks this file.
Registering it there requires a separately authorized promotion.
[GitHub manual workflow requirements](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow)

Once dispatch is available and the exact QA release is authorized, set
`UIO_QA_EXPANSION_RELEASE_SHA` in the protected `qa` environment, select
`qa` in **Run workflow**, and supply that full SHA as the input. The run
checks the approved SHA, live QA head and successful Service CI before
loading AWS credentials. It publishes the two verified immutable digests and
targets the existing private instances using the version and hash of each
reviewed SSM command document. The accepted two-owner release supplies the
live MS-01 and MS-02 digests. The release report records its commit alongside
the exact expansion commit. Remove the approval secret after the run.

The expansion accepted manifest records runtime readiness after all four
owners match their expected digests and report healthy. The same run then
checks the authenticated path and bounded load using only approved synthetic
data. See `qa-four-service-results` on the run for the sanitized release JSON
and E2E/load JSON and JUnit. A failed owner leaves the previous readiness
manifest in effect. Any manual service recovery should review the two running
digests and retain each owner's database.
