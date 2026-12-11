mock_provider "aws" {
  override_during = plan

  mock_data "aws_caller_identity" {
    defaults = { account_id = "000000004171" }
  }
  mock_data "aws_route53_zone" {
    defaults = { zone_id = "Z123EXPANSION000" }
  }
  mock_data "aws_ami" {
    defaults = {
      id               = "ami-00000000000000001", architecture = "x86_64"
      root_device_type = "ebs", virtualization_type = "hvm"
    }
  }
  mock_data "aws_ssm_parameter" {
    defaults = {
      version = 171
      value   = "{\"image_id\":\"ami-00000000000000001\"}"
    }
  }
  mock_data "aws_iam_instance_profile" {
    defaults = {
      arn      = "arn:aws:iam::000000004171:instance-profile/LabInstanceProfile"
      role_arn = "arn:aws:iam::000000004171:role/LabRole"
    }
  }
  mock_resource "aws_db_instance" {
    defaults = {
      address            = "uio-qa-fixture.abcdef.us-east-1.rds.amazonaws.com"
      port               = 5432
      master_user_secret = [{ secret_arn = "arn:aws:secretsmanager:us-east-1:000000004171:secret:rds-fixture" }]
    }
  }
  mock_resource "aws_instance" {
    defaults = { id = "i-00000000000000001", private_ip = "10.42.10.100" }
  }
  mock_resource "aws_ecr_repository" {
    defaults = { repository_url = "000000004171.dkr.ecr.us-east-1.amazonaws.com/uio/qa/fixture" }
  }
  mock_resource "aws_secretsmanager_secret" {
    defaults = { arn = "arn:aws:secretsmanager:us-east-1:000000004171:secret:uio/qa/fixture-application-AbCdEf" }
  }
  mock_resource "aws_route53_record" {
    defaults = { fqdn = "owner.uio-qa.internal" }
  }
}

override_data {
  target = data.aws_subnet.private["application/us-east-1a"]
  values = { vpc_id = "vpc-00000001", availability_zone = "us-east-1a", map_public_ip_on_launch = false }
}
override_data {
  target = data.aws_subnet.private["application/us-east-1b"]
  values = { vpc_id = "vpc-00000001", availability_zone = "us-east-1b", map_public_ip_on_launch = false }
}
override_data {
  target = data.aws_subnet.private["database/us-east-1a"]
  values = { vpc_id = "vpc-00000001", availability_zone = "us-east-1a", map_public_ip_on_launch = false }
}
override_data {
  target = data.aws_subnet.private["database/us-east-1b"]
  values = { vpc_id = "vpc-00000001", availability_zone = "us-east-1b", map_public_ip_on_launch = false }
}
override_data {
  target = data.aws_security_group.existing["accounts-access"]
  values = { vpc_id = "vpc-00000001", tags = { Service = "accounts-access" } }
}
override_data {
  target = data.aws_security_group.existing["studies"]
  values = { vpc_id = "vpc-00000001", tags = { Service = "studies" } }
}
override_resource {
  target          = aws_security_group.application["geography-competition"]
  override_during = plan
  values          = { id = "sg-00000003" }
}
override_resource {
  target          = aws_security_group.application["sources-evidence"]
  override_during = plan
  values          = { id = "sg-00000004" }
}
override_resource {
  target          = aws_security_group.database["geography-competition"]
  override_during = plan
  values          = { id = "sg-00000005" }
}
override_resource {
  target          = aws_security_group.database["sources-evidence"]
  override_during = plan
  values          = { id = "sg-00000006" }
}

variables {
  enable_qa_expansion        = true
  expected_account_id        = "000000004171"
  owner                      = "fixture"
  iam_mode                   = "academy"
  host_ami                   = "ami-00000000000000001"
  host_ami_parameter_version = 171
  data_key_arn               = "arn:aws:kms:us-east-1:000000004171:key/00000000-0000-0000-0000-000000000001"
  instance_profiles          = { geography-competition = "LabInstanceProfile", sources-evidence = "LabInstanceProfile" }
  final_snapshot_names       = { geography-competition = "uio-qa-geography-competition-fixture", sources-evidence = "uio-qa-sources-evidence-fixture" }
  attachment = {
    vpc_id                     = "vpc-00000001"
    private_zone_id            = "Z123EXPANSION000"
    private_domain             = "uio-qa.internal"
    application_subnet_ids     = { us-east-1a = "subnet-00000001", us-east-1b = "subnet-00000002" }
    database_subnet_ids        = { us-east-1a = "subnet-00000003", us-east-1b = "subnet-00000004" }
    service_security_group_ids = { accounts-access = "sg-00000001", studies = "sg-00000002" }
  }
}

