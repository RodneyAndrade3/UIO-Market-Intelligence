mock_provider "aws" {
  override_during = plan
  mock_data "aws_availability_zones" {
    defaults = { names = ["us-east-1a", "us-east-1b"] }
  }
  mock_data "aws_iam_instance_profile" {
    defaults = {
      arn      = "arn:aws:iam::123456784309:instance-profile/LabInstanceProfile"
      role_arn = "arn:aws:iam::123456784309:role/LabRole"
    }
  }
  mock_data "aws_ami" {
    defaults = { id = "ami-0123456789abcdef0" }
  }
}

variables {
  expected_account_id = "123456784309"
}

run "closed_session_keeps_four_protected_stores" {
  command = plan

  assert {
    condition     = length(aws_instance.owner) == 0 && length(aws_nat_gateway.session) == 0 && length(aws_eip.nat) == 0 && length(aws_route53_record.owner) == 0
    error_message = "Closed sessions must release compute, paid egress and application DNS records."
  }

  assert {
    condition = length(aws_db_instance.owner) == 4 && length(aws_ecr_repository.owner) == 4 && length(aws_secretsmanager_secret.owner) == 4 && alltrue([
      for db in aws_db_instance.owner : db.storage_encrypted && !db.publicly_accessible && db.deletion_protection && db.backup_retention_period == 7 && !db.skip_final_snapshot
    ])
    error_message = "All four owners must retain independent, protected storage and release references."
  }

  assert {
    condition = local.domain == "main.uio.internal" && alltrue([
      for owner in keys(local.owners) :
      aws_db_instance.owner[owner].identifier == "uio-main-${owner}" &&
      aws_ecr_repository.owner[owner].name == "uio/main/${owner}" &&
      aws_secretsmanager_secret.owner[owner].name == "uio/main/${owner}-application"
    ])
    error_message = "Use main DNS, database, registry and secret names for every service."
  }

  assert {
    condition     = length(aws_cloudfront_distribution.preview) == 0
    error_message = "The public static preview must be opt-in."
  }
}

run "open_session_has_dedicated_private_hosts" {
  command = plan

  variables {
    session_open                 = true
    host_ami                     = "ami-0123456789abcdef0"
    allow_shared_academy_profile = true
    instance_profiles = {
      accounts-access       = "LabInstanceProfile"
      studies               = "LabInstanceProfile"
      geography-competition = "LabInstanceProfile"
      sources-evidence      = "LabInstanceProfile"
    }
  }

  assert {
    condition = length(aws_instance.owner) == 4 && length(aws_nat_gateway.session) == 1 && alltrue([
      for machine in aws_instance.owner : !machine.associate_public_ip_address && machine.instance_type == "t3.medium" &&
      machine.metadata_options[0].http_tokens == "required" && machine.root_block_device[0].encrypted
    ])
    error_message = "Exactly four dedicated private workloads need encrypted roots and IMDSv2."
  }

  assert {
    condition     = length(aws_vpc_security_group_ingress_rule.rpc) == 6 && length(aws_vpc_security_group_ingress_rule.db) == 4
    error_message = "Only the reviewed owner-to-owner and owner-to-database flows should exist."
  }
}

run "review_static_preview" {
  command = plan
  variables { enable_web_preview = true }

  assert {
    condition     = aws_cloudfront_origin_access_control.preview[0].signing_behavior == "always" && aws_cloudfront_distribution.preview[0].default_cache_behavior[0].viewer_protocol_policy == "redirect-to-https"
    error_message = "Require signed requests to the S3 origin and HTTPS for viewers."
  }
}

run "reject_incomplete_release" {
  command = plan
  variables {
    release = {
      studies = {
        image_digest   = "sha256:0000000000000000000000000000000000000000000000000000000000000000"
        bundle_version = "12345678-1234-1234-1234-123456784309"
      }
    }
  }
  expect_failures = [terraform_data.contract]
}

run "reject_shared_roles_without_acceptance" {
  command = plan
  variables {
    session_open = true
    host_ami     = "ami-0123456789abcdef0"
    instance_profiles = {
      accounts-access       = "LabInstanceProfile"
      studies               = "LabInstanceProfile"
      geography-competition = "LabInstanceProfile"
      sources-evidence      = "LabInstanceProfile"
    }
  }
  expect_failures = [terraform_data.contract]
}

run "shared_profile_is_scoped_to_the_main_lab" {
  command = plan
  variables {
    expected_account_id          = "123456789012"
    allow_shared_academy_profile = true
  }
  expect_failures = [terraform_data.contract]
}

run "qa_is_rejected" {
  command = plan
  variables { expected_account_id = "123456784171" }
  expect_failures = [var.expected_account_id]
}
