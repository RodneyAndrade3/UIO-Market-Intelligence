mock_provider "aws" {}

override_data {
  target = data.aws_ami.host
  values = {
    id               = "ami-00000000000000000", architecture = "x86_64"
    root_device_type = "ebs", virtualization_type = "hvm"
  }
}
override_data {
  target = data.aws_iam_instance_profile.application["accounts-access"]
  values = {
    name     = "qa-accounts", arn = "arn:aws:iam::000000003748:instance-profile/qa-accounts"
    role_arn = "arn:aws:iam::000000003748:role/qa-accounts"
  }
}
override_data {
  target = data.aws_iam_instance_profile.application["studies"]
  values = {
    name     = "qa-studies", arn = "arn:aws:iam::000000003748:instance-profile/qa-studies"
    role_arn = "arn:aws:iam::000000003748:role/qa-studies"
  }
}
variables {
  environment         = "qa"
  qa_stage            = "partial"
  expected_account_id = "000000003748"
  owner               = "fixture"
  network_cidr        = "10.42.0.0/16"
  private_domain      = "uio-qa.internal"
  host_ami            = "ami-00000000000000000"
  data_key_arn        = "arn:aws:kms:us-east-1:000000003748:key/test"
  instance_profiles   = { accounts-access = "qa-accounts", studies = "qa-studies" }
  app_digests         = { for owner in ["accounts-access", "studies"] : owner => "sha256:${sha256(owner)}" }
  application_secrets = { for owner in ["accounts-access", "studies"] : owner => {
    arn        = "arn:aws:secretsmanager:us-east-1:000000003748:secret:uio/qa/${owner}-fixture"
    version_id = "00000000-0000-4000-8000-000000000001"
  } }
  recovery = { for owner in ["accounts-access", "studies"] : owner => {
    snapshot_arn = null, final_snapshot_name = "uio-qa-${owner}-fixture"
  } }
  qa_public_hostname       = "qa.example.invalid"
  listener_certificate_arn = "arn:aws:acm:us-east-1:000000003748:certificate/fixture"
  qa_auth = {
    issuer   = "https://identity.example.invalid/auth/v1", jwks_uri = "https://identity.example.invalid/auth/v1/.well-known/jwks.json"
    audience = "authenticated", user_uri = "https://identity.example.invalid/auth/v1/user"
  }
}