run "separate_private_owners" {
  command = plan
  assert {
    condition = toset(keys(aws_instance.application)) == toset(["geography-competition", "sources-evidence"]) && alltrue([
      for owner, host in aws_instance.application :
      !host.associate_public_ip_address && host.metadata_options[0].http_tokens == "required" &&
      host.metadata_options[0].http_put_response_hop_limit == 1 && host.root_block_device[0].encrypted &&
      host.subnet_id == var.attachment.application_subnet_ids[local.services[owner].az] &&
      !strcontains(host.user_data, "secret") && !strcontains(host.user_data, "systemctl enable uio-qa")
    ])
    error_message = "Only new private encrypted owner hosts are provisioned and user data never installs a release."
  }
  assert {
    condition = local.grpc_routes == {
      accounts_geography = { source = "accounts-access", target = "geography-competition" }
      accounts_evidence  = { source = "accounts-access", target = "sources-evidence" }
      geography_studies  = { source = "geography-competition", target = "studies" }
      evidence_studies   = { source = "sources-evidence", target = "studies" }
      evidence_geography = { source = "sources-evidence", target = "geography-competition" }
      } && alltrue([
        for name, edge in local.grpc_routes :
        aws_vpc_security_group_ingress_rule.grpc[name].security_group_id == local.service_security_groups[edge.target] &&
        aws_vpc_security_group_ingress_rule.grpc[name].referenced_security_group_id == local.service_security_groups[edge.source] &&
        aws_vpc_security_group_ingress_rule.grpc[name].from_port == 9091 &&
        aws_vpc_security_group_egress_rule.grpc[name].referenced_security_group_id == local.service_security_groups[edge.target] &&
        aws_vpc_security_group_egress_rule.grpc[name].to_port == 9091
    ])
    error_message = "The only gRPC paths must use the documented security group and port matrix."
  }
  assert {
    condition = (
      local.services["geography-competition"].db_name == "geography_db" &&
      local.services["sources-evidence"].db_name == "evidence_db" && alltrue([
        for owner, db in aws_db_instance.owned :
        !db.publicly_accessible && db.storage_encrypted && db.multi_az && db.backup_retention_period == 7 &&
        db.manage_master_user_password && db.deletion_protection && !db.skip_final_snapshot &&
        db.final_snapshot_identifier == var.final_snapshot_names[owner] &&
        aws_vpc_security_group_ingress_rule.postgres[owner].referenced_security_group_id == aws_security_group.application[owner].id
      ])
    )
    error_message = "Use separate recoverable PostgreSQL owner databases, each reachable by only its owner."
  }
  assert {
    condition = alltrue([
      for owner in keys(local.services) :
      aws_route53_record.application[owner].zone_id == var.attachment.private_zone_id &&
      aws_route53_record.application[owner].name == "${owner}.${var.attachment.private_domain}" &&
      aws_ecr_repository.image[owner].image_tag_mutability == "IMMUTABLE" &&
      aws_secretsmanager_secret.application[owner].recovery_window_in_days == 30
    ])
    error_message = "Only private DNS, immutable images and recoverable owner secret metadata belong to the plan."
  }
}

run "pinned_manual_ssm_documents" {
  command = plan
  assert {
    condition = length(aws_ssm_document.operation) == 4 && alltrue([
      for key, document in aws_ssm_document.operation :
      length(document.content) < 60000 && document.document_type == "Command" &&
      jsondecode(document.content).parameters.BundleVersion.interpolationType == "ENV_VAR" &&
      jsondecode(document.content).parameters.BundleVersion.allowedPattern == "^[A-Za-z0-9-]{32,64}$" &&
      (endswith(key, "/first-seed") ? !contains(keys(jsondecode(document.content).parameters), "ImageDigest") :
      jsondecode(document.content).parameters.ImageDigest.allowedPattern == "^sha256:[a-f0-9]{64}$")
    ])
    error_message = "Manually invoked SSM commands must remain below the document limit and accept only immutable references."
  }
}

run "reject_unreviewed_ami_version" {
  command = plan
  variables { host_ami_parameter_version = 170 }
  expect_failures = [aws_instance.application]
}

run "blocked_when_flag_is_disabled" {
  command = plan
  variables { enable_qa_expansion = false }
  expect_failures = [var.enable_qa_expansion]
}

run "reject_another_lab_account" {
  command = plan
  override_data {
    target = data.aws_caller_identity.current
    values = { account_id = "999999994171" }
  }
  expect_failures = [terraform_data.approved_attachment]
}

run "reject_public_subnet" {
  command = plan
  override_data {
    target = data.aws_subnet.private["application/us-east-1a"]
    values = { vpc_id = "vpc-00000001", availability_zone = "us-east-1a", map_public_ip_on_launch = true }
  }
  expect_failures = [terraform_data.approved_attachment]
}
