# AWS QA expansion for Geography and Sources

This root adds MS-03 Geography and Competition and MS-04 Sources and Evidence to the accepted MS-01/MS-02 QA runtime. It uses a separate state object at `qa/ec2/expansion/terraform.tfstate` in the approved private QA state bucket. The existing runtime, AMIs, accepted application bundles, VPC and API exposure stay in their existing Terraform roots.

The two new owner hosts use private IPv4, IMDSv2, encrypted gp3, SSM and the existing NAT. The owner databases use private RDS PostgreSQL 17.7, independent encryption, security groups, backups and final snapshots. Internal gRPC permits only MS-01 to MS-03/MS-04, MS-03/MS-04 to MS-02 and MS-04 to MS-03 on TCP 9091, with mTLS required by the applications. Each owner connects only to its database on 5432. HTTP readiness remains on host loopback. The authenticated four-service acceptance uses the existing private MS-01 path through SSM. Geography runs only the synthetic `COMPLETE` scenario.

## Validate without a QA session

From the repository root, using Terraform 1.14.8 and Python 3.12 or newer

```sh
root=infra/terraform/qa/expansion-ec2
python3 -m unittest discover -s "$root/tests" -v
terraform -chdir="$root" fmt -check -recursive
terraform -chdir="$root" init -backend=false -input=false -lockfile=readonly
terraform -chdir="$root" validate
terraform -chdir="$root" test
```

The GitHub Actions validation uses simulated AWS and `command = plan` for every Terraform test. The validation report contains fixture values only.

## Review the first cloud plan

For the seven-service lab use a new private state in the approved account. Set `enable_qa_four_service_gateway = true` on the base runtime, then set `enable_commercial_services = true`, `enable_surveys = true` and `enable_ten_services = false` on both roots. Expect two base and five expansion hosts with one Multi-AZ database per service. Require `qa_seven` and reject any plan with a reports volume, audit provisioning or MS-08 through MS-10. Do not attach the old lab's network, state or credentials.

After explicit approval to plan, verify the active STS session, the exactly reviewed QA account ending in `3748`, the existing versioned/private state bucket, the QA KMS keys and the current Learner Lab balance and quotas. The default expansion adds two `t3.medium` EC2 instances, two Multi-AZ `db.t3.micro` RDS instances and retained storage. Confirm `db.t3.micro` and PostgreSQL 17.7 are orderable together in both QA availability zones. Validate the original app-subnet associations still route outbound HTTPS through the accepted NAT and that the RDS subnets have no public route. Carry over the network, private DNS and security group IDs from the accepted QA runtime and supply the two private RDS subnet IDs separately. The input guard rejects subnets assigned to the wrong VPC/AZ, groups with the wrong owner tags and a zone that does not match the attached VPC.

