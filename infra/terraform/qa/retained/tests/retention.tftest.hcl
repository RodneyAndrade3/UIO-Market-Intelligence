mock_provider "aws" {}

run "ec2_retained_assets" {
  command = plan
  variables {
    qa_stage    = "partial"
    qa_topology = "ec2"
  }
  assert {
    condition = (toset(keys(aws_ecr_repository.image)) == toset(["accounts-access", "studies"]) &&
    toset(keys(aws_cloudwatch_log_group.session)) == toset(["/uio/qa/accounts-access", "/uio/qa/studies"]) && output.qa_topology == "ec2")
    error_message = "The two-host candidate retains only its two images/log groups and protected recovery assets, without EKS or automation logs."
  }
}

run "partial_retained_assets" {
  command = plan
  variables { qa_stage = "partial" }
  assert {
    condition = (toset(keys(aws_ecr_repository.image)) == toset(["accounts-access", "studies"]) &&
    toset(keys(aws_cloudwatch_log_group.session)) == toset(["/aws/eks/uio-qa-session/cluster"]))
    error_message = "Partial retained state must exclude automation images and logs while retaining protected recovery assets."
  }
}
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
