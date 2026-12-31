# QA private web artifacts

Use this isolated root only for the Nginx alternative. Initialize its dedicated
state key with the approved QA backend bucket, KMS key, expected bucket owner
and allowed account IDs. Set `expected_account_id` to the full Academy account
ending in 3748 and `owner` to the approved Owner tag.

Before planning, independently verify a newly reserved, empty private bucket
`uio-qa-<account>-web-nginx` in us-east-1 with no existing policy, website,
public grants or other consumers. Create it externally with all public access
blocked, ACLs disabled and these tags: Project=UIO-Market-Intelligence,
Environment=qa, Component=web-nginx, ManagedBy=external and Owner matching
the input. Verify ownership with S3 HeadBucket using expected-bucket-owner.
The plan requires STS and tag:GetResources in the approved account and checks
the regional account inventory and exact tags. Stop if inventory is unavailable.

The lab denies GetBucketObjectLockConfiguration. Keep bucket creation,
deletion and tags external. Terraform manages the entire TLS-only deny policy,
public access block, ownership, versioning and SSE-S3. Review replacement of
any existing controls before approval. Publish only after verifying all controls
and denied anonymous reads. The host receives the release separately.

For local checks use `terraform init -backend=false` with the approved provider
mirror followed by `terraform test`. All test runs are mocked plans.
