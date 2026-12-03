# Retained assets for the accepted two-host QA

This root owns two immutable encrypted ECR repositories, two encrypted seven-day
log groups and the four protection configurations of the dedicated recovery S3
bucket. It creates no compute, database, IAM role, public listener or messaging
workload. Its backend key is `qa/ec2/retained/terraform.tfstate`. Partial/EC2
fences reject reuse of the older retained EKS state or full QA stage.

AWS Academy denies the bucket-resource Object Lock read. The bucket's physical
lifecycle therefore remains in external custody, with a protected creation
receipt. A data source reads the same bucket; Terraform preserves its public
access block, versioning, data-key encryption and TLS-only policy. The helper
refuses to adopt a bucket without its original completed receipt and ownership
tags. Never delete the bucket or create a replacement to work around expired
credentials. A failed first creation must be reconciled against that receipt.

`prepare_retained_ec2.py <private-folder> --create-recovery-storage` explicitly
prepares missing dedicated storage and an account-bound saved plan; it does not
apply Terraform. It rejects additions beyond this root's exact asset set and
any update, replacement, deletion or state adoption. Review and apply only the
saved plan after the appropriate infrastructure authorization. The real QA
assets have already been created; this is not a request to create them again.

Run `terraform fmt -check`, `terraform validate` and `terraform test` here. The
four provider-mocked cases validate the asset inventory and reject full, EKS and
state-bucket inputs. Mock tests do not establish live AWS permissions or log
delivery. See the [service-release runbook](../../../../docs/qa-partial-release.md)
for current operations and acceptance evidence.
