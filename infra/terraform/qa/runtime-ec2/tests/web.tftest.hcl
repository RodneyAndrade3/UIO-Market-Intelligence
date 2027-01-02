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

run "web_off_by_default" {
  command = plan
  assert {
    condition     = length(aws_lb_listener_rule.web) == 0 && length(aws_lb_target_group.web) == 0 && length(aws_vpc_security_group_ingress_rule.web) == 0 && length(aws_vpc_security_group_egress_rule.web) == 0
    error_message = "Keep web routes, targets and port closed by default."
  }
}
run "reject_partial_web" {
  command = plan
  variables { enable_web_nginx = true }
  expect_failures = [var.enable_web_nginx]
}
run "reject_web_without_https" {
  command = plan
  variables {
    enable_qa_four_service_gateway = true
    enable_commercial_services     = true
    enable_surveys                 = true
    enable_web_nginx               = true
    listener_certificate_arn       = null
    qa_public_hostname             = null
  }
  expect_failures = [var.enable_web_nginx]
}
run "registration_requires_web" {
  command = plan
  variables {
    enable_verified_email_registration = true
  }
  expect_failures = [var.enable_verified_email_registration]
}
run "same_origin_web" {
  command = plan
  variables {
    enable_qa_four_service_gateway = true
    enable_commercial_services     = true
    enable_surveys                 = true
    enable_web_nginx               = true
  }
  assert {
    condition     = !can(local.boot_config["accounts-access"].verified_email_registration)
    error_message = "Serving the web client alone must not enable self-service registration."
  }
  assert {
    condition = (
      length(aws_lb_listener_rule.api) == 38 &&
      aws_lb_listener.https[0].default_action[0].fixed_response[0].status_code == "404" &&
      toset(keys(aws_lb_listener_rule.web)) == toset(["/", "/index.html", "/access/invite", "/access/confirmed", "/access/callback", "/assets/*", "/ocr/*"]) &&
      alltrue([for path, rule in aws_lb_listener_rule.web :
        rule.priority >= 500 && length(rule.condition) == 3 &&
        anytrue([for c in rule.condition : try(c.host_header[0].values == toset([var.qa_public_hostname]), false)]) &&
        anytrue([for c in rule.condition : try(c.path_pattern[0].values == toset([path]), false)]) &&
        anytrue([for c in rule.condition : try(c.http_request_method[0].values == toset(["GET", "HEAD"]), false)])
      ])
    )
    error_message = "Keep API and default 404 intact and restrict static routes to this host and GET/HEAD."
  }
  assert {
    condition = (
      aws_lb_target_group.web[0].health_check[0].path == "/_qa_web_health" &&
      aws_lb_target_group.web[0].port == 8088 && aws_lb_target_group_attachment.web[0].port == 8088 &&
      aws_vpc_security_group_ingress_rule.web[0].from_port == 8088 && aws_vpc_security_group_ingress_rule.web[0].to_port == 8088 &&
      aws_vpc_security_group_egress_rule.web[0].from_port == 8088 && aws_vpc_security_group_egress_rule.web[0].to_port == 8088
    )
    error_message = "Use only the private web listener port and dedicated health check."
  }
}

run "verified_email_only_on_gateway" {
  command = plan
  variables {
    enable_qa_four_service_gateway     = true
    enable_commercial_services         = true
    enable_surveys                     = true
    enable_web_nginx                   = true
    enable_verified_email_registration = true
  }
  assert {
    condition     = local.boot_config["accounts-access"].verified_email_registration == true && !can(local.boot_config["studies"].verified_email_registration)
    error_message = "Only MS-01 may enable verified owner enrollment."
  }
}
