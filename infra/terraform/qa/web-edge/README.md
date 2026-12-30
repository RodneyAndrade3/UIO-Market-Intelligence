# QA web hosting (SCRUM-86)

This standalone Terraform root prepares a public CloudFront URL for the QA web client.
Its S3 origin stays private. It neither builds nor uploads a bundle and leaves the
existing application, DNS, certificates, identity provider and ALB rules unchanged.

## Verify before any live operation

1. Verify the complete 12-digit QA Learner Lab account against the approved inventory,
   STS identity and backend owner. Supply that ID as `expected_account_id` and the
   approved `owner` tag. The suffix `3748` alone cannot establish identity. The AWS
   provider restricts the full ID and checks the caller in `us-east-1`. CloudFront is global.
2. Use the existing private, versioned QA state bucket with encryption and locking.
   The dedicated key is `qa/web-edge/terraform.tfstate` in `us-east-1`. Supply the bucket,
   its approved QA KMS key, `expected_bucket_owner` and `allowed_account_ids` separately
   in a protected backend configuration. Backend authentication precedes provider
   checks. Keep the default Terraform workspace and preserve the configured state key.
   Keep credentials, backend files, plans, state and variable files out of version control.
3. Obtain `qa_public_hostname` from the accepted [MS-01 ALB listener](../runtime-ec2/ingress.tf)
   output `qa_entry.hostname`. Require `qa_entry.https_enabled`, a healthy target,
   public DNS resolving to that ALB and a valid publicly trusted certificate chain
   covering this exact hostname on port 443. Verify ownership and destination
   independently before sending credentials. Terraform checks syntax only. A raw ALB
   name, private service, distribution hostname or URL with a path is unsuitable.
   Leave this root undeployed if the approved public HTTPS endpoint is unavailable.
4. Confirm Learner Lab permissions and quotas for S3, bucket policies, CloudFront,
   Origin Access Control (OAC) and CloudFront Functions. Check budget and obtain
   separate authorization before any live plan, apply or publication. Storage,
   retained object versions, requests, transfer, function invocations, origin traffic
   and invalidations can consume budget. The shared bucket module prevents destruction.
   Stopping the application does not remove the distribution or stored versions.

## Request handling

- The [shared private bucket](../../modules/demo-private-bucket/main.tf) creates
  `uio-qa-<account-id>-web` with versioning, SSE-S3, bucket-owner enforcement and all
  public-access blocks. CloudFront signs requests to the regional REST endpoint
  with SigV4. The bucket policy denies insecure transport and grants only this
  distribution object reads through the CloudFront service principal. Every
  published asset can be read publicly through CloudFront. Publish only approved
  static files and public client configuration.
- The default CloudFront certificate covers the assigned distribution domain.
  Static HTTP requests redirect to HTTPS. GET and HEAD on `/`, `/access/callback`,
  `/access/invite` and `/access/confirmed` select `/index.html` without a redirect
  from the function. Survey links use a fragment on `/`. Files, `/assets`,
  `/.well-known`, native callbacks and unknown routes retain their paths. Add new
  client routes explicitly to [spa.js](spa.js) and its tests.
- The separate `/api` and `/api/*` behaviors require HTTPS and preserve the path.
  CloudFront connects to MS-01 using TLS 1.2. The [AllViewerExceptHostHeader policy](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/using-managed-origin-request-policies.html#managed-origin-request-policy-all-viewer-except-host-header)
  forwards query strings, cookies and viewer headers including `Authorization`,
  `Idempotency-Key` and study revision headers. CloudFront sets `Host` to the origin
  hostname for the ALB rule. All seven methods can reach the listener. Its existing
  route allowlist and MS-01 authentication and authorization remain in force.
- The API uses [CachingDisabled](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/using-managed-cache-policies.html#managed-cache-policy-caching-disabled).
  There is no shared error-page substitution or API function. A rejected or missing
  API request retains its error status. Static files use CachingOptimized, which
  has a one-second minimum cache lifetime. Invalidate affected viewer paths and
  the entry point when publishing a new bundle.

## Offline checks

Use Terraform 1.14.8 as in CI, the locked AWS provider 6.40.0 and Node.js 22.
From this directory, with a locally installed provider mirror and no AWS credentials,
run the following commands. Omit the plugin directory flag only when an approved
provider installation source is already configured.

```sh
terraform fmt -check -recursive
terraform init -backend=false -input=false -lockfile=readonly -plugin-dir="$PROVIDER_MIRROR"
terraform validate
terraform test
node --test tests/spa.test.cjs
```

All Terraform test runs use the mock AWS provider and plan mode. They cannot verify
live IAM permissions, DNS ownership, certificate trust, release contents or routing.

## Handoff after an authorized rollout

Record `web_bucket`, `distribution_id` and `web_domain` for the reviewed release.
The latter is a hostname. Use HTTPS for browser and identity-provider redirect URLs.
Register the exact QA callbacks before sign-in acceptance. Check public access
through CloudFront, denied anonymous reads from S3, asset content types, direct
navigation to each web callback, and both authorized and rejected API requests
with synthetic identities. Check that missing objects and API errors never return
the SPA entry point. Keep tokens and query credentials out of evidence.