run "two_private_application_hosts" {
  command = plan
  assert {
    condition = (!aws_lb.facade.internal && aws_lb.facade.load_balancer_type == "application" && length(aws_subnet.public) == 2 &&
      aws_lb_listener.https[0].protocol == "HTTPS" && aws_lb_listener.https[0].port == 443 &&
      aws_lb_listener.https[0].default_action[0].type == "fixed-response" && aws_lb_listener.https[0].default_action[0].fixed_response[0].status_code == "404" &&
    toset(keys(aws_lb_listener_rule.api)) == toset(["account", "study"]) && output.qa_entry.dns_record == "CNAME")
    error_message = "Use the public ALB DNS name with HTTPS and a default-closed API allowlist; no public EC2 IP or extra fixed-IP balancer."
  }
  assert {
    condition = length(aws_ssm_document.application) == 2 && length(aws_ssm_association.application) == 2 && alltrue([
      for host in values(aws_instance.application) : !strcontains(host.user_data, "sha256:") && !strcontains(host.user_data, "secret") && !strcontains(host.user_data, "config.json")
    ])
    error_message = "Release configuration belongs to owner SSM documents, not instance bootstrap; digest/bundle updates must not replace hosts."
  }
  assert {
    condition = toset(keys(aws_instance.application)) == toset(["accounts-access", "studies"]) && alltrue([
      for owner, host in aws_instance.application : host.instance_type == "t3.medium" && !host.associate_public_ip_address &&
      host.metadata_options[0].http_tokens == "required" && host.metadata_options[0].http_put_response_hop_limit == 1 &&
      host.root_block_device[0].encrypted && host.root_block_device[0].volume_size == 20 && host.tags.Service == owner
    ])
    error_message = "Exactly two separate private encrypted hosts, with IMDSv2 and no SSH key, are required."
  }
  assert {
    condition = (length(aws_subnet.application) == 2 && length(aws_subnet.database) == 2 && aws_route53_zone.service.name == var.private_domain &&
      !aws_lb.facade.internal && aws_lb_target_group.facade.target_type == "ip" && aws_lb_target_group.facade.protocol == "HTTPS" &&
      aws_vpc_security_group_ingress_rule.grpc.from_port == 9091 && aws_vpc_security_group_ingress_rule.grpc.to_port == 9091 &&
      local.boot_config.studies.auth == null && local.boot_config.accounts-access.auth == var.qa_auth &&
    !contains(keys(local.boot_config.accounts-access), "expansion_gateway"))
    error_message = "Keep private service discovery, facade-only HTTPS and owner-specific configuration."
  }
  assert {
    condition = (alltrue([for owner, db in aws_db_instance.owned : db.storage_encrypted && db.multi_az && !db.publicly_accessible && !db.skip_final_snapshot && db.backup_retention_period == 7]) &&
      toset(keys(aws_db_instance.owned)) == toset(["accounts-access", "studies"]) && output.qa_topology == "ec2" && output.qa_stage == "partial" &&
    output.messaging_contract.studies_environment.UIO_DELIVERY_ENABLED == "false" && length(output.messaging_contract.studies_files) == 0)
    error_message = "Preserve separate durable owner data and explicitly deferred delivery."
  }
}
run "reject_full_stage" {
  command = plan
  variables { qa_stage = "full" }
  expect_failures = [var.qa_stage]
}
run "reviewed_expansion_gateway_is_private_and_preserves_callback" {
  command = plan
  variables {
    enable_qa_four_service_gateway  = true
    enable_qa_notification_callback = true
  }
  assert {
    condition = (
      local.boot_config.accounts-access.expansion_gateway.geography_hostname == "geography-competition.uio-qa.internal" &&
      local.boot_config.accounts-access.expansion_gateway.evidence_hostname == "sources-evidence.uio-qa.internal" &&
      local.boot_config.accounts-access.expansion_gateway.callback_enabled &&
      !contains(keys(local.boot_config.studies), "expansion_gateway") &&
      !contains(keys(local.boot_config.accounts-access), "commercial_gateway") &&
      local.owner_runners.accounts-access == "accounts_expansion.py" &&
      local.owner_runners.studies == "host_service.py"
    )
    error_message = "The private QA gateway must preserve the callback and leave Studies unchanged."
  }
}
run "commercial_gateway_requires_the_four_service_gateway" {
  command = plan
  variables { enable_commercial_services = true }
  expect_failures = [var.enable_commercial_services]
}
run "commercial_gateway_targets_only_accounts" {
  command = plan
  variables {
    enable_qa_four_service_gateway  = true
    enable_qa_notification_callback = true
    enable_commercial_services      = true
  }
  assert {
    condition = (
      local.boot_config.accounts-access.commercial_gateway.prices_hostname == "products-prices.uio-qa.internal" &&
      local.boot_config.accounts-access.commercial_gateway.suppliers_hostname == "suppliers-quotes.uio-qa.internal" &&
      local.boot_config.accounts-access.expansion_gateway.callback_enabled &&
      local.owner_runners.accounts-access == "accounts_commercial.py" &&
      local.owner_runners.studies == "host_service.py" &&
      !contains(keys(local.boot_config.studies), "commercial_gateway")
    )
    error_message = "Keep the MS-01 commercial gateway private and leave MS-02 unchanged."
  }
}
run "dns_handoff_keeps_public_access_closed" {
  command = plan
  variables {
    qa_public_hostname       = null
    listener_certificate_arn = null
  }
  assert {
    condition = (!aws_lb.facade.internal && length(aws_lb_listener.https) == 0 && length(aws_lb_listener_rule.api) == 0 &&
    length(aws_vpc_security_group_ingress_rule.https_entry) == 0 && output.qa_entry.url == null && !output.qa_entry.https_enabled)
    error_message = "DNS handoff must not expose HTTP/plaintext or accept public traffic before domain and certificate are configured."
  }
}
run "official_amazon_host_avoids_a_custom_image_bake" {
  command = plan
  variables {
    host_ami_origin            = "amazon-ecs"
    host_ami_parameter_version = 164
  }
  override_data {
    target = data.aws_ssm_parameter.host[0]
    values = { value = "{\"image_id\":\"ami-00000000000000000\"}", version = 164 }
  }
  assert {
    condition     = alltrue([for host in values(aws_instance.application) : host.root_block_device[0].volume_size == 30 && strcontains(host.user_data, "systemctl disable --now ecs.service")])
    error_message = "The pinned official AL2023 host needs its 30 GiB root and must not activate ECS."
  }
}
run "reject_unmatched_official_image" {
  command = plan
  variables {
    host_ami_origin            = "amazon-ecs"
    host_ami_parameter_version = 164
  }
  override_data {
    target = data.aws_ssm_parameter.host[0]
    values = { value = "{\"image_id\":\"ami-11111111111111111\"}", version = 164 }
  }
  expect_failures = [aws_instance.application]
}
run "reviewed_application_update_uses_approved_ami" {
  command = plan
  variables {
    host_ami_origin             = "amazon-ecs"
    host_ami_parameter_version  = 164
    reviewed_application_update = true
  }
  assert {
    condition = length(data.aws_ssm_parameter.host) == 0 && alltrue([
      for host in values(aws_instance.application) : host.ami == var.host_ami
    ])
    error_message = "Application updates must reuse the approved image without reading the current recommendation."
  }
}
run "reject_hostname_without_certificate" {
  command = plan
  variables { listener_certificate_arn = null }
  expect_failures = [var.listener_certificate_arn]
}
run "reject_certificate_without_hostname" {
  command = plan
  variables { qa_public_hostname = null }
  expect_failures = [var.listener_certificate_arn]
}
run "reject_wrong_environment" {
  command = plan
  variables { environment = "production" }
  expect_failures = [var.environment]
}
run "reject_shared_profile" {
  command = plan
  variables { instance_profiles = { accounts-access = "shared", studies = "shared" } }
  expect_failures = [var.instance_profiles]
}
run "reject_wrong_owner_secret" {
  command = plan
  variables {
    application_secrets = { for owner in ["accounts-access", "studies"] : owner => {
      arn        = "arn:aws:secretsmanager:us-east-1:000000003748:secret:uio/qa/studies-crossed"
      version_id = "00000000-0000-4000-8000-000000000001"
    } }
  }
  expect_failures = [var.application_secrets]
}
run "reject_duplicate_images" {
  command = plan
  variables { app_digests = { for owner in ["accounts-access", "studies"] : owner => "sha256:${sha256("shared")}" } }
  expect_failures = [var.app_digests]
}
run "reject_foreign_recovery" {
  command = plan
  variables {
    recovery = { for owner in ["accounts-access", "studies"] : owner => {
      snapshot_arn = "arn:aws:rds:us-west-2:111111111111:snapshot:foreign", final_snapshot_name = "uio-qa-${owner}-fixture"
    } }
  }
  expect_failures = [var.recovery]
}
run "academy_infrastructure_precedes_application_release" {
  command = plan
  variables {
    iam_mode                   = "academy"
    instance_profiles          = { accounts-access = "LabInstanceProfile", studies = "LabInstanceProfile" }
    enable_application_release = false
    app_digests                = null
    application_secrets        = null
    qa_public_hostname         = null
    listener_certificate_arn   = null
  }
  override_data {
    target = data.aws_iam_instance_profile.application["accounts-access"]
    values = {
      name     = "LabInstanceProfile", arn = "arn:aws:iam::000000003748:instance-profile/LabInstanceProfile"
      role_arn = "arn:aws:iam::000000003748:role/LabRole"
    }
  }
  override_data {
    target = data.aws_iam_instance_profile.application["studies"]
    values = {
      name     = "LabInstanceProfile", arn = "arn:aws:iam::000000003748:instance-profile/LabInstanceProfile"
      role_arn = "arn:aws:iam::000000003748:role/LabRole"
    }
  }
  assert {
    condition     = length(aws_instance.application) == 2 && length(aws_ssm_document.application) == 0 && length(aws_ssm_association.application) == 0 && length(data.aws_ecr_image.application) == 0 && length(aws_lb_listener.https) == 0 && length(aws_vpc_security_group_ingress_rule.https_entry) == 0 && !output.application_release_enabled && output.iam_mode == "academy" && alltrue([for host in values(aws_instance.application) : host.iam_instance_profile == "LabInstanceProfile"])
    error_message = "Infrastructure phase must keep exactly two private hosts and no application release, fake artifact references or public access."
  }
}
run "reject_arbitrary_shared_academy_identity" {
  command = plan
  variables {
    iam_mode          = "academy"
    instance_profiles = { accounts-access = "AdministratorProfile", studies = "AdministratorProfile" }
  }
  expect_failures = [var.instance_profiles]
}

