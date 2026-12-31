# Partial QA on two EC2 hosts

See the [accepted service-release runbook](../../../../docs/qa-partial-release.md) for first-seed safeguards, live private acceptance, temporary Academy credentials and automatic container updates from the `qa` branch.

This runtime runs one private t3.medium EC2 host for MS-01 accounts-access and one for MS-02 studies, with one container per host. It uses no EKS, platform workers, bastion, ECS, Kafka, RabbitMQ or n8n. The older `qa/runtime` EKS candidate remains separate; never deploy it alongside this runtime.

| Component | Partial EC2 plan |
| --- | --- |
| Application compute | Exactly two t3.medium hosts in different AZs; 4 EC2 vCPUs total. Encrypted root disks are 20 GiB for the owned image or 30 GiB for the pinned official Amazon image. No SSH key, public IP, autoscaling group or third administration host. |
| Administration and releases | Direct SSM access with distinct owner instance roles by default, or the explicitly selected shared Academy LabRole. Versioned owner SSM documents/associations apply releases in place. Systemd restarts a container after process/liveness failure; host failure needs supervised replacement. |
| Private data | Two separate encrypted PostgreSQL 17.7 db.t3.micro Multi-AZ instances at 20 GiB each, seven-day backups and unique final snapshots. Non-admin application owners remain separate. RDS is additional to the two EC2 hosts. |
| Entry | Approved QA domain → public HTTPS ALB → private MS-01 HTTPS 8080. MS-02 serves mTLS gRPC 9091 internally; HTTP health is published only on host loopback. The domain and its CNAME remain externally managed. Only GET /api/v1/account and POST /api/v1/studies on the approved host are forwarded; other paths/methods return 404. MS-01 retains its JWT/provider-session/account-role checks; this EC2 path uses no API Gateway or external authorizer. |
| Networking | Two AZs with public ALB/NAT subnets, isolated DB subnets, private application subnets, one NAT gateway and its one EIP. A private Route 53 zone supplies the service names. No public DNS is changed. |
| Retained assets | Two immutable ECR repositories, two KMS-encrypted owner log groups and protected versioned encrypted recovery storage. No EKS or automation logs. |

One replica per service and one NAT are explicit QA availability reductions. A host failure, replacement or release can interrupt its service. These hosts do not satisfy the earlier two-replica/HPA/zonal failover acceptance. Multi-AZ RDS and durable outbox recovery controls remain. Budget EC2, RDS, ALB, NAT, IPv4, logs, keys and retained storage together; the older full-stage price is not this candidate's cost.

## Plan and state selection

Use `environment=qa`, `qa_stage=partial` and topology `ec2`. The helper defaults partial QA to EC2 and selects separate keys `qa/ec2/retained/terraform.tfstate` and `qa/ec2/runtime/terraform.tfstate`:

```sh
python infra/terraform/qa/review_plan.py retained /private/qa-ec2-retained.tfvars --stage partial --topology ec2
python infra/terraform/qa/review_plan.py runtime /private/qa-ec2-runtime.tfvars --stage partial --topology ec2
```

These commands generate plans only. They do not create the S3/KMS bootstrap, roles, secret values, images, public domain or resources. Existing account/default profile/us-east-1, bucket owner/QA tags/versioning/public-access checks and state encryption/locking remain mandatory. Supply `UIO_QA_ACCOUNT_ID`, `UIO_QA_STATE_BUCKET` and `UIO_QA_STATE_KEY_ARN` privately. Keep target inputs and saved plans ignored and outside PR artifacts.

Both roots bind the runtime family. The helper refuses any incompatible EKS/full/partial state in either layer, unlabelled or differently bound state, imports, address moves, deletions or replacements in creation plans. It rejects EC2 runtime plans with anything other than one private instance per application owner, or with EKS/ECS/ASG resources. Retained state is independently protected. Do not initialize alternate states against existing assets, migrate old runtimes, adopt practice resources or bypass these checks. Old partial EKS keys remain `qa/partial/{layer}/terraform.tfstate` and require explicit `--topology eks`; full keys and the EKS root remain unchanged. Old states without topology metadata require separate review.

## Private inputs and launch contract

The retained root needs the approved account/owner/data KMS ARN plus `qa_stage=partial` and `qa_topology=ec2`. The EC2 root needs:

