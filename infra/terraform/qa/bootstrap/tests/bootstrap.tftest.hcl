mock_provider "aws" {}
variables {
  expected_account_id = "000000000000"
  operator_role_arn   = "arn:aws:iam::000000000000:role/voclabs"
  owner               = "fixture"
}
run "protected_state_and_distinct_owner_slots" {
  command = plan
  assert {
    condition = (aws_kms_key.state.enable_key_rotation && aws_kms_key.data.enable_key_rotation &&
      aws_s3_bucket_versioning.state.versioning_configuration[0].status == "Enabled" && !aws_s3_bucket.state[0].force_destroy &&
      aws_s3_bucket_public_access_block.state.block_public_acls && aws_s3_bucket_public_access_block.state.restrict_public_buckets &&
      toset(keys(aws_secretsmanager_secret.owner)) == toset(["accounts-access", "studies"]) &&
      toset(keys(aws_iam_role.owner)) == toset(["accounts-access", "studies"]) &&
    aws_iam_role.owner["accounts-access"].name != aws_iam_role.owner["studies"].name)
    error_message = "Bootstrap must preserve encrypted/versioned private state and separate owner identities/secret metadata."
  }
  assert {
    condition = toset(keys(aws_iam_role_policy.application)) == toset(["accounts-access", "studies"]) && alltrue([
      for attachment in aws_iam_role_policy_attachment.ssm : attachment.policy_arn == "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
    ])
    error_message = "Both owner roles require their separate runtime policy and the approved SSM agent policy."
  }
}
run "reject_cross_account_operator" {
  command = plan
  variables { operator_role_arn = "arn:aws:iam::111111111111:role/foreign" }
  expect_failures = [var.operator_role_arn]
}
run "academy_preserves_existing_bucket_without_iam_creation" {
  command = plan
  variables {
    iam_mode              = "academy"
    existing_state_bucket = "uio-qa-tfstate-fixture"
  }
  override_data {
    target = data.aws_s3_bucket.state[0]
    values = { id = "uio-qa-tfstate-fixture", bucket_region = "us-east-1" }
  }
  override_data {
    target = data.aws_iam_instance_profile.academy[0]
    values = {
      name     = "LabInstanceProfile", arn = "arn:aws:iam::000000000000:instance-profile/LabInstanceProfile"
      role_arn = "arn:aws:iam::000000000000:role/LabRole"
    }
  }
  assert {
    condition     = length(aws_s3_bucket.state) == 0 && length(aws_iam_role.owner) == 0 && length(aws_iam_instance_profile.owner) == 0 && length(aws_iam_role_policy.application) == 0 && length(aws_iam_role_policy_attachment.ssm) == 0 && length(aws_secretsmanager_secret.owner) == 2 && aws_s3_bucket_versioning.state.bucket == "uio-qa-tfstate-fixture"
    error_message = "Academy must reuse the bucket and lab identity while retaining separate secret slots and managed bucket protections."
  }
}
