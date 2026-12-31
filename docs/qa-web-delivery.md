# SCRUM-86 | Publish the QA web client

[Deployment and Operations](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5701640) specifies private S3 storage for web assets and CloudFront delivery. See [the isolated Terraform root](../infra/terraform/qa/web-edge/README.md) for resources and offline checks. This procedure covers only the static browser client. Android, Windows, service images, report storage, evidence, backups and main have separate lifecycles.

## Before enabling the workflow

1. Keep the web changes separate from the application promotion. Compare the QA client tree to the approved MS-07 snapshot. Review the workflow changes on QA without importing later services from dev. The existing 23 reviews do not include this infrastructure.
2. Obtain approval for the QA web plan, resources, budget and lab permissions. Verify the full account ending in 3748. Confirm a publicly resolvable, approved HTTPS MS-01 origin with a matching trusted certificate. A CloudFront viewer URL alone does not solve origin TLS. Check the service host routing, forwarded authentication, redirect allowlists, CSP and allowed origins before authorizing login.
3. Protect the GitHub environment `qa` with branch restrictions and a reviewer. Confirm that the workflow can be dispatched on the intended repository. The [GitHub dispatch documentation](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#workflow_dispatch) describes the default-branch requirement. This branch does not install anything on main. The PR workflow runs offline checks without using the environment. Do not enable an automatic deployment to work around an unavailable manual action.
4. Keep `UIO_QA_TEN_ENABLED` and `UIO_QA_BASELINE_AUTODEPLOY` off. No credentials are required for the PR tests. Set only browser-safe repository variables for the build. Every value included by Vite can be read by visitors.

| Repository variable | Purpose |
| --- | --- |
| `UIO_QA_WEB_ENABLED` | Explicit opt-in for a QA push build configured for web delivery. Leave unset until ready. A push never publishes to S3. |
| `UIO_QA_WEB_SUPABASE_URL` | Approved hosted project URL, without a trailing slash |
| `UIO_QA_WEB_PUBLISHABLE_KEY` | Browser key beginning with `sb_publishable_`. Never use a service role, private key, provider secret or user token. |
| `UIO_QA_WEB_EMAIL_REGISTRATION`, `UIO_QA_WEB_GOOGLE_ENROLLMENT`, `UIO_QA_WEB_MICROSOFT_ENROLLMENT`, `UIO_QA_WEB_OWNER_LOCATIONS` | Set each to `true` only after its corresponding backend and external configuration are ready. Each change requires a fresh build. |

## Release review

1. Verify the latest successful Service CI push for the current QA SHA. Inspect the build configuration and its `web-dist` artifact before approving that SHA. If the artifact expired, run the full build again and repeat review. Do not rely on PR artifacts. Do not change the build variables during approval.
2. In the QA environment provide the protected full account ID in `UIO_QA_ACCOUNT_ID`, approved SHA in `UIO_QA_WEB_RELEASE_SHA` and the three temporary AWS credential secrets. Supply `UIO_QA_WEB_DISTRIBUTION_ID` and `UIO_QA_WEB_API_HOST` as QA environment variables from the reviewed Terraform outputs and origin. The QA web bucket is derived from the account. Keep the state bucket separate.
3. Select **QA web delivery**, branch `qa`, the exact 40-character SHA and operation `verify`. This checks the latest successful run, ZIP digest, Supabase browser configuration, target account, bucket and distribution. It reads existing AWS objects and computes changes. It does not publish or run Terraform. Record the approved SHA, run, artifact ID and digest.
4. Only after a separate deployment decision, repeat the manual check with `publish`. The publisher writes assets before the entry point, preserves earlier versions, and waits for CloudFront invalidation. It never restarts the API. Keep the per-object version receipts. Clear the approval secret after use.
5. Check that unsigned direct S3 reads fail, the CloudFront root and browser callbacks load over HTTPS, and invalid API routes yield API responses. Test interactive login with the approved synthetic account, a study read and a sign-out. Verify the MS-07 survey URL and OCR assets. Confirm no authenticated response is cached. Keep user data and callback URLs out of evidence.

## Recovery

If verification fails, leave the bucket unchanged. If publication stops after writes, compare the receipts with live versions. Do not delete new hashed assets. Restore the last approved mutable object versions as new S3 versions under separate approval, with `index.html` last, then invalidate the distribution and verify it. A failed invalidation can leave new versions in S3. For an application revert, use a reviewed revert through the normal branch process and publish the new green QA head. The release gate rejects stale commits.

The lab must allow S3 and CloudFront operations. Check storage of retained object versions, requests, traffic, invalidations and function invocations when estimating cost. No live lab, real credentials, provider login, DNS, certificate, distribution or permission was verified by the offline tests.
