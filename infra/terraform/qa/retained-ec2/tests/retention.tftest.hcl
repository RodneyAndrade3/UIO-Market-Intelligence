mock_provider "aws" {}
override_data {
  target = data.aws_s3_bucket.recovery
  values = {
    id = "uio-qa-recovery-fixture", arn = "arn:aws:s3:::uio-qa-recovery-fixture", bucket_region = "us-east-1"
  }
}
variables {
  expected_account_id = "000000000000"
  environment         = "qa"
  owner               = "fixture"
  qa_stage            = "partial"
  qa_topology         = "ec2"
  data_key_arn        = "arn:aws:kms:us-east-1:000000000000:key/fixture"
  recovery_bucket     = "uio-qa-recovery-fixture"
}
run "two_artifacts_and_owner_logs_without_new_compute_or_bucket" {
  command = plan
  assert {
    condition = (toset(keys(aws_ecr_repository.image)) == toset(["accounts-access", "studies"]) &&
      toset(keys(aws_cloudwatch_log_group.session)) == toset(["accounts-access", "studies"]) &&
      alltrue([for r in aws_ecr_repository.image : r.image_tag_mutability == "IMMUTABLE" && !r.force_delete]) &&
      alltrue([for r in aws_cloudwatch_log_group.session : r.kms_key_id == var.data_key_arn && r.retention_in_days == 7]) &&
      aws_s3_bucket_versioning.recovery.versioning_configuration[0].status == "Enabled" &&
      aws_s3_bucket_public_access_block.recovery.block_public_acls && aws_s3_bucket_public_access_block.recovery.ignore_public_acls &&
    aws_s3_bucket_public_access_block.recovery.block_public_policy && aws_s3_bucket_public_access_block.recovery.restrict_public_buckets)
    error_message = "Keep exactly two immutable owner artifacts/logs and protected existing recovery storage."
  }
}
run "reject_full_stage" {
  command = plan
  variables { qa_stage = "full" }
  expect_failures = [var.qa_stage]
}
run "reject_eks_topology" {
  command = plan
  variables { qa_topology = "eks" }
  expect_failures = [var.qa_topology]
}
run "reject_state_bucket_as_recovery" {
  command = plan
  variables { recovery_bucket = "uio-qa-tfstate-fixture" }
  expect_failures = [var.recovery_bucket]
}
