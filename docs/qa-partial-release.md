# SCRUM-25: two-service QA releases

QA partial runs MS-01 accounts-access and MS-02 studies on their existing private
EC2 hosts and separate PostgreSQL Multi-AZ stores. Kafka, RabbitMQ and n8n stay
disabled. This increment provides private API acceptance, not a web study UI or
full messaging acceptance. Draft PR #17 remains unchanged and belongs to the
separate messaging workstream.

## Accepted deployment and private access

- MS-01: `accounts-access.uio-qa.internal:8080`, HTTPS with hostname validation.
- MS-02: `studies.uio-qa.internal:9091`, gRPC mTLS; MS-01's client certificate
  must carry `spiffe://uio/ms-01`. Its HTTP health port is host-loopback only.
- Both owned database connections use `sslmode=verify-full`, the regional RDS
  trust bundle and separate non-admin application roles.
- Public handoff target:
  `uio-qa-ec2-alb-474991024.us-east-1.elb.amazonaws.com`.
  There is no public listener or ingress yet. The assigned external QA domain
  and matching ACM certificate remain prerequisites for public HTTPS acceptance.
- Images use immutable ECR manifests; private bundles use pinned Secrets Manager
  version UUIDs. No password, private key or bearer enters Terraform or SSM
  command parameters. Host credentials are not passed to containers.

The Academy runtime explicitly reuses LabInstanceProfile/LabRole. That shared
role is an academic permission exception, not a claim of production owner IAM
isolation. Containers retain IMDSv2/hop-limit and network metadata isolation.

## Initial release and updates

The guarded first-release helpers are ordered as follows:

1. `prepare_retained_ec2.py` prepares only the dedicated release/recovery assets.
2. `prepare_release_material.py` prepares private PKI, owner credentials and strict
   bundles after checking the existing stores. It refuses credential regeneration.
3. `publish_service_release.py --publish-images --upload-owner-bundles` publishes
   the committed owner images and immutable bundle versions. Its first-release
   receipt belongs to one source commit; do not overwrite it for later releases.
4. `initialize_qa_databases.py --first-seed` initializes only approved empty owner
   stores. `--check` records the SSM results. It refuses existing data/roles and
   commits application roles without superuser, CREATEDB or CREATEROLE privileges.
   Never repeat first seed to repair an existing database or rotate credentials.
5. `prepare_service_plan.py` accepts only the four initial owner SSM additions.
   Applying that reviewed plan installs services on the same hosts. Raw plans,
   state, receipts, credentials and operation logs remain in the ignored private
   directory, protected by local ACLs.

The initial installation has already completed. Application updates must change
only the existing two SSM documents and two associations. The deployment guard
rejects every infrastructure update, creation, deletion, replacement, import or
move, including EC2, RDS, networking and ALB changes. It also rejects disabled
application release mode. No automatic Terraform destroy runs after tests.

## GitHub to QA

The Service CI `deploy-qa` job runs only after a push to `qa` and successful
completion of all eight prerequisite job groups (11 individual checks). A normal
promotion PR from `dev` is checked first; merging it starts the `qa` push CI and
then deployment automatically. PRs, forks, `dev` and `main` do not get this job.
There is no extra manual deployment approval for QA.

The job downloads the two image archives produced in that exact CI run, checks
their commit, owner, archive checksum and loaded image ID, then publishes them
to immutable ECR tags. It verifies the registry manifest's config digest against
the tested image, including retries with an existing immutable tag. It applies
only a saved, account-bound, service-update plan. Host probes require both exact
digests, UID 10001, read-only root filesystems, Docker health and database-aware
readiness. Deployment execution is serialized and is not canceled mid-apply by
newer QA pushes.

The encrypted recovery bucket stores a nonsecret accepted-runtime manifest with
the existing infrastructure inputs and pinned secret references. CI accepts a
new pointer with an ETag precondition only after both owner readiness checks pass.
It retains a per-commit audit copy. Failed readiness fails the job and leaves the
accepted pointer unchanged; it does not claim automatic service rollback or
database rollback. Revert through a reviewed PR, or an explicitly authorized
operator release of the previously accepted image/bundle references. Database
migrations must remain compatible with the retained data and rollback version.

The `qa` GitHub environment is restricted to the exact `qa` branch. Its five QA
target references and three temporary Academy session credentials were configured
and their names verified without publishing values. `configure_github_qa.py
<private-folder> --gh <verified-gh-path> --refresh-session` refreshes only those
three session secrets after local profile renewal. Credentials are written to a
private runner file only in the deployment job and removed afterward. Expired
Academy credentials fail deployment; they never trigger account migration or
resource recreation. The workflow becomes active once this reviewed change
reaches `qa`; configuring secrets alone does not prove a CI deployment happened.

