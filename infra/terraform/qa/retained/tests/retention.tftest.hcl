mock_provider "aws" {}
variables {
  expected_account_id = "000000000000"
  environment         = "qa"
  owner               = "fixture"
  data_key_arn        = "arn:aws:kms:us-east-1:000000000000:key/test"
}
run "protected_artifacts" {
  command = plan
  assert {
    condition = !aws_s3_bucket.recovery.force_destroy && aws_s3_bucket_versioning.recovery.versioning_configuration[0].status == "Enabled" && aws_s3_bucket_public_access_block.recovery.restrict_public_buckets && alltrue([
      for repo in aws_ecr_repository.image : !repo.force_delete && repo.image_tag_mutability == "IMMUTABLE"
    ])
    error_message = "Recovery versions and immutable repositories must survive a session."
  }
}
