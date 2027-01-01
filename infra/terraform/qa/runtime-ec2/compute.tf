variable "host_ami" {
  type        = string
  description = "Reviewed owned or version-pinned official Amazon AL2023 x86_64 image with Docker, AWS CLI v2, Python 3, OpenSSL, iptables and SSM Agent installed."
  validation {
    condition     = can(regex("^ami-[0-9a-f]{17}$", var.host_ami))
    error_message = "Supply the reviewed regional container-host AMI."
  }
}
variable "host_ami_origin" {
  type    = string
  default = "owned"
  validation {
    condition     = contains(["owned", "amazon-ecs"], var.host_ami_origin)
    error_message = "Use an owned image or the pinned official Amazon ECS AL2023 image."
  }
}
variable "host_ami_parameter_version" {
  type    = number
  default = null
  validation {
    condition     = var.host_ami_origin == "owned" ? var.host_ami_parameter_version == null : (var.host_ami_parameter_version == null ? false : var.host_ami_parameter_version > 0 && floor(var.host_ami_parameter_version) == var.host_ami_parameter_version)
    error_message = "Official AMIs require the exact reviewed public SSM parameter version; owned images use null."
  }
}
variable "reviewed_application_update" {
  type        = bool
  default     = false
  description = "Set only by the release planner after it verifies the existing owner hosts use the approved AMI."
}
data "aws_ssm_parameter" "host" {
  # The public recommendation can advance or discard older versions between application releases.
  count           = var.host_ami_origin == "amazon-ecs" && !var.reviewed_application_update ? 1 : 0
  name            = "/aws/service/ecs/optimized-ami/amazon-linux-2023/recommended"
  with_decryption = false
}
data "aws_ami" "host" {
  owners = var.host_ami_origin == "amazon-ecs" ? ["amazon"] : [var.expected_account_id]
  filter {
    name   = "image-id"
    values = [var.host_ami]
  }
  filter {
    name   = "state"
    values = ["available"]
  }
}
variable "iam_mode" {
  type    = string
  default = "owned"
  validation {
    condition     = contains(["owned", "academy"], var.iam_mode)
    error_message = "Use scoped owner identities or the explicit academic shared LabRole mode."
  }
}
variable "instance_profiles" {
  type        = map(string)
  description = "Distinct, preapproved owner profiles; SSM/ECR/own bundle only. Terraform creates no IAM roles."
  validation {
    condition = toset(keys(var.instance_profiles)) == toset(["accounts-access", "studies"]) && (var.iam_mode == "academy" ? alltrue([for name in values(var.instance_profiles) : name == "LabInstanceProfile"]) : length(distinct(values(var.instance_profiles))) == 2) && alltrue([
      for name in values(var.instance_profiles) : can(regex("^[A-Za-z0-9+=,.@_-]{1,128}$", name))
    ])
    error_message = "Use distinct owner profiles, or exactly LabInstanceProfile for both owners in explicit Academy mode."
  }
}
data "aws_iam_instance_profile" "application" {
  for_each = var.instance_profiles
  name     = each.value
}
variable "app_digests" {
  type    = map(string)
  default = null
  validation {
    condition = var.app_digests == null ? !var.enable_application_release : var.enable_application_release && toset(keys(var.app_digests)) == toset(["accounts-access", "studies"]) && length(distinct(values(var.app_digests))) == 2 && alltrue([
      for digest in values(var.app_digests) : can(regex("^sha256:[0-9a-f]{64}$", digest))
    ])
    error_message = "Supply distinct published manifest digests for exactly the two application owners."
  }
}
data "aws_ecr_image" "application" {
  for_each        = var.app_digests == null ? {} : var.app_digests
  registry_id     = var.expected_account_id
  repository_name = "uio/qa/${each.key}"
  image_digest    = each.value
}
variable "application_secrets" {
  type    = map(object({ arn = string, version_id = string }))
  default = null
  validation {
    condition = var.application_secrets == null ? !var.enable_application_release : var.enable_application_release && toset(keys(var.application_secrets)) == toset(["accounts-access", "studies"]) && length(distinct([for secret in values(var.application_secrets) : secret.arn])) == 2 && alltrue([
      for owner, secret in var.application_secrets : startswith(secret.arn, "arn:aws:secretsmanager:us-east-1:${var.expected_account_id}:secret:uio/qa/${owner}-") && can(regex("^[a-zA-Z0-9-]{32,64}$", secret.version_id))
    ])
    error_message = "Supply the owner-scoped secret ARN and exact immutable version ID for each application; never private values."
  }
}
variable "data_key_arn" {
  type = string
  validation {
    condition     = startswith(var.data_key_arn, "arn:aws:kms:us-east-1:${var.expected_account_id}:key/")
    error_message = "Use an approved QA encryption key in this account and region."
  }
}
variable "qa_auth" {
  type        = object({ issuer = string, jwks_uri = string, audience = string, user_uri = string })
  description = "Approved QA identity references, compared with the pinned private MS-01 bundle."
  validation {
    condition = length(trimspace(var.qa_auth.audience)) > 0 && alltrue([
      for uri in [var.qa_auth.issuer, var.qa_auth.jwks_uri, var.qa_auth.user_uri] : can(regex("^https://[a-zA-Z0-9.-]+/[^?#]*$", uri))
    ])
    error_message = "Supply the approved HTTPS QA identity endpoints and audience."
  }
}
variable "enable_application_release" {
  type        = bool
  default     = true
  description = "Explicit false provisions only host/network/database infrastructure, with no application release or public entry."
}
locals {
  images = var.app_digests == null ? {} : { for service, digest in var.app_digests : service => "${var.expected_account_id}.dkr.ecr.us-east-1.amazonaws.com/uio/qa/${service}@${digest}" }
  boot_config = { for service in keys(local.services) : service => merge({
    owner      = service, region = "us-east-1", image = local.images[service]
    secret_arn = var.application_secrets[service].arn, secret_version = var.application_secrets[service].version_id
    hostname   = "${service}.${var.private_domain}", studies_hostname = "studies.${var.private_domain}"
    db_host    = aws_db_instance.owned[service].address
    log_group  = "/uio/qa/${service}"
    auth       = service == "accounts-access" ? var.qa_auth : null
    }, service == "accounts-access" && var.enable_qa_four_service_gateway ? {
    expansion_gateway = {
      geography_hostname = "geography-competition.${var.private_domain}"
      evidence_hostname  = "sources-evidence.${var.private_domain}"
      callback_enabled   = var.enable_qa_notification_callback
    }
    } : {}, service == "accounts-access" && var.enable_commercial_services ? {
    commercial_gateway = {
      prices_hostname    = "products-prices.${var.private_domain}"
      suppliers_hostname = "suppliers-quotes.${var.private_domain}"
    }
    } : {}, service == "accounts-access" && var.enable_surveys ? {
    survey_gateway = { hostname = "surveys.${var.private_domain}" }
    } : {}, service == "accounts-access" && var.enable_verified_email_registration ? {
    verified_email_registration = true
    } : {}, service == "accounts-access" && var.enable_ten_services ? {
    ten_gateway = { for peer in ["analysis", "reports", "audit-retention"] : peer => "${peer}.${var.private_domain}" }
  } : {}) if var.enable_application_release }
}
resource "aws_instance" "application" {
  for_each                    = local.services
  ami                         = data.aws_ami.host.id
  instance_type               = "t3.medium"
  subnet_id                   = aws_subnet.application[each.value].id
  associate_public_ip_address = false
  iam_instance_profile        = data.aws_iam_instance_profile.application[each.key].name
  vpc_security_group_ids      = [aws_security_group.client[each.key].id]
  user_data_replace_on_change = true
  # Application releases are applied in place through the owner SSM document.
  # No secret-version, digest or endpoint input is embedded in instance user data.
  user_data = <<-BOOT
    #!/bin/bash
    set -euo pipefail
    for tool in docker aws python3 openssl iptables; do command -v "$tool" >/dev/null; done
    if systemctl cat ecs.service >/dev/null 2>&1; then systemctl disable --now ecs.service; fi
    systemctl enable --now docker.service amazon-ssm-agent.service
  BOOT
  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
    http_protocol_ipv6          = "disabled"
    instance_metadata_tags      = "disabled"
  }
  root_block_device {
    encrypted   = true
    kms_key_id  = var.data_key_arn
    volume_type = "gp3"
    volume_size = var.host_ami_origin == "amazon-ecs" ? 30 : 20
  }
  tags        = { Name = "uio-qa-${each.key}", Service = each.key }
  volume_tags = { Service = each.key }
  lifecycle {
    precondition {
      condition     = length(data.aws_ssm_parameter.host) == 0 ? true : data.aws_ami.host.id == jsondecode(data.aws_ssm_parameter.host[0].value).image_id && data.aws_ssm_parameter.host[0].version == var.host_ami_parameter_version
      error_message = "The official image must match the exact reviewed Amazon SSM parameter version."
    }
    precondition {
      condition     = data.aws_ami.host.architecture == "x86_64" && data.aws_ami.host.root_device_type == "ebs" && data.aws_ami.host.virtualization_type == "hvm"
      error_message = "The approved host image must be compatible with the encrypted x86_64 EC2 runtime."
    }
    precondition {
      condition = alltrue([for profile in values(data.aws_iam_instance_profile.application) : startswith(profile.arn, "arn:aws:iam::${var.expected_account_id}:instance-profile/") && startswith(profile.role_arn, "arn:aws:iam::${var.expected_account_id}:role/")]) && length(distinct([
        for profile in values(data.aws_iam_instance_profile.application) : profile.role_arn
      ])) == (var.iam_mode == "academy" ? 1 : 2) && (var.iam_mode != "academy" || alltrue([for profile in values(data.aws_iam_instance_profile.application) : profile.role_arn == "arn:aws:iam::${var.expected_account_id}:role/LabRole" && profile.arn == "arn:aws:iam::${var.expected_account_id}:instance-profile/LabInstanceProfile"]))
      error_message = "Require distinct target-account roles, or the exact unmodified LabRole in explicit Academy mode."
    }
  }
  depends_on = [aws_route_table_association.application]
}