- Approved account/owner, data KMS ARN, a non-overlapping private 10.x.0.0/16 and private `.internal` domain. Names are `accounts-access.<private_domain>` and `studies.<private_domain>`; certificates must cover them.
- `host_ami`: reviewed regional AL2023 x86_64 EBS/HVM image with Docker, AWS CLI v2, Python 3, OpenSSL, iptables and SSM Agent already installed/patched. `host_ami_origin=owned` requires an account-owned image and a null `host_ami_parameter_version`. Alternatively, `host_ami_origin=amazon-ecs` requires an Amazon-owned image matching the exact positive `host_ami_parameter_version` of `/aws/service/ecs/optimized-ami/amazon-linux-2023/recommended`; its root disk is 30 GiB and user data disables the ECS agent. This choice creates no ECS cluster. Inventory verified an official regional candidate, but installed-tool and SSM readiness still need actual launch validation. Launch installs no mutable packages. Baking/publishing a custom image needs separate authorization.
- `instance_profiles`: exactly accounts-access and studies. Default `iam_mode=owned` requires distinct profiles/roles. Explicit `iam_mode=academy` permits only `LabInstanceProfile` resolving to the exact target-account `LabRole` for both hosts; it creates/changes no lab-managed IAM object. This shares broader AWS host permissions and does not satisfy distinct owner IAM isolation. Container/secret/database/network controls remain. Check PassRole, SSM, ECR, secrets, KMS and log access separately.
- `app_digests`: two distinct published SHA-256 registry manifest digests. Terraform reads ECR image metadata to check existence. CI tarball image IDs are not registry manifest digests; publishing remains separately authorized.
- `application_secrets`: the two owners, each `{ arn, version_id }`, with a scoped `uio/qa/<owner>-...` ARN and exact immutable version. Terraform/SSM documents hold references only, never private documents, certificates, keys or passwords.
- `qa_auth`: approved QA `issuer`, `jwks_uri`, `audience`, `user_uri`. MS-01's pinned document must match exactly and contain its publishable key. Approved redirects/provider identities and browser origin remain release prerequisites.
- Accounts-access/studies `recovery` entries. Use `snapshot_arn=null` only for an approved first seed; choose fresh final-snapshot names. No automation database is accepted.
- Public entry can be prepared in two steps. Leave both `qa_public_hostname` and `listener_certificate_arn` null for the initial ALB DNS handoff: the plan includes the ALB but no public ingress, listener or API rules. Give `qa_entry.dns_target` to the external domain owner. Once assigned, supply the approved hostname and a regional ACM certificate covering it together, and review the HTTPS-opening plan. No plaintext entry is added. Creation of the initial ALB/hosts still needs separate authorization.

The private bundle has exactly `application`, `tlsCert`, `tlsKey`, `caCert`, `rdsCa`. `application` is a JSON string, a strict YAML subset. The host rejects alternate flat/import/profile settings and crossed owner endpoints. It requires this structure; replace private values locally, never in Terraform:

```json
{
  "spring": {
    "application": {"name": "studies"},
    "datasource": {
      "url": "jdbc:postgresql://${UIO_DB_HOST}/studies_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt",
      "username": "<non-admin studies owner>",
      "password": "<private owner credential>"
    }
  },
  "server": {"port": 8080},
  "uio": {
    "environment": "qa", "qa-stage": "partial", "delivery": {"enabled": false},
    "grpc": {
      "port": 9091, "certificate": "/run/uio-tls/tls.crt",
      "private-key": "/run/uio-tls/tls.key", "trust-certificate": "/run/uio-tls/ca.crt"
    }
  },
  "MESSAGING_PROFILE": "qa-partial"
}
```

MS-01 uses `spring.application.name=accounts-access` and `/accounts_db`, adds `server.ssl` with `enabled=true`, `certificate=/run/uio-tls/tls.crt`, `certificate-private-key=/run/uio-tls/tls.key`; replaces `uio.grpc` with `uio.studies` using the same certificate paths plus `host=studies.<private_domain>` and `port=9091`; and adds `uio.auth` with issuer, jwks-uri, audience, user-uri and publishable-key. Keep the same QA identity, partial stage, disabled delivery and qa-partial profile. Its leaf certificate needs server/client EKUs, its DNS SAN and `URI:spiffe://uio/ms-01`. MS-02 needs its DNS SAN/server EKU and verifies MS-01's workload SAN. Both require matching keys, trusted chains and at least one hour remaining validity before launch.

