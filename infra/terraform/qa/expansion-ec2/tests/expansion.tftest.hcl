mock_provider "aws" {
  override_during = plan

  mock_data "aws_caller_identity" {
    defaults = { account_id = "000000003748" }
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
      arn      = "arn:aws:iam::000000003748:instance-profile/LabInstanceProfile"
      role_arn = "arn:aws:iam::000000003748:role/LabRole"
    }
  }
  mock_resource "aws_db_instance" {
    defaults = {
      address            = "uio-qa-fixture.abcdef.us-east-1.rds.amazonaws.com"
      port               = 5432
      master_user_secret = [{ secret_arn = "arn:aws:secretsmanager:us-east-1:000000003748:secret:rds-fixture" }]
    }
  }
  mock_resource "aws_instance" {
    defaults = { id = "i-00000000000000001", private_ip = "10.42.10.100" }
  }
  mock_resource "aws_ecr_repository" {
    defaults = { repository_url = "000000003748.dkr.ecr.us-east-1.amazonaws.com/uio/qa/fixture" }
  }
  mock_resource "aws_secretsmanager_secret" {
    defaults = { arn = "arn:aws:secretsmanager:us-east-1:000000003748:secret:uio/qa/fixture-application-AbCdEf" }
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

override_resource {
  target          = aws_security_group.application["products-prices"]
  override_during = plan
  values          = { id = "sg-00000007" }
}
override_resource {
  target          = aws_security_group.application["suppliers-quotes"]
  override_during = plan
  values          = { id = "sg-00000008" }
}
override_resource {
  target          = aws_security_group.database["products-prices"]
  override_during = plan
  values          = { id = "sg-00000009" }
}
override_resource {
  target          = aws_security_group.database["suppliers-quotes"]
  override_during = plan
  values          = { id = "sg-0000000a" }
}

override_resource {
  target          = aws_security_group.application["surveys"]
  override_during = plan
  values          = { id = "sg-00000011" }
}
override_resource {
  target          = aws_security_group.database["surveys"]
  override_during = plan
  values          = { id = "sg-00000012" }
}

variables {
  enable_qa_expansion        = true
  expected_account_id        = "000000003748"
  owner                      = "fixture"
  iam_mode                   = "academy"
  host_ami                   = "ami-00000000000000001"
  host_ami_parameter_version = 171
  data_key_arn               = "arn:aws:kms:us-east-1:000000003748:key/00000000-0000-0000-0000-000000000001"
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
    condition = (alltrue([for code in values(local.launcher) : sha256(code) == "bef86cc2351d4f655b6cf214cd963e28686fda2305ede387d10f04ad836c08a0"]) &&
    output.qa_commercial == null && !contains(keys(output.qa_expansion), "enable_commercial_services"))
    error_message = "Preserve the four-service release payload and inventory by default."
  }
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
    values = { account_id = "999999993748" }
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

run "commercial_expansion" {
  command = plan
  variables {
    enable_commercial_services = true
    instance_profiles = {
      geography-competition = "LabInstanceProfile", sources-evidence = "LabInstanceProfile"
      products-prices       = "LabInstanceProfile", suppliers-quotes = "LabInstanceProfile"
    }
    final_snapshot_names = {
      geography-competition = "uio-qa-geography-competition-fixture", sources-evidence = "uio-qa-sources-evidence-fixture"
      products-prices       = "uio-qa-products-prices-fixture", suppliers-quotes = "uio-qa-suppliers-quotes-fixture"
    }
  }
  assert {
    condition = (
      output.qa_expansion.enable_commercial_services && output.qa_commercial.enable_commercial_services &&
      toset(keys(output.qa_expansion.owners)) == toset(["geography-competition", "sources-evidence"]) &&
      toset(keys(output.qa_commercial.owners)) == toset(["products-prices", "suppliers-quotes"]) &&
      output.qa_commercial.owners["products-prices"].db_name == "prices_db" &&
      output.qa_commercial.owners["suppliers-quotes"].db_name == "suppliers_db" &&
      local.services["products-prices"].identity == "spiffe://uio/ms-05" &&
      local.services["suppliers-quotes"].identity == "spiffe://uio/ms-06"
    )
    error_message = "Commercial references and identities must stay separate from the first expansion."
  }
  assert {
    condition = length(aws_instance.application) == 4 && length(aws_db_instance.owned) == 4 && alltrue([
      for name, db in aws_db_instance.owned :
      db.storage_encrypted && db.multi_az && db.deletion_protection && !db.publicly_accessible &&
      db.backup_retention_period == 7 && !db.skip_final_snapshot && db.manage_master_user_password &&
      !aws_instance.application[name].associate_public_ip_address && aws_instance.application[name].root_block_device[0].encrypted &&
      aws_instance.application[name].metadata_options[0].http_tokens == "required" &&
      aws_ecr_repository.image[name].image_tag_mutability == "IMMUTABLE" &&
      aws_secretsmanager_secret.application[name].kms_key_id == var.data_key_arn &&
      aws_vpc_security_group_ingress_rule.postgres[name].referenced_security_group_id == aws_security_group.application[name].id &&
      aws_vpc_security_group_egress_rule.postgres[name].referenced_security_group_id == aws_security_group.database[name].id
    ])
    error_message = "All four expansion owners need distinct private, protected resources."
  }
  assert {
    condition = length(local.grpc_routes) == 14 && toset([
      for edge in values(local.commercial_grpc_routes) : "${edge.source}>${edge.target}"
      ]) == toset([
      "accounts-access>products-prices", "accounts-access>suppliers-quotes",
      "sources-evidence>products-prices", "sources-evidence>suppliers-quotes",
      "products-prices>studies", "suppliers-quotes>studies",
      "products-prices>sources-evidence", "suppliers-quotes>sources-evidence",
      "products-prices>geography-competition"
      ]) && alltrue([
      for name, edge in local.grpc_routes :
      aws_vpc_security_group_ingress_rule.grpc[name].security_group_id == local.service_security_groups[edge.target] &&
      aws_vpc_security_group_ingress_rule.grpc[name].referenced_security_group_id == local.service_security_groups[edge.source] &&
      aws_vpc_security_group_ingress_rule.grpc[name].from_port == 9091 &&
      aws_vpc_security_group_egress_rule.grpc[name].referenced_security_group_id == local.service_security_groups[edge.target] &&
      aws_vpc_security_group_egress_rule.grpc[name].to_port == 9091
    ])
    error_message = "Only nine additional private gRPC paths are allowed."
  }
  assert {
    condition = length(aws_ssm_document.operation) == 8 && alltrue([
      for key, document in aws_ssm_document.operation :
      length(document.content) < 60000 && document.document_type == "Command" &&
      strcontains(document.content, base64encode(local.launcher[split("/", key)[0]])) &&
      (startswith(key, "geography-competition/") || strcontains(local.launcher[split("/", key)[0]], "OWNERS.update(COMMERCIAL_OWNERS)")) &&
      jsondecode(document.content).parameters.BundleVersion.interpolationType == "ENV_VAR" &&
      (endswith(key, "/first-seed") ? !contains(keys(jsondecode(document.content).parameters), "ImageDigest") :
      jsondecode(document.content).parameters.ImageDigest.allowedPattern == "^sha256:[a-f0-9]{64}$")
    ])
    error_message = "Every commercial release and first seed must fit SSM and require pinned references."
  }
}

run "reject_incomplete_commercial_approval" {
  command = plan
  variables { enable_commercial_services = true }
  expect_failures = [var.instance_profiles, var.final_snapshot_names]
}

run "reject_surveys_without_commercial_services" {
  command = plan
  variables {
    enable_surveys = true
  }
  expect_failures = [var.enable_surveys]
}

run "reject_old_qa_account" {
  command = plan
  variables {
    expected_account_id = "000000004171"
    data_key_arn        = "arn:aws:kms:us-east-1:000000004171:key/00000000-0000-0000-0000-000000000001"
  }
  expect_failures = [var.expected_account_id]
}

run "reject_exhausted_qa_lab" {
  command = plan
  variables {
    expected_account_id = "000000002681"
    data_key_arn        = "arn:aws:kms:us-east-1:000000002681:key/00000000-0000-0000-0000-000000000001"
  }
  expect_failures = [var.expected_account_id]
}

run "seven_service_expansion" {
  command = plan
  variables {
    enable_commercial_services = true
    enable_surveys             = true
    instance_profiles = {
      geography-competition = "LabInstanceProfile", sources-evidence = "LabInstanceProfile"
      products-prices       = "LabInstanceProfile", suppliers-quotes = "LabInstanceProfile", surveys = "LabInstanceProfile"
    }
    final_snapshot_names = {
      geography-competition = "uio-qa-geography-competition-fixture", sources-evidence = "uio-qa-sources-evidence-fixture"
      products-prices       = "uio-qa-products-prices-fixture", suppliers-quotes = "uio-qa-suppliers-quotes-fixture"
      surveys               = "uio-qa-surveys-fixture"
    }
  }
  assert {
    condition = (
      output.qa_expansion.enable_surveys && output.qa_seven.enable_surveys &&
      output.qa_ten == null && output.qa_audit_provision == null &&
      length(aws_ebs_volume.reports) == 0 &&
      toset(keys(output.qa_seven.owners)) == toset(["products-prices", "suppliers-quotes", "surveys"]) &&
      output.qa_seven.owners.surveys.db_name == "surveys_db" &&
      local.services.surveys.identity == "spiffe://uio/ms-07" && local.services.surveys.db_user == "uio_surveys_app" &&
      length(aws_instance.application) == 5 && length(aws_db_instance.owned) == 5 &&
      !aws_instance.application["surveys"].associate_public_ip_address &&
      !aws_db_instance.owned["surveys"].publicly_accessible && aws_db_instance.owned["surveys"].storage_encrypted &&
      aws_db_instance.owned["surveys"].deletion_protection && aws_db_instance.owned["surveys"].multi_az &&
      aws_vpc_security_group_ingress_rule.postgres["surveys"].referenced_security_group_id == aws_security_group.application["surveys"].id &&
      length(local.grpc_routes) == 16 && toset([for edge in values(local.survey_grpc_routes) : "${edge.source}>${edge.target}"]) == toset(["accounts-access>surveys", "surveys>studies"]) &&
      length(aws_ssm_document.operation) == 10 && alltrue([for key, document in aws_ssm_document.operation : length(document.content) < 60000]) &&
      strcontains(local.launcher.surveys, "SURVEYS_ATTEMPTS_PER_MINUTE=120")
    )
    error_message = "Pin the private MS-07 data store and the only two allowed gRPC routes."
  }
}

run "reject_ten_without_surveys" {
  command = plan
  variables { enable_ten_services = true }
  expect_failures = [var.enable_ten_services]
}

run "ten_service_expansion" {
  override_resource {
    target          = aws_security_group.application["audit-retention"]
    override_during = plan
    values          = { id = "sg-00000010" }
  }
  override_resource {
    target          = aws_ebs_volume.reports[0]
    override_during = plan
    values          = { id = "vol-00000000000000009" }
  }
  command = plan
  variables {
    enable_commercial_services = true
    enable_surveys             = true
    enable_ten_services        = true
    instance_profiles          = { for service in ["geography-competition", "sources-evidence", "products-prices", "suppliers-quotes", "surveys", "analysis", "reports", "audit-retention"] : service => "LabInstanceProfile" }
    final_snapshot_names       = { for name in ["geography-competition", "sources-evidence", "products-prices", "suppliers-quotes", "surveys", "analysis", "reports", "audit-retention", "suppression"] : name => "uio-qa-${name}-fixture" }
  }
  assert {
    condition = (
      length(aws_instance.application) == 8 && length(aws_db_instance.owned) == 9 &&
      output.qa_expansion.enable_ten_services && output.qa_seven == null &&
      toset(keys(output.qa_ten.owners)) == toset(["products-prices", "suppliers-quotes", "surveys", "analysis", "reports", "audit-retention"]) &&
      output.qa_ten.owners.audit-retention.journal_db_name == "suppression_db" && output.qa_ten.owners.audit-retention.journal_db_port == 5432 &&
      output.qa_ten.owners.audit-retention.db_name == "audit_db" &&
      output.qa_ten.owners.analysis.db_name == "analysis_db" && output.qa_ten.owners.reports.db_name == "reports_db" &&
      alltrue([for db in values(aws_db_instance.owned) : db.storage_encrypted && !db.publicly_accessible && db.deletion_protection && !db.skip_final_snapshot && db.multi_az]) &&
      aws_ebs_volume.reports[0].encrypted && aws_ebs_volume.reports[0].kms_key_id == var.data_key_arn &&
      aws_volume_attachment.reports[0].instance_id == aws_instance.application["reports"].id &&
      alltrue([for host in values(aws_instance.application) : !host.associate_public_ip_address && host.metadata_options[0].http_tokens == "required"])
    )
    error_message = "Keep all service stores private with a separately retained suppression journal and encrypted archive."
  }
  assert {
    condition = (
      length(local.grpc_routes) == 23 && toset([for edge in values(local.ten_grpc_routes) : "${edge.source}>${edge.target}"]) == toset([
        "accounts-access>analysis", "accounts-access>reports", "accounts-access>audit-retention",
        "analysis>studies", "analysis>sources-evidence", "reports>studies", "reports>analysis"
      ]) &&
      local.database_owners.suppression == "audit-retention" &&
      aws_vpc_security_group_ingress_rule.postgres["suppression"].referenced_security_group_id == aws_security_group.application["audit-retention"].id &&
      aws_vpc_security_group_egress_rule.postgres["suppression"].security_group_id == aws_security_group.application["audit-retention"].id &&
      length(aws_ssm_document.operation) == 17 &&
      alltrue([for d in values(aws_ssm_document.operation) : length(d.content) < 60000]) &&
      output.qa_audit_provision.document == "uio-qa-audit-retention-provision" &&
      contains(keys(jsondecode(aws_ssm_document.operation["audit-retention/provision"].content).parameters), "ImageDigest") &&
      !strcontains(aws_ssm_document.operation["audit-retention/release"].content, "audit_operation.py")
    )
    error_message = "Review the explicit gRPC allow-list, isolated SQL connections and separate provisioning command."
  }
}