run "only_studies_can_opt_in_to_private_broker_delivery" {
  command = plan
  variables {
    studies_broker_security_group_id = "sg-00000000374800001"
    enable_studies_broker_delivery   = true
  }
  override_resource {
    target = aws_vpc.qa
    values = { id = "vpc-00000000374800001" }
  }
  override_resource {
    target          = aws_db_instance.owned["studies"]
    override_during = plan
    values          = { address = "studies.db.example.invalid" }
  }
  override_resource {
    target          = aws_db_instance.owned["accounts-access"]
    override_during = plan
    values          = { address = "accounts.db.example.invalid" }
  }
  override_data {
    target = data.aws_security_group.studies_brokers[0]
    values = {
      id     = "sg-00000000374800001"
      vpc_id = "vpc-00000000374800001"
      tags   = { Project = "UIO-Market-Intelligence", Environment = "qa", Service = "brokers" }
    }
  }
  assert {
    condition = (
      output.messaging_contract.studies_environment.UIO_DELIVERY_ENABLED == "true" &&
      output.messaging_contract.studies_environment.MESSAGING_PROFILE == "mtls" &&
      output.qa_stage == "partial" &&
      length(output.messaging_contract.n8n_environment) == 0 &&
      length(jsondecode(aws_ssm_document.application["studies"].content).mainSteps[0].inputs.runCommand) == 3 &&
      length(jsondecode(aws_ssm_document.application["accounts-access"].content).mainSteps[0].inputs.runCommand) == 1
    )
    error_message = "Opt in only the Studies host and keep QA automation off."
  }
  assert {
    condition = (
      toset([for rule in aws_vpc_security_group_egress_rule.studies_brokers : rule.from_port]) == toset([9093, 5671]) &&
      alltrue([for rule in aws_vpc_security_group_egress_rule.studies_brokers :
        rule.from_port == rule.to_port && rule.ip_protocol == "tcp" &&
        rule.referenced_security_group_id == "sg-00000000374800001"
      ])
    )
    error_message = "MS-02 can connect only to the two approved private TLS listeners."
  }
}