The sole `${UIO_DB_HOST}` placeholder binds the owner endpoint supplied by Terraform at runtime; an exact matching endpoint is also accepted. This permits preparing bundles before RDS allocates DNS. The host verifies database ownership/name, verify-full, trust path and non-admin credentials. Prepare first-seed application roles/grants or restore approved data through protected owner administration after RDS is available; master credentials never enter application bundles. Startup failure keeps intake closed instead of inventing credentials or bypassing TLS.

## Initial infrastructure phase

The real Academy plan explicitly sets `enable_application_release=false` and null image/bundle inputs. It creates the same two private hosts, owner databases, service discovery and closed ALB, with no SSM release documents/associations, ECR-image reads or public listener/ingress. No microservice is installed by this phase. QA identity endpoints remain approved references; this plan does not claim live authentication acceptance. Instance creation still requires user approval.

After the databases exist, initialize distinct non-admin owner grants, complete retained ECR/log/recovery assets and publish real image manifests. Prepare and validate pinned private bundles, then enable application releases in a separate reviewed plan on the same hosts. Default release mode remains enabled and still requires both complete image digests and owner secret versions. Public hostname/certificate cannot be supplied while release is disabled. Disabling an already accepted release is not an automatic stop procedure: the guarded helper rejects the resulting release-resource deletions.

## Service releases and protection

Owner documents are delivered via SSM. Updating a digest or pinned bundle updates the SSM document/association and performs a supervised stop/start on the same EC2. AMI, bootstrap or placement changes may still need replacement and a separate preservation/release review. SSM success proves installation, not HTTP/gRPC acceptance. Instance user data contains no release/bundle/endpoint values.

Secrets live under volatile `/run`, mounted read-only as root:10001/0440 into a UID/GID 10001 container with read-only root filesystem, dropped capabilities, no-new-privileges and bounded CPU/memory/tmp. Registry credentials are ephemeral; containers receive no AWS credentials. IMDSv2, hop-limit 1, disabled IPv6 metadata and a DOCKER-USER metadata block isolate host roles. Bootstrap/SDK output is captured without printing private values. Owner application logs remain in their protected retained groups; publish sanitized counts/statuses only. SSM document mutation/execution, host root and sessions are privileged release operations and must be scoped to these owners.

## Acceptance and later messaging

After a separately authorized deployment, verify host/image/bundle identities, SSM status, private DNS, HTTPS and gRPC mTLS/SPIFFE, owner DB grants/TLS and negative cross-owner/public access. Confirm the public ALB host/path/method allowlist and rejection of public health/callback/MS-02 access, then test authentication → MS-01 → MS-02 → persisted study. Test GET /api/v1/account and POST /api/v1/studies with bounded synthetic data: 201 initially, 200 plus Idempotency-Replayed on repeat, 409 for conflicting content. Invalid credentials/owners must fail. Restart/replay must preserve the study/receipt and one original QA outbox row with PENDING, attempts=0, no published_at/lease_token/lease_until. No notification success is claimed. Initial acceptance uses the authenticated API. This runtime deploys no web client; a browser client on another origin needs a separately reviewed CORS/same-origin binding, and this increment has no study creation web UI.

`future_messaging_attachment` exports the VPC/private route table/subnets, private zone, owner SGs and bundle references for a separately reviewed extension. Kafka, RabbitMQ and n8n receive additional capacity/storage/identities and scoped rules. No broker ports, stores, workflow/task activation or credentials exist in this plan. The older full EKS root and draft PR #17 are not drop-in EC2 extensions. Preserve current host/database/retained addresses, review the state/stage decision and update owner releases in place; never duplicate or rebuild accepted data. Full mode remains rejected until that extension is implemented and reviewed.

Before messaging, close intake and reconcile every pending event. Activate secure clients after broker TLS/ACL/quorum/recovery checks; preserve QA event IDs, payloads and deduplication. Resume the existing outbox relay, reconcile delivered/retained/failed originals and separately accept real n8n execution/signed callbacks. Before retirement use `recovery.py ... --stage partial` with the two-owner fence/manifest, encrypted off-site backup, reconciled ledger and verified isolated restore. A service restart is not that drill. No automatic stage switch, migration or cleanup is provided.