Read the Amazon ECS-optimized AL2023 public SSM recommendation by name. Supply its reviewed AMI ID and the returned parameter version. The plan checks both pins against the current response and stops if Amazon has advanced the recommendation. Review a new AMI for the expansion only when the existing owner AMI is no longer the current recommendation. AWS Systems Manager Agent 3.3.2746.0 or newer is required for parameter environment interpolation. Use an approved account-scoped profile per owner or explicitly select `iam_mode = "academy"` with `LabInstanceProfile` for both owners. Confirm the unmodified Academy role permits SSM, ECR pulls, logs, RDS describe and Secrets Manager/KMS reads for the intended owners. The shared LabRole is a lab exception to owner-level IAM isolation. [SSM parameter handling](https://docs.aws.amazon.com/systems-manager/latest/userguide/documents-schemas-features.html)

Keep `enable_qa_expansion = true` only in the explicitly approved, private variables file. Its default false rejects the plan, including for an already-provisioned expansion. Use the existing private state KMS key and lock file with the distinct expansion state key. Review a saved, locally protected plan for only the new private resources and added gRPC rules. Under the existing MS-01/MS-02 security groups, the only owned changes here are the explicit new rules for those groups. A first cloud plan needs IAM and account checks in addition to the simulated tests.

## Release only after approval

1. Provision the approved expansion plan. No SSM associations or application activation are part of that operation. Confirm the new instance IDs, security groups, SSM Agent version, documents and routes with read-only AWS calls.
2. Publish app bundle versions separately in each owner's `uio/qa/<owner>-application` Secrets Manager secret. Use the existing reviewed QA workload CA, with a leaf certificate whose SAN contains the exact private DNS and `spiffe://uio/ms-03` or `spiffe://uio/ms-04`, with server and client extended key usage. Use the official regional RDS CA bundle. Keep signing and credentials in protected custody. [Amazon RDS trust bundles](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/UsingWithRDS.SSL.html)
3. Run each version-pinned `ssm_first_seed_document` from the output only on its matching `instance_id` with `BundleVersion`. This prepares the owner's dedicated database, installs PostGIS for MS-03 under the RDS administrator and verifies the TLS-connected app role has no admin privileges. The command verifies an already-prepared database without changing it when the bundle still matches. Geo Flyway baselines at 0 and runs V1 onward as the owner after the extension exists. [PostGIS on Amazon RDS](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Appendix.PostgreSQL.CommonDBATasks.PostGIS.html)
4. Approve the QA Actions inventory in the private release bucket at `qa/ec2/expansion/approved-runtime.json`. Copy the owner instance ID, DNS, ECR name, runtime secret ARN and exact SSM release document name/version/hash from the verified Terraform `qa_expansion` output. Add each reviewed `bundle_version` from Secrets Manager metadata. Reconcile the existing MS-01 gateway configuration and accepted two-owner baseline through a separate approved QA operation before invoking the expansion release. Verify MS-01 still serves the legacy accepted paths and use the private synthetic test account for the expansion endpoints.
5. Invoke the reviewed QA release flow with the synthetic acceptance account after approval. GitHub makes manual dispatch available only after the workflow is on the default branch. The expansion PRs by themselves leave that dispatch prerequisite open. The flow publishes tested builds as immutable ECR images, verifies new owner readiness and runs authenticated E2E and bounded load. Each `ssm_release_document` accepts exact `ImageDigest` and `BundleVersion` references and is bound to the owner EC2 instance. The launcher verifies private material and restarts a previous pinned config if a candidate rollout fails locally. Retain the digest/version, readiness and synthetic test artifacts, keeping raw plans, application bundle payloads, passwords and TLS private keys in private custody. [GitHub manual workflow dispatch](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow)

The bundle uses the existing envelope `application`, `tlsCert`, `tlsKey`, `caCert`, `rdsCa`. Its `application` string decodes to JSON with exactly `spring.application.name` and `spring.datasource`, whose keys are `url`, `username` and `password`. Use database `geography_db` with role `uio_geography_app`, or `evidence_db` with role `uio_evidence_app`. Use `jdbc:postgresql://${UIO_DB_HOST}/<database>?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt` and a protected random URL-safe password with at least 32 characters. SSM and Terraform contain only references. The release configuration stores references on the encrypted host disk. Secret payloads and client credentials are read by the host role and materialized under `/run` with restricted permissions.

## Recovery and lab cost

Record an owner snapshot reference, matching bundle version, source digest and the relevant release manifest before retirement. RDS uses seven-day backups, final snapshots, deletion protection and Terraform replacement protection. A separate reviewed operation must explicitly remove protection for a teardown and preserve the KMS and snapshots first. Restore a snapshot only to a separate reviewed private target and verify PostgreSQL role/extension, mTLS readiness and synthetic data receipts before routing to it. Use a separately reviewed import or migration to transfer management to a restored instance. Restoring a database is independent of restoring matching ECR and Secrets Manager references. A code rollback does not reverse applied Flyway migrations. RDS scheduled restart and storage/backup charges continue across stopping periods. [Stopping an RDS instance](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_StopInstance.html)

## Optional commercial expansion (SCRUM-48)

The default `enable_commercial_services = false` preserves the two existing
expansion owners, SSM launcher bytes, resource addresses and `qa_expansion`
inventory. The [main lab](../../demo/session/README.md) has its own flag,
state, account and release process. No cloud action is implied by these inputs.

For a separately approved six-service plan, keep `enable_qa_expansion = true`
and set `enable_commercial_services = true` in the private expansion inputs.
Add both rows below to `instance_profiles` and `final_snapshot_names`. Use
unique `uio-qa-<owner>-<suffix>` snapshot names. Keep the existing owners'
inputs, private zone, subnet map, KMS key, reviewed AMI and expansion state.
Stop on any removal, replacement, address move, broader ingress or unexpected
change to a four-service resource. Reconcile an obsolete AMI pin separately.
Review the cost, quota, RDS orderability, IP and NAT capacity for two more
private t3.medium hosts and two more encrypted Multi-AZ db.t3.micro instances.
Require distinct scoped owner roles or fresh explicit approval for shared
Academy credentials with synthetic data only.

| Owner | PostgreSQL database | App role | Required URI SAN |
| --- | --- | --- | --- |
| products-prices | prices_db | uio_prices_app | spiffe://uio/ms-05 |
| suppliers-quotes | suppliers_db | uio_suppliers_app | spiffe://uio/ms-06 |

Use the bundle envelope and verified JDBC URL above, with a separate private
password, DNS SAN `<owner>.<private_domain>` and both server and client EKUs.
Run the corresponding owner-bound first seed with its approved version after
provisioning. These two databases start empty, use no PostGIS and migrate
under the application role. Verify negative tests for a crossed certificate,
another owner's database and a wrong bundle version. No app password,
private key, certificate payload or secret version value belongs in Terraform.

The added private TCP 9091 routes permit MS-01 and MS-04 to call each of
MS-05 and MS-06, both new services to call MS-02 and MS-04, and MS-05 to call
MS-03. Require the corresponding peer allowlists in all six reviewed binaries.
The gateway uses `UIO_PRICES_HOST` and `UIO_SUPPLIERS_HOST`. MS-04 uses
`PRICES_GRPC_HOST` and `SUPPLIERS_GRPC_HOST`. Both new launchers use
`STUDIES_GRPC_HOST` and `EVIDENCE_GRPC_HOST`, with `GEOGRAPHY_GRPC_HOST`
only for MS-05. The matching port variables are set to 9091. Health stays
on private host loopback HTTP 8080.

After an approved change, retain the previous accepted inventories and versions.
Review the MS-04 release document change and pin its new version and SHA-256.
Keep MS-03/MS-04 in `qa/ec2/expansion/approved-runtime.json` from
`qa_expansion`. Build a distinct `qa/ec2/commercial/approved-runtime.json`
from `qa_commercial` containing only MS-05/MS-06. Each output includes
`enable_commercial_services = true` in this mode. Add each owner's own
`bundle_version` to its entry after checking Secrets Manager metadata.
The SSM release parameters remain `ImageDigest` and `BundleVersion`.
Reconcile the separately gated MS-01 runtime, then release the reviewed
MS-01 through MS-04 builds with commercial settings before the commercial
release. Verify the same source SHA, successful Service CI, exact images,
document hashes, private DNS, TLS and readiness for all six before acceptance.

For a release rollback, use the previous approved image, bundle and document
versions after checking Flyway compatibility. Keep the infrastructure flag
enabled after provisioning. Clearing it would request removal of protected
stores. Use the snapshot and recovery process above for any data rollback.

## Seven services in QA

Use both enable_commercial_services and enable_surveys on both QA roots.
Review both opt-in flags, the protected stores and
the extra private MS-07 pair of network routes before planning. The seven-service
release uses the separate `qa_seven` inventory for MS-05 through MS-07. The
two-owner `qa_commercial` inventory above cannot authorize a survey release.

## Ten-service QA preparation (SCRUM-74)

Keep `enable_commercial_services`, `enable_surveys` and `enable_ten_services` false unless the corresponding expansion has been approved. The existing four-service topology is the starting point. The ten-service configuration requires all three flags on both roots and the existing four-service gateway on runtime-ec2. Plan each root separately. The runtime gateway is an application release through an SSM association and must be reviewed separately before applying anything. The expansion root creates manual commands without automatic release.

### Capacity and account checks

1. Confirm the **complete** expected ID against the authorized STS session, private state and KMS ARN. A suffix of 3748 is necessary but insufficient. Do not reuse the former QA state. Authenticate the provider package against the committed lock file in CI.
2. Check quotas, remaining lab credit, private subnet addresses, NAT, AMI and PostgreSQL version orderability before approval. Relative to four services, this topology adds six private t3.medium hosts (12 vCPUs), seven encrypted Multi-AZ db.t3.micro instances and a retained 10 GiB report volume. The application total is ten t3.medium hosts (20 vCPUs) and eleven Multi-AZ RDS instances, before independent messaging resources. This is not an estimate of affordability. Do not provision when a quota or budget cannot cover it.
3. Supply instance profiles for the eight expansion hosts and unique final snapshot names for all nine expansion databases, including `suppression`. Keep the reviewed QA domain `uio-qa.internal`. Prefer scoped roles. Shared LabRole requires explicit permission and synthetic records. Check individual SG paths on TCP 9091, SQL ownership on 5432 and host-only readiness on 8080. Never enable public audit gRPC.
4. Reject a plan that would replace or destroy protected hosts, databases, keys, secrets or archives. Do not clear opt-ins after provisioning. Stop the service, verify restorable backups and obtain separate authorization before any storage migration or teardown. Preserve the independent journal when restoring the primary audit database.

### Additional owners

| Service | Database | Application role | URI SAN |
| --- | --- | --- | --- |
| analysis | analysis_db | uio_analysis_app | spiffe://uio/ms-08 |
| reports | reports_db | uio_reports_app | spiffe://uio/ms-09 |
| audit-retention | audit_db | uio_audit_app | spiffe://uio/ms-10 |
| audit-retention journal | suppression_db | uio_suppression_app | Same MS-10 host |

Supply one reviewed bundle per service with the existing mTLS envelope. Use the normal datasource for each owner. The MS-10 application JSON additionally requires `journal` with the same three datasource fields, its own password, and URL `jdbc:postgresql://${UIO_JOURNAL_DB_HOST}/suppression_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt`. Add an independent `auditKey` containing 32 random bytes in canonical padded Base64. Keep all key material in the protected, versioned bundle. Neither Terraform nor the CI logs should contain credentials.

Before the first MS-09 release verify the exact encrypted EBS volume from `qa_reports_volume_id`. Have an authorized operator prepare a filesystem on a verified blank volume only. Mount it persistently as the root of `/var/lib/uio-reports` with owner 10001, group 10001 and mode 0700. Check that the mount survives reboot. The launcher checks the Nitro device serial and refuses a replacement disk, missing mount or broader permissions. Never format an existing volume. Back up PDFs and report revisions consistently.

Use `qa_ten_gateway` for the three gateway flags, `qa_expansion` for MS-03/MS-04 and `qa_ten` for MS-05 to MS-10. Check the pinned documents, secret versions and host identities before producing the private `qa/ec2/ten/approved-runtime.json`. Never infer acceptance from Terraform outputs. Verify first-seed operations with each exact bundle version. MS-10's seed command checks two separate admin secret references and application roles. After approved image staging and the two seeds, an authorized operator must run the versioned `qa_audit_provision` SSM document once with the approved ImageDigest and BundleVersion. Retain its success evidence. Never provision on ordinary service startup. If either journal is incomplete, stop for an independent recovery review. Enable only a separately approved release using the staged digests after all prerequisites pass. Live readiness, application authorization, bounded load and restore checks remain pending.