run "reject_delivery_without_broker_group" {
  command = plan
  variables { enable_studies_broker_delivery = true }
  expect_failures = [var.enable_studies_broker_delivery]
}

run "survey_gateway_is_opt_in" {
  command = plan
  variables { enable_surveys = true }
  expect_failures = [var.enable_surveys]
}

run "seven_service_https_facade" {
  command = plan
  variables {
    enable_qa_four_service_gateway = true
    enable_commercial_services     = true
    enable_surveys                 = true
  }
  assert {
    condition = (
      output.qa_seven_gateway.expected_account_id == "000000003748" &&
      output.qa_seven_gateway.enable_qa_four_service_gateway && output.qa_ten_gateway == null &&
      !contains(keys(local.boot_config.accounts-access), "ten_gateway") &&
      length(aws_instance.application) == 2 && length(aws_db_instance.owned) == 2 &&
      alltrue([for spec in values(local.api_routes) : !can(regex("/(analysis|reports|audit)/", spec.path))]) &&
      local.boot_config.accounts-access.survey_gateway.hostname == "surveys.uio-qa.internal" &&
      !contains(keys(local.boot_config.studies), "survey_gateway") &&
      length(aws_lb_listener_rule.api) == length(local.api_routes) &&
      length(distinct([for spec in values(local.api_routes) : spec.priority])) == length(local.api_routes) &&
      alltrue([for spec in values(local.api_routes) : startswith(spec.path, "/api/v1/") &&
      !strcontains(spec.path, "notification") && !strcontains(spec.path, "actuator") && spec.path != "/api/v1/studies/*"]) &&
      toset([for spec in values(local.api_routes) : "${spec.method} ${spec.path}" if startswith(spec.path, "/api/v1/public/")]) ==
      toset(["POST /api/v1/public/surveys/form", "POST /api/v1/public/surveys/responses"])
    )
    error_message = "Only allow the reviewed API routes and expose the survey gateway on MS-01."
  }
}

run "reject_ten_without_surveys" {
  command = plan
  variables { enable_ten_services = true }
  expect_failures = [var.enable_ten_services]
}

run "ten_service_https_facade" {
  command = plan
  variables {
    enable_qa_four_service_gateway = true
    enable_commercial_services     = true
    enable_surveys                 = true
    enable_ten_services            = true
  }
  assert {
    condition = (
      output.qa_seven_gateway == null && output.qa_ten_gateway.expected_account_id == "000000003748" &&
      local.boot_config.accounts-access.ten_gateway == {
        analysis = "analysis.uio-qa.internal", reports = "reports.uio-qa.internal", audit-retention = "audit-retention.uio-qa.internal"
      } &&
      !contains(keys(local.boot_config.studies), "ten_gateway") &&
      length(aws_lb_listener_rule.api) == 51 &&
      length(distinct([for spec in values(local.api_routes) : spec.priority])) == 51 &&
      toset([for spec in values(local.api_routes) : "${spec.method} ${spec.path}" if startswith(spec.path, "/api/v1/audit")]) ==
      toset(["GET /api/v1/audit/access", "GET /api/v1/audit/events/*"]) &&
      alltrue([for spec in values(local.api_routes) : !strcontains(spec.path, "actuator") && !strcontains(spec.path, "notification")])
    )
    error_message = "Restrict access to MS-01 and allow only audit access checks and individual event reads."
  }
}