## Stable URL, session restart and Kubernetes

Supply `qa_entry.dns_target` for DNS 1 QA, with an external CNAME for the approved QA subdomain (or a DNS-provider-supported alias at an apex). Do not copy a resolved ALB IP into the numeric IP column or an A record: ALB addresses can change. No NLB or fixed entry Elastic IP is required by this choice. The NAT EIP is outbound-only and must never be used as the domain target.

Keep this ALB and the external domain/certificate ownership between normal sessions. Its AWS DNS name remains while the same ALB exists. A later Kubernetes migration can preserve the ALB/listener/domain and its IP-type facade target group while handing target registration to reviewed Kubernetes controller bindings. That migration requires its own placement/state/data/cutover review; applying the older EKS root beside EC2 is not a migration.

Stopping/starting these EC2 hosts preserves their private IPs while their network interfaces survive. Their systemd service starts again and reloads the pinned owner release; public access resumes after actual readiness. Replacing a host can change its private IP, so Terraform updates private DNS and target registration. Users continue through the ALB/domain. Instance user data contains no release values; bundle/image changes use the SSM association without replacing hosts.

AWS Academy End Lab, timer expiry, Reset and account deletion are different operations. Confirm the course Learner Lab Readme/owner policy; do not infer resource deletion from the timer alone. A normal persistent session stop that retains the ALB does not change its DNS name. A Reset, resource deletion, new account or runtime teardown can change that name and requires updating the external CNAME after an authorized rebuild/restore. The public service is unavailable while its hosts are stopped. No plan can guarantee address or DNS persistence after the lab removes the resource.

ALB, NAT, RDS, public IPv4, keys and storage may remain billable outside the four-hour interactive session. Stopping EC2 is not whole-environment retirement. Keeping the same ALB DNS requires keeping its VPC/subnets/security groups/listener resources as well. Do not destroy the runtime between sessions merely to stop EC2; do not release practice addresses. For an approved whole-runtime retirement, first close intake, reconcile durable pending work and verify an encrypted independent restore. The current destroy/recreate path does not promise the same ALB DNS name. Maintain off-lab recovery/key custody and keep public DNS ownership separate from account resets.

## Validation and external gates

CI validates `bootstrap`, `retained`, the unchanged EKS `runtime` and `runtime-ec2` with locked AWS 6.40.0/Terraform 1.14.8 and mock plans. Python tests check bootstrap resource boundaries, state/topology fences, exact private two-host inventory, owner configuration, real synthetic certificate DNS/key/SPIFFE checks and liveness supervision. Mock plans cover the closed public DNS handoff and pinned official-image mode. `python scripts/test_studies.py --qa-partial` remains the application/PostgreSQL TLS/mTLS/durable-outbox integration check. These checks do not establish AMI/SSM installation, live permissions, routing, capacity or QA acceptance.

Before a real runtime plan, review the [reconciled Academy bootstrap](../bootstrap/README.md), reconcile protected state and complete private inputs. Before creation, confirm effective permissions including SSM documents/associations, private Route 53 and PassRole; AMI provenance; published ECR digests; pinned bundle versions; owner DB initialization/recovery; QA identity; backup custody; monitoring. Public DNS/certificate can follow the closed ALB DNS handoff, but must precede public API acceptance. Confirm 4 free EC2 vCPUs plus replacement headroom, one additional EIP, RDS/ALB quotas, budget and operating window. Inventory found no project repositories or populated owner bundles; quota reads were denied and three practice EIPs were already allocated. Do not release those addresses. The separately approved bootstrap partially executed; runtime apply/destroy, image publication, IAM exceptions, public DNS changes and qa/main promotion require their own authorization.

### Optional QA web listener

With the seven-service gateway and approved HTTPS hostname configured, set
`enable_web_nginx=true` to forward GET and HEAD for the reviewed SPA paths,
`/index.html`, `/assets/*` and `/ocr/*` to MS-01 on private HTTP port 8088.
The ALB checks `/_qa_web_health` directly. Verify `web_target_group_arn`
is healthy after installing the approved release. The existing API rules
and default 404 remain in effect. Disable the flag to remove web forwarding
and close the port. See [private artifacts](../web-nginx/README.md).
