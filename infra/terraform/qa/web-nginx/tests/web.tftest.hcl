mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = { account_id = "000000003748" }
  }
  mock_data "aws_s3_bucket" {
    defaults = { bucket_region = "us-east-1", arn = "arn:aws:s3:::uio-qa-000000003748-web-nginx" }
  }
  mock_data "aws_resourcegroupstaggingapi_resources" {
    defaults = {
      resource_tag_mapping_list = [{
        resource_arn = "arn:aws:s3:::uio-qa-000000003748-web-nginx"
        tags = {
          Project     = "UIO-Market-Intelligence"
          Environment = "qa"
          ManagedBy   = "external"
          Component   = "web-nginx"
          Owner       = "fixture"
        }
      }]
    }
  }
}
variables {
  expected_account_id = "000000003748"
  owner               = "fixture"
}
run "private_web" {
  command = plan
  assert {
    condition = (
      output.bucket_name == "uio-qa-000000003748-web-nginx" &&
      aws_s3_bucket_public_access_block.web.block_public_acls && aws_s3_bucket_public_access_block.web.ignore_public_acls &&
      aws_s3_bucket_public_access_block.web.block_public_policy && aws_s3_bucket_public_access_block.web.restrict_public_buckets &&
      aws_s3_bucket_ownership_controls.web.rule[0].object_ownership == "BucketOwnerEnforced" &&
      aws_s3_bucket_versioning.web.versioning_configuration[0].status == "Enabled" &&
      one(aws_s3_bucket_server_side_encryption_configuration.web.rule).apply_server_side_encryption_by_default[0].sse_algorithm == "AES256"
    )
    error_message = "All bucket protections are required."
  }
  assert {
    condition = alltrue([for s in jsondecode(aws_s3_bucket_policy.web.policy).Statement :
      s.Effect == "Deny" && s.Action == "s3:*" && s.Principal == "*" &&
      s.Condition.Bool["aws:SecureTransport"] == "false" && toset(s.Resource) == toset([local.arn, "${local.arn}/*"])
    ]) && length(jsondecode(aws_s3_bucket_policy.web.policy).Statement) == 1
    error_message = "Deny plaintext without granting reads."
  }
}
run "reject_unowned" {
  command = plan
  override_data {
    target = data.aws_resourcegroupstaggingapi_resources.web
    values = { resource_tag_mapping_list = [] }
  }
  expect_failures = [data.aws_resourcegroupstaggingapi_resources.web]
}
run "reject_different_owner_tag" {
  command = plan
  variables { owner = "different" }
  expect_failures = [data.aws_resourcegroupstaggingapi_resources.web]
}
run "reject_foreign_session" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "111111113748" }
  }
  expect_failures = [data.aws_caller_identity.current]
}
run "reject_region" {
  command = plan
  override_data {
    target = data.aws_s3_bucket.web
    values = { bucket_region = "us-west-2", arn = "arn:aws:s3:::uio-qa-000000003748-web-nginx" }
  }
  expect_failures = [data.aws_s3_bucket.web]
}
