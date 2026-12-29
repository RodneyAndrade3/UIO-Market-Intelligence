# Seven-service QA release

## Scope and prerequisites

Use the QA Academy lab ending in 3748 and us-east-1. Verify the complete account against STS, the protected QA account ID, the KMS keys and the state bucket owner. Never reuse state, credentials, certificates, images or inventory from the retired lab. The initial inventory contained no EC2 instances, DB instances, ECR repositories, load balancers or S3 buckets. A new backend and base environment require a separate operator review and approval. Actions does not provision this infrastructure.

1. Review the bootstrap, retained resources, base runtime and expansion plans separately. Use the Academy profile, isolated PostgreSQL databases, instance-specific secrets, private TLS, an approved AMI and the private domain `uio-qa.internal`. Check actual lab restrictions as well as regional quotas. Respect deletion protection, snapshot retention and seed prerequisites.
2. For the approved runtime use `enable_qa_four_service_gateway=true`. For both runtime and expansion use `enable_commercial_services=true`, `enable_surveys=true` and `enable_ten_services=false`. Enable these flags only with the required base inputs. Inspect `qa_seven_gateway` and `qa_seven` privately. Reject a plan with more than two base and five expansion hosts or any analysis, report, audit or suppression resource. Confirm the public HTTPS hostname and matching ACM certificate separately before public testing.
3. Confirm that GitHub has registered both manual workflows and permits dispatch on the current QA head. Stop if unavailable. Restrict the protected environment to `qa` with independent review. Set repository variable `UIO_QA_SEVEN_ENABLED=true` only for an approved release. Keep `UIO_QA_BASELINE_AUTODEPLOY` and `UIO_QA_TEN_ENABLED` off. The four-service prerequisite remains manual.
4. Establish MS-01 and MS-02 through the approved base procedure, including the commercial and survey settings. Require the successful Service CI push and its original artifacts for the same SHA. Record the accepted configuration at `qa/ec2/releases/accepted-runtime.json` and archive it under `qa/ec2/releases/<sha>.json`. Prepare and approve the MS-03 and MS-04 inventory from `qa_expansion`. Complete the [four-service release](../../../docs/qa-four-service-release.md) and authenticated acceptance for the same SHA. A skipped job cannot satisfy the approval.
5. Review the three owners from `qa_seven`, add pinned runtime bundle versions, and save the encrypted inventory at `qa/ec2/seven/approved-runtime.json`. Check the private host IDs, SSM document versions and hashes, digests and independent database targets. Review the three [synthetic fixtures](../../../docs/qa-seven-acceptance.md). Never include private manifests or fixture values in Actions logs.

## Manual operations

Use the protected QA environment for temporary Academy credentials, `UIO_QA_ACCOUNT_ID`, `UIO_QA_RELEASE_BUCKET`, `UIO_QA_RELEASE_MANIFEST_KEY` and `UIO_QA_SEVEN_RELEASE_SHA`. Use the current full QA SHA and explicitly authorize synthetic checks.

- **stage** verifies the four installed images and stages only products, suppliers and surveys. Review the digests and receipt. Set the protected `UIO_QA_SEVEN_APPROVED_STAGE` to the reviewed run ID. For subsequent operations supply the same stage ID and confirm database provisioning.
- **bootstrap** is the initial installation only. It checks health and leaves the release unaccepted. Seed the synthetic study and required records in a separately approved operation.
- **verify** checks the existing seven-service inventory, authentication, owner isolation and 105 measured reads without reinstalling services. **release** installs MS-05 through MS-07 and verifies a pre-seeded scenario. Both require the protected fixtures and a second health check before writing `qa/ec2/seven/accepted-runtime.json`.
- Stop after a partial failure. Inspect the aggregate results and private SSM records. Never auto-restore database state. Re-stage after a changed SHA, inventory, build or expired receipt.

## Capacity and estimate

Illustrative on-demand estimate for us-east-1, 730 hours per month, reviewed 2026-12-29. These are list prices with no credit applied. Confirm them against the reviewed plan before provisioning.

| Item | Assumption | USD per hour |
| --- | --- | ---: |
| [EC2 Linux](https://aws.amazon.com/ec2/pricing/on-demand/) | 7 t3.medium at 0.0416 | 0.2912 |
| [RDS PostgreSQL](https://aws.amazon.com/rds/postgresql/pricing/) | 7 Multi-AZ db.t3.micro at 0.036 | 0.2520 |
| [EBS](https://aws.amazon.com/ebs/pricing/) and RDS gp3 | 210 GiB at 0.08 and 140 GiB at 0.23 per month | 0.0671 |
| [Network](https://aws.amazon.com/vpc/pricing/) and [ALB](https://aws.amazon.com/elasticloadbalancing/pricing/) | 1 NAT gateway, 3 public IPv4 addresses and 1 application load balancer | 0.0825 |
| [Secrets](https://aws.amazon.com/secrets-manager/pricing/), [KMS](https://aws.amazon.com/kms/pricing/) and [DNS](https://aws.amazon.com/route53/pricing/) | 14 secrets, 2 keys and 1 private zone prorated | 0.0111 |

The fixed estimate is about USD 0.704 per hour or USD 2.82 for four hours. Excludes traffic, NAT processing, ALB capacity units, CPU credits, registry and object storage, logs, API usage, extra backups, public client hosting, messaging and automation. Short sessions can incur minimum or non-prorated charges. Ending a lab session can leave billable resources. Review retained resources and the remaining credit separately.
