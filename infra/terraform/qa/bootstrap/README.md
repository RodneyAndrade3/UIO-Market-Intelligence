# QA bootstrap and partial-apply custody

This root creates the state bucket and its four protections, two rotating KMS keys and aliases, two empty owner secret slots, and two scoped EC2 roles/profiles with their policies. Its initial plan has 19 managed resources and no EC2, RDS, VPC, ALB, ECR publication or secret values. The runtime still requires a separate reviewed plan and creation authorization.

## Plan preparation

Use the approved `default` profile in `us-east-1` and supply `UIO_QA_ACCOUNT_ID` privately. Create a private, ignored folder below the checkout's `.local` directory, restrict its Windows ACL to the operator and SYSTEM, and retain an independently protected backup. With locked Terraform 1.14.8 available:

```sh
python infra/terraform/qa/prepare_bootstrap.py /private/checkout/.local/qa-bootstrap-private --owner approved-owner
```

The helper binds the account and `voclabs` role, refuses existing project assets/state and unexpected resources, and saves a plan plus sanitized counts/hash. It implements no apply. A plan or mock test does not prove effective AWS permission; check role creation, profile/policy operations, PassRole and the provider's S3 reads before authorizing execution. IAM simulation cannot override an explicit organizational deny. Do not publish saved plans, state, raw AWS errors, account/role identifiers or private inputs.

## Current execution checkpoint

The operator explicitly authorized only the 19-resource bootstrap and a separate Supabase QA project. The bootstrap apply stopped after seven managed objects were recorded: two KMS keys, two aliases, the state bucket and two empty secret slots. No EC2 was created. AWS denied `iam:CreateRole`; the provider's `s3:GetBucketObjectLockConfiguration` read was explicitly denied by an organizational policy. The bucket creation succeeded before that read failed, leaving its Terraform instance tainted.

The existing bucket's public-access block, versioning, selected state KMS encryption and TLS-only policy were subsequently configured through permitted S3 APIs and read back successfully, within the already approved bootstrap scope. Those four configurations are not yet reconciled into Terraform state. No Object Lock change or denied API bypass was performed. Do not use this bucket as a new remote backend until the recovery review is complete.

Private state, its backups, the original now-stale saved plan and operation receipts remain together in the protected local folder. Never rerun that saved plan, initialize another bootstrap, clear the taint, remove state, import assets, destroy the bucket/keys/secrets or use `-refresh=false` to hide the failure. `prevent_destroy` deliberately stops an accidental tainted-bucket replacement.

## Required resolution before resuming

1. Ask the lab administrator to approve the S3 metadata read needed by the locked provider, or provide an explicitly reviewed compatible backend-management method. A denied optional read does not mean the bucket was never created.
2. Obtain the two scoped owner roles/profiles and their SSM/ECR/secret/log/KMS permissions, plus the operator's permitted PassRole. If the administrator supplies them externally, review their ownership and reconcile the original bootstrap design/state before generating another plan.
3. The existing `LabInstanceProfile`/`LabRole` is only a possible academic alternative. Its simulated access does not prove launch permission and it grants a broader shared host identity. The current runtime rejects shared profiles and roles. Using it requires an explicit security decision and a separately reviewed implementation; do not substitute it silently or modify the lab-managed role.
4. Back up and review the exact partial state, live bucket/key/secret metadata and out-of-state bucket protections. Prepare a recovery plan that preserves every existing object and reconciles protections without deletion/replacement. Do not resume the fresh-create helper against this checkpoint.
5. After the base is reconciled, prepare retained ECR/log/recovery resources, publish verified image manifests, pin owner bundle versions and complete QA identity/DB initialization inputs. Then generate and review the real two-host runtime plan. Approval of the bootstrap does not authorize those later resources.

Supabase QA is separate from development and was verified healthy. Its project reference and endpoint belong in protected environment inputs. No development identities, OAuth secrets or users were copied. Public-domain assignment remains an external handoff using the future ALB DNS name.
