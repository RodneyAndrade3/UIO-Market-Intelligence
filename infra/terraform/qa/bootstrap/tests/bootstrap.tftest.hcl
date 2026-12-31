override_data {
  target = data.aws_iam_instance_profile.academy[0]
  values = {
    name     = "LabInstanceProfile", arn = "arn:aws:iam::000000000000:instance-profile/LabInstanceProfile"
    role_arn = "arn:aws:iam::000000000000:role/LabRole"
  }
}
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
run "reject_default_owned_mode_for_3748" {
  command = plan
  variables {
    expected_account_id = "000000003748"
    operator_role_arn   = "arn:aws:iam::000000003748:role/voclabs"
  }
  expect_failures = [var.iam_mode]
}
run "reject_academy_direct_creation" {
  command = plan
  variables { iam_mode = "academy" }
  expect_failures = [var.existing_state_bucket]
}
run "reject_foreign_bucket_name" {
  command = plan
  variables {
    iam_mode              = "academy"
    existing_state_bucket = "foreign"
  }
  expect_failures = [var.existing_state_bucket]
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
  assert {
    condition = (
      aws_s3_bucket_public_access_block.state.block_public_acls &&
      aws_s3_bucket_public_access_block.state.ignore_public_acls &&
      aws_s3_bucket_public_access_block.state.block_public_policy &&
      aws_s3_bucket_public_access_block.state.restrict_public_buckets &&
      aws_s3_bucket_versioning.state.versioning_configuration[0].status == "Enabled" &&
      one(aws_s3_bucket_server_side_encryption_configuration.state.rule).apply_server_side_encryption_by_default[0].sse_algorithm == "aws:kms" &&
      aws_kms_key.state.enable_key_rotation && aws_kms_key.data.enable_key_rotation &&
      jsondecode(aws_s3_bucket_policy.state.policy).Statement[0].Condition.Bool["aws:SecureTransport"] == "false"
    )
    error_message = "Academy requires private versioned state, rotating KMS and mandatory TLS."
  }
  assert {
    condition     = length(aws_s3_bucket.state) == 0 && length(aws_iam_role.owner) == 0 && length(aws_iam_instance_profile.owner) == 0 && length(aws_iam_role_policy.application) == 0 && length(aws_iam_role_policy_attachment.ssm) == 0 && length(aws_secretsmanager_secret.owner) == 2 && aws_s3_bucket_versioning.state.bucket == "uio-qa-tfstate-fixture"
    error_message = "Academy must reuse the bucket and lab identity while retaining separate secret slots and managed bucket protections."
  }
}

run "reject_academy_foreign_region" {
  command = plan
  variables {
    iam_mode              = "academy"
    existing_state_bucket = "uio-qa-tfstate-fixture"
  }
  override_data {
    target = data.aws_s3_bucket.state[0]
    values = { id = "uio-qa-tfstate-fixture", bucket_region = "us-west-2" }
  }
  expect_failures = [data.aws_s3_bucket.state[0]]
}
