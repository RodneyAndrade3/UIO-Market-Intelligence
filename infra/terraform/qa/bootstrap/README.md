# QA bootstrap and Academy compatibility

For **QA 3748**, start with [new Academy custody](#new-academy-account-with-external-state-custody).
Do not apply a plan generated before this change. Saved Terraform plans contain
their own configuration and will not inherit these guards.

In owned mode this root creates the state bucket and its four protections, two rotating KMS keys and aliases, two empty owner secret slots, and two scoped EC2 roles/profiles with their policies. Its initial plan has 19 managed resources and no EC2, RDS, VPC, ALB, ECR publication or secret values. The runtime still requires a separate reviewed plan and creation authorization.

## Owned plan preparation

Use the approved `default` profile in `us-east-1` and supply `UIO_QA_ACCOUNT_ID` privately. Create a private, ignored folder below the checkout's `.local` directory, restrict its Windows ACL to the operator and SYSTEM, and retain an independently protected backup. With locked Terraform 1.14.8 available:

```sh
python infra/terraform/qa/prepare_bootstrap.py /private/checkout/.local/qa-bootstrap-private --owner approved-owner
```

The helper binds the account and `voclabs` role, refuses existing project assets/state and unexpected resources, and saves a plan plus sanitized counts/hash. It implements no apply. A plan or mock test does not prove effective AWS permission; check role creation, profile/policy operations, PassRole and the provider's S3 reads before authorizing execution. IAM simulation cannot override an explicit organizational deny. Do not publish saved plans, state, raw AWS errors, account/role identifiers or private inputs.

## Historical execution checkpoint

The operator explicitly authorized only the 19-resource bootstrap and a separate Supabase QA project. The bootstrap apply stopped after seven managed objects were recorded: two KMS keys, two aliases, the state bucket and two empty secret slots. No EC2 was created. AWS denied `iam:CreateRole`; the provider's `s3:GetBucketObjectLockConfiguration` read was explicitly denied by an organizational policy. The bucket creation succeeded before that read failed, leaving its Terraform instance tainted.

The existing bucket's public-access block, versioning, selected state KMS encryption and TLS-only policy were subsequently configured through permitted S3 APIs and read back successfully, within the already approved bootstrap scope. Those four configurations are not yet reconciled into Terraform state. No Object Lock change or denied API bypass was performed. Do not use this bucket as a new remote backend until the recovery review is complete.

Private state, its backups, the original now-stale saved plan and operation receipts remain together in the protected local folder. Never rerun that saved plan, initialize another bootstrap, clear the taint, destroy the bucket/keys/secrets or use `-refresh=false` to hide the failure. State handoff/import is restricted to the explicit, identity-checked Academy recovery procedure below; ordinary creation plans still reject adoption, deletion and replacement.

## Reviewed Academy resolution

The user subsequently authorized an Academy-compatible alternative while preserving the existing base and requiring approval before any instance creation. Explicit `iam_mode=academy` reuses the unmodified target-account `LabInstanceProfile` and its exact `LabRole`; it creates or edits no IAM role, profile or policy. Both host identities share broader AWS access. This is an academic host-IAM isolation exception, not proof of least privilege. Containers still receive no AWS credentials and retain IMDS isolation, owner bundles, network and database boundaries. The default `owned` mode still requires distinct owner roles.

`existing_state_bucket` selects the existing bucket as a read-only data source. The provider's bucket data source does not query Object Lock. Only its lifecycle moves to external custody; Terraform continues managing its four protections and the six original KMS/secret objects. This does not change Object Lock or override an organizational deny.

The one-time recovery helper validates the actual account, original bucket tags/region, versions, full public block, exact state KMS key, TLS policy and exact LabRole profile. It backs up the local state and records bucket custody, then forgets only the failed singleton bucket address without deleting it, imports only its four already-existing protections and requires a final no-change real plan. Original key/alias/secret IDs must remain identical. It implements no cloud apply or creation. A subsequent run rechecks custody and avoids repeating completed imports.

```sh
python infra/terraform/qa/reconcile_academy.py /private/checkout/.local/qa-bootstrap-private --reconcile-state
python infra/terraform/qa/prepare_academy_plan.py /private/checkout/.local/qa-bootstrap-private
```

The completed recovery preserved all seven original cloud objects. Its final real plan contains ten managed objects, no additions/updates/deletions/replacements and the existing bucket under external lifecycle custody. Four successful imports reconcile the previous out-of-state protections. Keep the private custody receipt, state, backups and stale original plan together; never recreate the bucket, enable `force_destroy`, or apply the old fresh-create configuration to this checkpoint. Future destruction review must include externally held bucket custody as well as Terraform state.

The second helper prepares the real initial runtime plan only: two private EC2 hosts, two protected owner RDS databases, networking and a closed public ALB. It verifies no existing QA VPC/hosts/databases/ALB/private zone would be duplicated. It pins an official Amazon host image and parameter version, stores private inputs and the hashed saved plan, and runs the normal stage/topology/destructive-change fences. It does not apply. The first-seed snapshot choice is explicit in the private plan and needs confirmation with runtime creation approval.

`enable_application_release=false` contains no SSM release documents/associations or ECR image lookups and accepts no fabricated image/bundle versions. After authorized infrastructure creation, initialize owner database grants, complete retained repositories/logs/recovery storage, publish verified application manifests, prepare private owner bundles and accept QA identity configuration. A later reviewed plan enables application releases on the same hosts; public HTTPS remains closed until the external domain and certificate are assigned. No broker or n8n is activated.

Supabase QA remains separate from development. Its verified project URL is read from the protected readiness checkpoint, not committed into reusable source. No development users, OAuth secrets or identities were copied. Real IAM simulation/dry-run checks do not reserve quota or prove future boot, routing or application acceptance. Retained recovery-bucket creation also requires an Academy-compatible ownership/protection procedure before applying that layer; do not repeat the failed managed-bucket create/read pattern there.
## New Academy account with external state custody

The historical handoff above is exclusively for the original partial state. A **new** Academy account uses the steps below. The Academy simulator explicitly denied `s3:GetBucketObjectLockConfiguration`. Direct Terraform bucket creation can succeed before provider refresh fails. The Academy root therefore requires `existing_state_bucket` and declares zero managed buckets. The external custodian preserves the bucket, tags and all versions beyond any stack teardown. Terraform owns versioning, public access blocking, SSE-KMS with the dedicated rotating state key, and the TLS-only policy. Keep the separate data key. The original 19-object creation path is for owned IAM environments only.

1. Use the private directory and default profile controls above, a fresh empty directory for the approved account ending in 3748, and private `UIO_QA_ACCOUNT_ID`. Confirm the approved Academy session and owner. From the checkout root in PowerShell 7.3+ with standard native argument passing, run the read-only request. It refuses pre-existing QA assets, requires LabInstanceProfile/LabRole and reserves a random name and matching custody tag locally. Back up the request independently before proceeding.

```powershell
$folder = (Resolve-Path .local/qa-bootstrap-private).Path
$owner = 'approved-owner'
python infra/terraform/qa/prepare_bootstrap.py $folder --owner $owner --request-academy-bucket
if ($LASTEXITCODE) { throw 'Stop and review custody.' }
```

2. **Separate cloud creation authorization required.** Only the designated custodian may create and tag this one new general-purpose bucket. Use a clean default profile without endpoint or credential overrides. Keep the receipt and AWS creation evidence private. Immediately recheck identity and absence. Run once only. A duplicate CreateBucket in us-east-1 can affect an already owned bucket. On collision, timeout, denied read, interrupted tagging or lost receipt, stop for inventory review. Never retry creation blindly, tag a pre-existing bucket, substitute another name, delete or import.

```powershell
$record = Get-Content -Raw "$folder/fresh-academy-bucket-custody.json" | ConvertFrom-Json
$env:AWS_IGNORE_CONFIGURED_ENDPOINT_URLS = 'true'
$env:AWS_MAX_ATTEMPTS = '1'
$scope = @('--profile','default','--region','us-east-1','--no-cli-pager','--output','json')
$caller = aws sts get-caller-identity @scope | ConvertFrom-Json
if ($LASTEXITCODE -or $caller.Account -ne $env:UIO_QA_ACCOUNT_ID -or $caller.Account -ne $record.account -or
    $caller.Arn -notlike "arn:aws:sts::$($record.account):assumed-role/voclabs/*" -or
    $record.bucket -cnotmatch '^uio-qa-tfstate-[a-f0-9]{32}$') { throw 'Stop on identity mismatch.' }
$inventory = aws s3api list-buckets @scope | ConvertFrom-Json
if ($LASTEXITCODE -or ($inventory.Buckets.Name -like 'uio-qa-tfstate-*')) { throw 'Review existing custody.' }
aws s3api create-bucket --bucket $record.bucket @scope > "$folder/create-result.json"
if ($LASTEXITCODE) { throw 'Stop and review creation.' }
$tags = $record.tagging | ConvertTo-Json -Depth 5 -Compress
aws s3api put-bucket-tagging --bucket $record.bucket --expected-bucket-owner $record.account --tagging $tags @scope
if ($LASTEXITCODE) { throw 'Preserve partial creation for review.' }
```

3. Leave the new bucket empty with S3 defaults and all four public access blocks enabled. Prepare a read-only saved plan. The helper checks the sole matching name, expected owner, region, exact tags, absence of versions/delete markers and policy, default encryption and unused versioning. It fails closed on denied metadata. Preserve the private receipt with the plan, inputs and local bootstrap state. Review the hash and all ten creates. Reject any IAM or bucket lifecycle change, import, move, replacement, deletion, or unrelated resource.

```powershell
python infra/terraform/qa/prepare_bootstrap.py $folder --owner $owner --academy
if ($LASTEXITCODE) { throw 'Stop before execution.' }
```

4. Execution requires independent review and authorization. Keep the bucket unused until all four controls and the exact state key are verified. For an interrupted execution, preserve the local state and inventory for manual review. Never run the legacy reconciliation/import helper on fresh custody. After successful authorized bootstrap, use `prepare_academy_plan.py` with the same folder, account and owner. It checks fresh custody and the applied controls directly. Keep the dedicated EC2 recovery receipt separate. No infrastructure execution is part of preparation.

Offline regression checks from the checkout root with the locked provider installed:

```sh
python -m unittest discover -s infra/terraform/qa -p "test_academy*.py"
python -m unittest discover -s infra/terraform/qa -p test_bootstrap.py
terraform -chdir=infra/terraform/qa/bootstrap test
```