## Live acceptance on 2026-12-01

The user-authorized QA identity was registered and confirmed through Supabase.
Its exact issuer/subject/provider identity UUID was verified through the trusted
administrative channel before application approval with STUDY_OWNER. Email or
editable metadata was not used as the account key. QA's access-token expiry was
aligned to the application's existing 900-second maximum; development was not
changed. A default localhost confirmation redirect did not undo email verification.

The real private test used a freshly issued Supabase session, verified HTTPS,
the real mTLS gateway and both owned RDS stores. It observed:

- unauthenticated account request: 401; approved account: 200;
- synthetic study creation: 201; identical idempotency replay: 200;
- conflicting content with the same key: 409;
- one Draft study, one original receipt and one original `StudyCreated` QA outbox
  event: PENDING, attempts=0, no published timestamp or lease;
- after supervised MS-02 restart: identical study/event/correlation IDs and
  payload hash, same receipt/event counts, and successful authenticated replay;
- no inbox, event receipt, notification command or notification outcome rows;
- unchanged EC2 instance IDs; healthy unprivileged read-only containers;
- actual log events in both retained CloudWatch groups.

Detailed receipts, synthetic IDs and command references remain private. Temporary
JWT transport used an exact versioned KMS-encrypted private S3 object, deleted
after the test; no session was inserted into SSM parameters.

The separate image-update acceptance built and deployed the committed source
`f0f7975ad311dd1abfb2729f81a8f98fd3bd53c9`. Its saved plan updated only the two
existing SSM documents and two existing associations; no infrastructure changes
or replacements were permitted. Both exact new images passed Docker health and
database-aware readiness. The accepted manifest was updated after those checks.

| Owner | Same EC2 before/after | Container before | Container after |
| --- | --- | --- | --- |
| MS-01 accounts-access | `i-0432f2862cc74699d` | `03d58448d45d` | `3dc8fd47e0be` |
| MS-02 studies | `i-029daa610be11b160` | `4cc0119ea203` | `9d7e73977310` |

Exact accepted ECR manifest digests (the SHA tag is the source commit above):

- MS-01: `sha256:03b7b89419d7e4e83cf71abea224c36a7c8bfe73313ec6b32bab25aedca569d4`.
- MS-02: `sha256:726c14b8850a8a2c5828c57b2d3a1d1b113ecb6925194a9f3b92f64fc64f47aa`.

Both were compared against the actual pushed local RepoDigests. Registry checks
also support BuildKit OCI indexes: exactly one linux/amd64 runnable image must
match the tested index or configuration digest. Attestations are not treated as
runnable images. The final operations/documentation commit can differ from this
deployed image-source SHA; do not relabel or rebuild accepted artifacts merely
to make those references look identical.

After updating both images, a fresh real Supabase session replayed the same
study successfully and a direct owner-database check confirmed the original
pending event, payload hash and receipt were unchanged. A final refreshed runtime
plan reported zero changes. This is live operator deployment evidence; the first
automatic GitHub deployment remains a separate promotion gate.

Local release validation covers 23 Python tests, including a real disposable
PostgreSQL TLS seed with a non-superuser DBA, repeat/nonempty-store refusal,
actual workload certificate checks, CI artifact/context checks and infrastructure
mutation rejection. Four additional Terraform mock plans cover the new retained
root; workflow actionlint and secret scanning are separate checks.

## Handoff and remaining gates

The [sanitized handoff](qa-partial-handoff.json) contains the exact deployed
image source/digests, verified service/RDS endpoints, preserved host IDs and
existing VPC/subnet/security-group references. It includes no credential or
private bundle value. Use these references instead of creating duplicate hosts,
databases, network assets or owner-secret slots.

The messaging agent needs the source commit, exact two manifest digests and the
private endpoints above. Preserve the current hosts, stores, accepted bundles and
pending original events. Scope additional capacity, storage, TLS, ACLs and signed
callbacks in its separate branch; the EKS draft is not a drop-in EC2 extension.
Do not repeat database seed or regenerate this first-release credential material.

QA partial still needs the reviewed workflow promoted through `dev` to `qa` and
its first real automatic deployment accepted. Public access additionally needs
the external domain/certificate and a separately reviewed HTTPS-opening plan.
Kafka/RabbitMQ/n8n recovery and full messaging acceptance belong to the next
stage. No `qa`/`main` promotion is implied by the private smoke test.

Retain the same hosts, databases and ALB between Academy sessions. Move accounts
only when credits require it and the user authorizes migration; first preserve
independent encrypted data, key and configuration custody. A new account/ALB can
change its AWS DNS, requiring an external CNAME update. Renewing an expired local
or GitHub session credential is not an infrastructure migration.
